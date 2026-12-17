package xyz.turbomc.client;

import com.mojang.authlib.GameProfile;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.fabricmc.fabric.api.client.rendering.v1.world.WorldRenderEvents;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.screen.GameMenuScreen;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import org.lwjgl.glfw.GLFW;

import java.util.Base64;
import java.util.UUID;
import xyz.turbomc.TurboMC;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.detect.HeadlessDetect;
import xyz.turbomc.client.mixin.MinecraftClientAccessor;
import xyz.turbomc.client.script.ScriptEngine;
import xyz.turbomc.client.script.action.ScriptKeys;
import xyz.turbomc.client.script.action.motion.TurnSession;
import xyz.turbomc.client.script.action.path.PathFollower;
import xyz.turbomc.client.script.action.path.PathPlanner;
import xyz.turbomc.client.script.runtime.ChatGate;
import xyz.turbomc.client.script.runtime.ChatState;
import xyz.turbomc.client.script.runtime.PerfProbe;
import xyz.turbomc.client.script.runtime.SelfChatEcho;
import xyz.turbomc.client.script.runtime.TriggerDispatcher;
import xyz.turbomc.client.script.remote.RemoteBridge;
import xyz.turbomc.client.script.render.FrameOverlay;
import xyz.turbomc.client.script.render.PathRenderer;
import xyz.turbomc.client.script.ui.ScriptHudElement;
import xyz.turbomc.client.script.ui.ScriptListScreen;
import xyz.turbomc.client.script.view.ViewSmoother;
import xyz.turbomc.client.script.vm.ExtensionExporter;
import xyz.turbomc.client.ui.EnchantPenaltyTooltip;
import xyz.turbomc.TurboLog;

public class TurboMCClient implements ClientModInitializer {
	private static KeyBinding toggleScriptKey;
	private static KeyBinding openPacksKey;

	private final TriggerDispatcher triggerDispatcher = new TriggerDispatcher();

	/** 聊天回调的线程断言只提示一次：正常情况永远不触发，触发一次就够了。 */
	private static final java.util.concurrent.atomic.AtomicBoolean WARNED_OFF_THREAD_CHAT =
			new java.util.concurrent.atomic.AtomicBoolean();

	/** 远程会话期间被临时改成 false 的「失焦暂停」原值；null 表示当前没改过。 */
	private Boolean pauseOnLostFocusBackup;

	/** 无头自动开桥的提示只打一次，避免每 tick 刷日志。 */
	private boolean autoDevLogged;
	@Override
	public void onInitializeClient() {
		// 客户端配置在初始化阶段加载，保证后续所有客户端功能都读到同一份数据。
		TurboMCConfig.load();

		// 把打包进 jar 的 TurboWarp 扩展释放到 config/turbomc/，分发出去的 jar 才自带可导入的 js
		ExtensionExporter.exportToConfig();

		// Category.create 会向全局注册表登记，同一个 id 只能创建一次，因此两个按键共享同一实例。
		KeyBinding.Category category = KeyBinding.Category.create(TurboMC.id("general"));

		toggleScriptKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				"key.turbomc.toggle_script",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_F6,
				category
		));

		openPacksKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
				// 翻译键沿用旧名（改 key binding id 会让玩家自定义的按键失效），显示文本已改为「打开脚本包」
				"key.turbomc.open_editor",
				InputUtil.Type.KEYSYM,
				GLFW.GLFW_KEY_F7,
				category
		));

		ScriptEngine.get().init();

		// 脚本 HUD：引擎状态 + 「说 / 思考」气泡。scratch-vm 的 say/think 在游戏内
		// 没有任何渲染出口，不在这里补，脚本的话就没人看得见。
		HudElementRegistry.addLast(TurboMC.id("script_hud"), new ScriptHudElement());

		// F3+H 高级浮窗里的铁砧惩罚：只在 advanced 模式追加，F3+H 本身就是开关，
		// 不额外占配置项；普通浮窗一行都不加。
		EnchantPenaltyTooltip.register();

		ClientReceiveMessageEvents.CHAT.register(
				(message, signedMessage, sender, params, receptionTimestamp) -> {
					assertMainThread("CHAT");
					// 引擎没在跑就不必算签名、也不必入队：入队的线程永远不会被 step。
					// 远程会话例外：那时内 VM 是停的，但帽子要由浏览器那侧起
					if (!ScriptEngine.get().acceptsTriggers()) {
						return;
					}
					String text = message.getString();
					// 同一条消息只触发一次：回调可能重复，用签名当身份；无签名时按短窗口兜底
					String signature = signedMessage != null && signedMessage.hasSignature()
							? Base64.getEncoder().encodeToString(signedMessage.signature().data())
							: null;
					if (!ChatGate.accept(text, signature)) {
						return;
					}
					// 回声只可能来自自己：别人的消息哪怕包含刚发出的子串，也该照常触发。
					// sender 为 null（服务端未带档案）时无从判断，退回旧行为以免形成回路。
					if ((sender == null || isSelf(sender)) && SelfChatEcho.isEcho(text)) {
						return;
					}
					// 在关键词过滤之前记录：脚本要能「按内容自己判断要不要理」，
					// 放进 fireChat 里就只剩命中关键词的那几条了
					ChatState.record(text);
					// 关键词过滤在 VM 侧按每个「当聊天包含」积木的输入值完成
					ScriptEngine.get().fireChat(text);
				});

		// 「服务端消息」通道：代理服会把玩家聊天包成 system 消息（CHAT 事件不触发）。
		// 同在主线程（1.21.11 强制主线程）；overlay 动作栏与插件广告另由 overlay 标记与 ChatServerAnyMatch 过滤。
		ClientReceiveMessageEvents.GAME.register((message, overlay) -> {
			assertMainThread("GAME");
			// 动作栏（血量、计时、经验提示）不是聊天，混进来会让帽子疯狂启动
			if (overlay) {
				return;
			}
			if (!TurboMCConfig.get().chatFromServerMessages) {
				return;
			}
			if (!ScriptEngine.get().acceptsTriggers()) {
				return;
			}
			String text = message.getString();
			// 系统消息没有签名：走「正文 + 短窗口」去重，与单机路径同一套语义
			if (!ChatGate.accept(text, null)) {
				return;
			}
			// 脚本自己发的聊天在服务端也会变成 system 消息回来，认出来就别触发自己
			if (SelfChatEcho.isEcho(text)) {
				return;
			}
			// 与玩家聊天通道同序：先记录再派发，脚本读到的就是触发它的那句话。
			// 这里是无条件覆盖（含插件广告），由使用者自行在脚本里按关键词判断。
			ChatState.record(text);
			ScriptEngine.get().fireServerChat(text);
		});

		// 脚本在 START_CLIENT_TICK 推进，使本 tick 设置的动作能赶在实体移动逻辑之前生效。
		ClientTickEvents.START_CLIENT_TICK.register(this::onClientTick);

		// 「走向」的路线显示：实体之后、半透明之前，线与方块遮挡关系正常
		WorldRenderEvents.AFTER_ENTITIES.register(PathRenderer::render);

		// 「画框」的线框：同一个事件、独立监听器。分开注册是为了互不牵连——
		// 任一方渲染抛异常时，另一方的显示不受影响。
		WorldRenderEvents.AFTER_ENTITIES.register(FrameOverlay::render);

		// 视角平滑：写入必须发生在渲染帧上。原版第一人称的 getYaw(float) 不做 tick 内插值，
		// 在 tick 里每 50 ms 写一次就是每 3 帧跳一格的台阶（见 ViewSmoother 的类注释）。
		// START_MAIN 是每帧能拿到的最早时机；写入下一帧才被相机读到，固定 1 帧延迟。
		WorldRenderEvents.START_MAIN.register(ctx ->
				ViewSmoother.onRenderFrame(MinecraftClient.getInstance()));

		// 退出世界/断开连接：PathPlanner 的静态字段抓着旧世界的 ClientWorld，
		// 不在这里断开，换存档时会一直多留一整个世界的区块缓存。
		// 顺序不能颠倒：先让会话收尾（它会读规划状态），再断开静态引用。
		//
		// 这个回调走的是 Netty 线程（实测名字为 "Netty Local IO #1"），而会话、按键表、
		// 规划器全是主线程状态——必须投递回主线程再动，否则与 tick 并发读写。
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
				client.execute(() -> {
					PathFollower.abort("断开连接");
					TurnSession.abort("断开连接");
					// 框画在旧世界的坐标上，换存档后不该跟过来
					FrameOverlay.clear();
					// 视角控制也要收：引擎可能没在跑，光 abort 会话不覆盖 MANUAL 那一路
					ViewSmoother.clear("断开连接");
					ScriptKeys.releaseEveryKey();
					PathPlanner.reset();
					// 一局结束就把性能汇总刷出来，不用等下一个 30 秒窗口
					PerfProbe.flush();
					// 退出世界时结束远程会话但保持监听：玩家可能马上又进来，扩展侧会自己重连
					RemoteBridge.get().endSession();
					// 总开关是持久化的，不在这里复位，下一局进世界会自动开跑。
					// 内部会再走一次 stop()：上面的 abort / reset 都幂等，重复调用无副作用。
					ScriptEngine.get().onWorldExit();
				}));
	}

	/**
	 * 远程桥的开关跟随配置：ModMenu 里改完不必重启游戏。
	 *
	 * <p>每 tick 只比两个布尔，成本可忽略；比注册配置变更回调少一层跨模块耦合。
	 * 默认关闭，所以对普通玩家这条路径永远只是两次布尔比较。</p>
	 */
	private void syncRemoteBridge() {
		// 无条件判定一次（结果有缓存）：无头结论与它的日志不能因为 dev.enabled 已经为真
		// 就被跳过——`remoteEnabled() || autoDev()` 会短路，恰好把「这次是无头」的证据吞掉。
		HeadlessDetect.headless();
		boolean wanted = TurboMCConfig.get().remoteEnabled() || autoDev();
		boolean running = RemoteBridge.get().running();
		if (wanted && !running) {
			// 动作表与积木注册都在 init 里：远程会话可能先于引擎启动（玩家没按 F6），
			// 不补这一行，浏览器发来的 opcode 会一律回 notfound，看起来像「积木不支持」
			ScriptEngine.get().init();
			RemoteBridge.get().start();
		} else if (!wanted && running) {
			RemoteBridge.get().stop();
		}
	}

	/** 无头环境替用户在本进程内打开远程桥：不写 dev.enabled，避免把一次性状态持久化；绑定地址仍沿用 dev.bindAddress。 */
	private boolean autoDev() {
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.shouldAutoEnableOnHeadless() || HeadlessDetect.autoSuppressed()
				|| !HeadlessDetect.headless()) {
			return false;
		}
		if (!autoDevLogged) {
			autoDevLogged = true;
			TurboMC.LOGGER.info(TurboLog.TAG + "[dev] 检测到无头环境，自动开启远程桥"
					+ "（仅本进程；监听地址沿用 dev.bindAddress，实际地址见下一行 [remote] 监听日志）");
		}
		return true;
	}

	/** 压住「失焦 + GameMenuScreen」的暂停：远程会话中或配置 keepRunningWhenUnfocused 为真时生效，两个条件都撤销后恢复原值。 */
	private void guardFocusPause(MinecraftClient client) {
		boolean remote = ScriptEngine.get().status() == ScriptEngine.Status.REMOTE;
		boolean wanted = remote || TurboMCConfig.get().shouldKeepRunningWhenUnfocused();
		if (wanted) {
			if (pauseOnLostFocusBackup == null && client.options != null) {
				pauseOnLostFocusBackup = client.options.pauseOnLostFocus;
				client.options.pauseOnLostFocus = false;
				TurboMC.LOGGER.info(TurboLog.TAG + "[focus] 已临时关闭「失焦暂停」（{}）",
						remote ? "远程会话" : "配置项");
			}
			// 只有一个备份字段，所以两条件并存时不会互相覆盖；都撤掉才恢复
			if (!client.isWindowFocused()) {
				if (client.currentScreen instanceof GameMenuScreen) {
					client.setScreen(null);
				}
				// setScreen 只换界面，不会清 paused：它只在 render 里按 currentScreen 重算，
				// 而失焦后渲染可能不再跑，于是集成服务器整 tick 空转（挖矿不破、走向不动）。
				// 每 tick 兜底而不是只在关界面那一次：paused 可能被后续帧重新算回 true。
				if (client.currentScreen == null && client.isPaused()) {
					((MinecraftClientAccessor) client).turbomc$setPaused(false);
				}
			}
			return;
		}
		if (pauseOnLostFocusBackup != null && client.options != null) {
			client.options.pauseOnLostFocus = pauseOnLostFocusBackup;
			pauseOnLostFocusBackup = null;
			TurboMC.LOGGER.info(TurboLog.TAG + "[focus] 已恢复「失焦暂停」设置");
		}
	}

	private void onClientTick(MinecraftClient client) {
		syncRemoteBridge();

		while (toggleScriptKey.wasPressed()) {
			// 语义全部收敛在 toggleFromHost()：远程面板走同一个入口。
			// 两处各写一遍必然漂移（曾出现「停止全部」要按两次 F6 的问题）。
			ScriptEngine.ToggleResult result = ScriptEngine.get().toggleFromHost();
			if (client.player == null) {
				continue;
			}
			Text message = switch (result) {
				case REJECTED_REMOTE -> Text.translatable("message.turbomc.remote_busy");
				case RESUMED, ON -> Text.translatable("message.turbomc.script_on");
				case OFF -> Text.translatable("message.turbomc.script_off");
			};
			client.player.sendMessage(message, true);
		}

		while (openPacksKey.wasPressed()) {
			if (client.currentScreen == null) {
				client.setScreen(new ScriptListScreen(null));
			}
		}

		ScriptEngine.get().tick(client);
		// 放在引擎 tick 之后：status 已经更新，才知道这一帧是不是处于远程会话。
		// 也在 triggerDispatcher 之前：失焦弹出的暂停界面会挡住按键派发（要求 currentScreen 为 null）
		guardFocusPause(client);
		triggerDispatcher.tick(client);
		// 快照放在最后：本 tick 的界面/血量/坐标变化都已落定，推出去的就是这一帧的最终值。
		// 同时它也承担浏览器侧的时钟（wait 与 poll 都按快照 tick 推进）。
		RemoteBridge.get().tick(client);
	}

	/** 确认聊天回调落在客户端主线程（1.21.11 的 batcher 以 MinecraftClient.thread 构造，本应与 vm.tick 同线程）；只留一道日志保险，防止上游改动或他模组重放后静默丢帽子。 */
	private static void assertMainThread(String channel) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client != null && !client.isOnThread()
				&& WARNED_OFF_THREAD_CHAT.compareAndSet(false, true)) {
			TurboMC.LOGGER.warn(TurboLog.TAG + "[chat] {} 回调不在主线程：引擎状态与 VM 访问需要重新评估（本警告只出现一次）",
					channel);
		}
	}

	/**
	 * 这条聊天是不是本地玩家自己发的。
	 *
	 * <p>服务端会把客户端发出的聊天原样广播回来，那是回声；别人的消息再像也不是。
	 * 用 UUID 而非名字比较：改名、带前缀的昵称都不影响判断。</p>
	 */
	private static boolean isSelf(GameProfile sender) {
		MinecraftClient client = MinecraftClient.getInstance();
		UUID id = sender == null ? null : sender.id();
		return id != null && client.player != null && client.player.getUuid().equals(id);
	}
}
