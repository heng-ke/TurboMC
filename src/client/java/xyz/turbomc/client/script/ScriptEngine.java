package xyz.turbomc.client.script;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.Text;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.script.action.ActionStats;
import xyz.turbomc.client.script.action.GameActions;
import xyz.turbomc.client.script.action.HeldAttackDriver;
import xyz.turbomc.client.script.action.NativeRegistry;
import xyz.turbomc.client.script.action.ScriptKeys;
import xyz.turbomc.client.script.action.InputKeys;
import xyz.turbomc.client.script.action.motion.TurnSession;
import xyz.turbomc.client.script.action.path.PathFollower;
import xyz.turbomc.client.script.action.path.PathPlanner;
import xyz.turbomc.client.script.ai.AiService;
import xyz.turbomc.client.script.block.BlockRegistry;
import xyz.turbomc.client.script.node.BlockNode;
import xyz.turbomc.client.script.runtime.ChatGate;
import xyz.turbomc.client.script.runtime.ChatState;
import xyz.turbomc.client.script.runtime.MonitorStore;
import xyz.turbomc.client.script.runtime.PerfProbe;
import xyz.turbomc.client.script.runtime.SelfChatEcho;
import xyz.turbomc.client.script.sb3.ProjectSanity;
import xyz.turbomc.client.script.sb3.Sb3Importer;
import xyz.turbomc.client.script.render.FrameOverlay;
import xyz.turbomc.client.script.remote.RemoteBridge;
import xyz.turbomc.client.script.store.PackStore;
import xyz.turbomc.client.script.store.ScriptDefinition;
import xyz.turbomc.client.script.store.ScriptPack;
import xyz.turbomc.client.script.vm.RhinoVm;
import xyz.turbomc.client.script.vm.ScriptBridge;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import xyz.turbomc.TurboLog;

/**
 * 脚本引擎门面。
 *
 * <p>脚本的编写与修改由 TurboWarp 完成，游戏内只负责「把 sb3 载入 VM 并运行」。
 * 因此这里没有任何序列化逻辑：启用的包原样交给 scratch-vm，不存在中间格式，
 * 也就不会出现「编辑器写的和实际跑的不一致」这类问题。</p>
 *
 * <p>包级开关是互斥的——同时只运行一个工程。事件模型与 Scratch 一致：
 * {@code whenflagclicked} 随工程启动常驻，其余帽子由宿主事件转成 {@code startHats}。</p>
 */
public final class ScriptEngine {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/script");
	private static final ScriptEngine INSTANCE = new ScriptEngine();

	/** 当前工程关心的按键名，启动时从 sb3 里收集一次。 */
	private Set<String> cachedTriggerKeys = Set.of();
	/**
	 * 触发键的预解析结果（键名 + 键码）。
	 *
	 * <p>边沿检测每 tick 都要问「这些键里哪些刚按下」。键表来自工程、运行期不变，所以
	 * 解析一次就够——早期实现每个键每 tick 都 {@code trim + toLowerCase} 并重查按键表，
	 * 绑 10 个键的工程等于每秒 600 次相同解析。</p>
	 */
	private List<TriggerKey> cachedResolvedKeys = List.of();

	/** 「任意键」：交给 {@link InputKeys#anyDown}，不落到具体键码。 */
	public static final int ANY_KEY_CODE = -1;
	/** 无法识别的键名：仍然走一次解析以触发「只警告一次」的日志。 */
	public static final int UNKNOWN_KEY_CODE = -2;

	/** 一条触发键：工程里的原始键名（派发帽子时按它匹配）+ 预解析键码。 */
	public record TriggerKey(String name, int code) {
	}

	private boolean initialized;
	private boolean running;
	private boolean halted;
	private boolean healthy = true;
	/** 引擎处于哪个阶段。把「没开」「包坏了」「脚本跑崩了」在界面上区分开。 */
	private Status status = Status.OFF;
	/** 状态的具体原因（异常摘要等），没有则为空。 */
	private Text detail = Text.empty();
	/** 异常完整正文（含调用栈），只给运行面板；HUD 仍用上面的摘要。 */
	private Text detailFull = Text.empty();
	/** 预热只尝试一次：失败就交给进世界后的 start() 再 init。 */
	private boolean warmUpTried;
	private int scriptCount;
	/** 当前运行的包文件名，供面板显示。 */
	private String activeName = "";
	/** 热重载提示：下一次 {@link #start()} 成功后并进状态原因，只提示一次。 */
	private Text reloadNotice;
	/** 上一次检查 imports/ 的时刻（毫秒）。 */
	private long lastReloadCheckMs;
	/**
	 * 无人值守：已经连续重启了几次。
	 *
	 * <p>只在「持续运行足够久」之后清零（{@link #UPTIME_RESET_MS}）。若在 {@code start()}
	 * 成功时就清零，「启动→立刻自己调停止全部→重启」这种脚本会变成无限重启：
	 * 每次启动都成功，于是配额永远回到满值。</p>
	 */
	private int restartAttempts;
	/** 无人值守：下一次允许重启的时刻（毫秒）。 */
	private long nextRestartAt;
	/** 配额用尽后只报一次错；否则每帧都会往日志里刷同一条。 */
	private boolean unattendedGaveUp;
	/** 无人值守模式的「已启用」日志只打一次；关掉后重置，重新开启还能再打。 */
	private boolean unattendedLogged;
	/** 本次进入 RUNNING 的时刻；与 {@link #restartAttempts} 的清零判定配对。 */
	private long runningSinceMs;
	/** 连续运行多久算「这次真的跑起来了」，可以清空重启配额。 */
	private static final long UPTIME_RESET_MS = 30_000L;

	private ScriptEngine() {
	}

	public static ScriptEngine get() {
		return INSTANCE;
	}

	public void init() {
		if (initialized) {
			return;
		}
		BlockRegistry.bootstrapOnce();
		NativeRegistry.bootstrapOnce();
		// 成功后才置位：load() 抛 RuntimeException 时下一次 tick 还能重试，
		// 否则引擎会以「未初始化」的半个状态永久卡住，只能重启客户端
		PackStore.get().load();
		initialized = true;
		LOG.info(TurboLog.TAG + "[script] 引擎就绪：积木定义 {} 个，脚本包 {} 个",
				BlockRegistry.all().size(), PackStore.get().packs().size());
	}

	public void tick(MinecraftClient client) {
		// 只读统计的 tick 边界：必须在任何分支之前，远程会话与「停止全部」等提前返回的
		// 分支同样每帧都会回来，结算才不会漏；它不读写游戏状态，放在这里没有副作用。
		ActionStats.beginTick();
		// 无人值守是「没人看界面」的场景，启用这件事必须先留一条可核对的记录。
		// 放在所有提前 return 之前：无头部署可能长期停在标题界面，走不到「进世界」分支。
		logUnattendedOnce(TurboMCConfig.get());
		// 聊天队列必须最先推进，且不受任何分支影响。
		GameActions.tickChat();
		if (!healthy) {
			// 工程读不出来 / 脚本跑崩时 VM 不再推进：先把会话与按键收干净，否则角色会带着
			// 上一份工程按下的前进键一直往前走。状态与原因保留，交给界面显示。
			if (running) {
				teardown();
			}
			ScriptKeys.tick();
			// 原来这一支直接 return，热重载永远不跑：包换掉了也没人发现，只能靠人按 F6。
			// 无头部署没有「按 F6」这个动作，所以文件变更必须在这里也能被看到。
			pollAutoReload();
			recoverUnattended();
			return;
		}
		if (client.player == null || client.world == null) {
			halted = false;
			if (running) {
				stop(Status.NO_WORLD, null);
			} else if (status != Status.OFF_WORLD_EXIT && status != Status.REMOTE) {
				// 远程会话可能是在标题界面建立的（面板先连、后进世界），
				// 这里若写成 NO_WORLD，进世界后就会把内 VM 拉起来跟浏览器抢同一份工程
				setStatus(Status.NO_WORLD, null);
			}
			// 标题界面/加载界面期间把 VM 备好，进世界就不用再付这一次初始化
			tryWarmUp();
			return;
		}
		TurboMCConfig config = TurboMCConfig.get();
		// 脚本按下的键需要按 tick 计数松手，与引擎是否运行无关
		ScriptKeys.tick();
		// 背包/聊天/ESC 关闭后，原版会把攻击冷却留在 10000 tick、也不会替脚本锁光标；
		// 离开窗口时更是完全走不通原版输入路径。脚本按住左键期间由后台驱动接管。
		HeldAttackDriver.tick(client);
		// 放在引擎开关判断之前：用户可能先丢文件再按 F6，包列表要能先更新
		pollAutoReload();
		// 远程会话期间内 VM 一律不推进：浏览器那侧是主 VM，同一份工程跑两遍会互相踩坐标。
		// 本分支必须在开关判断之前——否则玩家一按 F6 就会把 REMOTE 改写成 OFF，
		// HUD 上「远程调试中」自己消失，而浏览器那侧还在驱动。
		if (status == Status.REMOTE) {
			// 内 VM 不推进，但「走向 / 转向」这两个由动作触发、靠 tick 推进的子系统必须继续跑。
			// 它们不依赖 VM：PathFollower.tick 只读 client、写按键、推进 A* 重算，finish() 也只碰 client。
			// REMOTE 下也必须推进：会话已建但 nodes 仍为 null，唯一的推进点就是这里。
			PathFollower.tick(client);
			TurnSession.tick(client);
			return;
		}
		if (!config.masterEnabled || !config.scriptEngineEnabled) {
			halted = false;
			if (running || status == Status.RUNNING || status == Status.HALTED) {
				stop(Status.OFF, null);
			} else if (status.staleWhenEngineOff()) {
				// 人已经站在世界里，这两个状态都是过期的现场：NO_WORLD 是标题界面留下的
				// （或引擎关闭时 restart() 写的），OFF_WORLD_EXIT 是上一局退出时留下的。
				// 留着不动就是「人在世界里，HUD 说还没进入世界」，要按一次 F6 才纠正（DEF-01）。
				// 故障态（LOAD_FAILED / RUNTIME_ERROR）不在此列，它们要保留给玩家看。
				setStatus(Status.OFF, null);
			}
			return;
		}
		// 执行过「停止全部」后不自动恢复，需玩家重新按 F6 开启
		if (halted) {
			// 这个分支直接 return，跟随器不会再被驱动——不在这里收尾，
			// 脚本按下的前进键就永远松不开。
			PathFollower.abort("停止全部");
			TurnSession.abort("停止全部");
			ScriptKeys.releaseEveryKey();
			// 已排队的聊天段落不再发：脚本都停了，队列还在往外冒话很奇怪
			GameActions.clearChatQueue();
			// 无人值守：脚本主动停之后要么停住（默认），要么按配额重启。
			// 默认停住是因为「启动即调停止全部」的脚本会自动重启成忙等。
			if (config.unattendedEnabled() && config.unattendedRestartOnHalt()) {
				scheduleUnattendedRestart("脚本调用了停止全部");
			}
			return;
		}
		if (!initialized) {
			init();
		}
		if (!running) {
			start();
		}
		// 连续跑够久才清空重启配额：见 restartAttempts 的注释
		if (status == Status.RUNNING && runningSinceMs > 0
				&& System.currentTimeMillis() - runningSinceMs > UPTIME_RESET_MS) {
			restartAttempts = 0;
		}
		if (status == Status.NO_PACK) {
			// 没有可推进的工程：不要每帧空跑 vm.tick（B6）。导入/重启会先 restart() 改状态
			return;
		}
		RhinoVm vm = RhinoVm.get();
		vm.setBudgetMs(config.vmBudgetMs());
		vm.tick(client);

		// 运行期异常被 VM 内部 catch 掉了，不主动拉取的话界面上只会显示「已停止」，
		// 玩家无从知道是脚本自己的 bug。拉取即视为引擎不可用，等 F6 / 重新载入复位。
		String fatal = vm.takeFatalError();
		if (fatal != null) {
			healthy = false;
			setStatus(Status.RUNTIME_ERROR, Text.literal(shorten(fatal)), Text.literal(fatal));
			teardown();
			LOG.error(TurboLog.TAG + "[script] 运行期异常，脚本已停用：{}", fatal);
			return;
		}

		// 「停止全部」是 VM 内部事件，Java 侧只有主动查询才看得见。
		// 不查的话线程已经清空，「走向」会话却还会按着前进键再走满 MAX_TICKS。
		if (vm.takeProjectStops() > 0) {
			halted = true;
			setStatus(Status.HALTED, null);
			PathFollower.abort("停止全部");
			TurnSession.abort("停止全部");
			ScriptKeys.releaseEveryKey();
			HeldAttackDriver.reset();
			MonitorStore.clear();
			LOG.info(TurboLog.TAG + "[script] 检测到「停止全部」，已收尾，等待玩家按 F6 重新开启");
			return;
		}
		// 放在 vm.tick 之后：会话是在 vm.tick 里启动的，放前面会白等一 tick。
		PathFollower.tick(client);
		TurnSession.tick(client);
	}

	/**
	 * 兜底初始化 VM 之前的一条动作栏提示。
	 *
	 * <p>实测 {@code vm.init} 在秒级（{@code run/logs} 里有「vm.init 单次 … ms」告警），
	 * 整段阻塞在渲染线程上——没有提示时玩家看到的是「进世界第一帧卡死」，很容易当成崩溃。
	 * 把 {@code preload} 挪到后台线程要先验证 scratch-vm 的构造与 Rhino {@code Context}
	 * 的线程归属，没验证之前只做提示，不动初始化时机。</p>
	 */
	private static void warnWarming() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client != null && client.player != null) {
			client.player.sendMessage(Text.translatable("message.turbomc.vm_warming"), true);
		}
	}

	/**
	 * 在标题界面/加载界面把 VM 备好，把「首次反序列化」的冷路径提前走掉。
	 *
	 * <p><b>为什么放在这里</b>：模组初始化阶段做重活会拖慢启动，异常还会连累整个客户端；
	 * 放标题界面最多让脚本暂时不可用，进世界时 {@code start()} 还会再走一次 init。</p>
	 *
	 * <p><b>只看总开关，不看引擎开关</b>——这条是踩过坑的。{@code disableEngineOnExit}
	 * 默认开，退出世界会把 {@code scriptEngineEnabled} 复位成 false 并写盘；如果预热也跟着
	 * 这个开关走，下次启动在标题界面就不预热，玩家进世界后按 F6 才现付一次
	 * VM 初始化 + 工程冷载，全部落在渲染线程上，表现为一次秒级的卡死。
	 * 预热成本换到标题界面（游戏本来就在加载资源）几乎无感，这个交换是划算的。</p>
	 *
	 * <p><b>只在没有玩家时调用</b>，所以不会和 {@code start()} 抢同一帧。</p>
	 */
	private void tryWarmUp() {
		if (warmUpTried) {
			return;
		}
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.masterEnabled) {
			return;
		}
		warmUpTried = true;
		RhinoVm vm = RhinoVm.get();
		if (vm.isReady()) {
			return;
		}
		long perf = PerfProbe.begin();
		try {
			vm.preload();
			PerfProbe.end("vm.preload", perf);
			LOG.info(TurboLog.TAG + "[script] VM 预热完成，进世界只需载入工程");
		} catch (RuntimeException e) {
			PerfProbe.end("vm.preload", perf);
			LOG.warn(TurboLog.TAG + "[script] VM 预热失败，进世界后再试：{}", e.toString());
		}
	}

	private void start() {
		running = true;

		PackChoice choice = pickPackChoice();
		ScriptPack pack = choice.pack();
		if (pack == null) {
			scriptCount = 0;
			activeName = "";
			applyTriggerKeys(Set.of());
			runningSinceMs = 0;
			setStatus(Status.NO_PACK, null);
			LOG.info(TurboLog.TAG + "[script] 没有启用的脚本包，等待导入");
			return;
		}

		String json = PackStore.get().projectJson(pack);
		if (json == null) {
			healthy = false;
			setStatus(Status.LOAD_FAILED, Text.translatable("status.turbomc.detail.project_unreadable"));
			LOG.error(TurboLog.TAG + "[script] 无法读取工程 {}，脚本已停用", pack.fileName);
			return;
		}

		try {
			// 先做一次结构校验：VM 在 Rhino 里遇到「造型为空」这类缺陷时，
			// 抛的是 Non-ascii character in FixedAsciiString，跟真实原因完全无关（DEF-03）
			ProjectSanity.Problem problem = ProjectSanity.check(json);
			if (problem != null) {
				healthy = false;
				setStatus(Status.LOAD_FAILED, Text.translatable(problem.key(), problem.args()));
				LOG.error(TurboLog.TAG + "[script] 工程 {} 未通过载入前校验：{} {}",
						pack.fileName, problem.key(), java.util.Arrays.toString(problem.args()));
				return;
			}
			RhinoVm vm = RhinoVm.get();
			long perf = PerfProbe.begin();
			if (!vm.isReady()) {
				// 正常路径已在标题界面预热（见 tryWarmUp）；走到这里是预热没跑成
				// （标题界面时总开关是关的，或预热抛了异常），兜底要付一次秒级的
				// VM 脚本解析，全在渲染线程上。先给玩家一句话，别让人以为卡死。
				warnWarming();
				vm.init();
			}
			long load = PerfProbe.begin();
			vm.loadProject(json);
			PerfProbe.end("project.load", load);
			long flag = PerfProbe.begin();
			vm.greenFlag();
			PerfProbe.end("project.flag", flag);
			// greenFlag 内部会 stopAll，这次计数属于「启动流程」而非玩家操作，必须丢掉，
			// 否则进入世界的第一帧就会被判成「停止全部」，脚本一启动就趴下。
			vm.takeProjectStops();
			activeName = pack.fileName;
			scriptCount = countScripts(pack);
			applyTriggerKeys(collectKeys(pack));
			PerfProbe.end("project.start", perf);
			// 热重载提示只显示一次：取走即清，避免每次普通启动都挂着「已自动重载」
			Text notice = reloadNotice;
			reloadNotice = null;
			setStatus(Status.RUNNING, notice);
			runningSinceMs = System.currentTimeMillis();
			LOG.info(TurboLog.TAG + "[script] 已启动 {}（来源：{}）：{} 个脚本，线程 {} 个，监听按键 {} 个",
					pack.fileName, choice.source(), scriptCount, vm.threadCount(), cachedTriggerKeys.size());
		} catch (RuntimeException e) {
			healthy = false;
			setStatus(Status.LOAD_FAILED, Text.literal(shorten(e.toString())));
			LOG.error(TurboLog.TAG + "[script] 工程启动失败，脚本已停用", e);
		}
	}

	/**
	 * 这次要跑哪个包，以及这个选择的来源（日志与「两处同步」都要用）。
	 *
	 * <p><b>唯一判据</b>：{@code unattended.pack} 只在无人值守开关为真时才参与，否则一律以
	 * {@code packages/index.json} 的 {@code active} 为准——那是界面（F7）与控制面板共同写入的
	 * 唯一真相。早期实现只判「字段非空」，于是面板里选过一次包，之后无论 F7 怎么切都无效，
	 * 而界面上的圆点已经变了，形成「显示 A、实际跑 B」的第二套真相，排查成本极高。</p>
	 *
	 * <p>名字对不上就回落，不因为一个笔误让整台机器停在 {@code NO_PACK}；但会留一条 WARN。</p>
	 */
	private static PackChoice pickPackChoice() {
		TurboMCConfig config = TurboMCConfig.get();
		String wanted = config.unattendedPack();
		if (config.unattendedEnabled() && !wanted.isEmpty()) {
			for (ScriptPack pack : PackStore.get().packs()) {
				if (pack.fileName.equals(wanted) || pack.displayName().equals(wanted)) {
					// 无人值守以配置为准，但要把它写回 index.json：否则界面的启用圆点
					// 永远指着另一个包，「两处信息」就不可能同步。
					if (PackStore.get().activePack() != pack) {
						PackStore.get().setActive(pack);
						LOG.info(TurboLog.TAG + "[script] 无人值守指定包，已同步 index.json → {}", pack.fileName);
					}
					return new PackChoice(pack, "无人值守指定");
				}
			}
			LOG.warn(TurboLog.TAG + "[script] unattended.pack={} 不在包列表里，回落到启用中的包", wanted);
		}
		ScriptPack active = PackStore.get().activePack();
		// 无人值守关闭时这个字段不参与选择；若它还停在旧包名上，面板会回显一个
		// 与运行无关的值（见 ControlService#effectivePackName）。对齐到实际启用的包。
		syncPackField(active);
		return new PackChoice(active, "界面选中");
	}

	private static ScriptPack pickPack() {
		return pickPackChoice().pack();
	}

	/** 选包结果：包本体 + 来源说明（写进启动日志，事后能判断「为什么跑的是这个包」）。 */
	private record PackChoice(ScriptPack pack, String source) {
	}

	/**
	 * 人工切包（F7 界面的启用圆点）。
	 *
	 * <p><b>两处信息必须同步</b>：{@code index.json} 与 {@code unattended.pack} 各存一份是
	 * 历史原因（无头分发需要显式指定），但只要人动过手，就把无人值守那侧一起改到同一个包，
	 * 否则下一次 {@code start()} 会读回旧值，表现为「切了没反应」。</p>
	 *
	 * <p><b>远程调试下直接拒绝</b>：那一模式没有「切换运行时包」这回事，运行的是浏览器侧工程。
	 * 允许它只会改掉索引，而内 VM 又必须保持让位，界面与运行反而更不一致。</p>
	 *
	 * @return {@code false} 表示远程调试中已让位，本次切换被忽略
	 */
	public boolean switchPack(ScriptPack pack) {
		if (status == Status.REMOTE) {
			LOG.info(TurboLog.TAG + "[script] 远程调试中，忽略切包请求：{}", pack == null ? "null" : pack.fileName);
			return false;
		}
		PackStore.get().setActive(pack);
		syncPackFieldToActive();
		restart();
		return true;
	}

	/**
	 * 把 {@code unattended.pack} 对齐到当前启用的包（改名 / 删除后调用）。
	 *
	 * <p>只对齐非空值：空串表示「沿用界面选中」，那是用户的显式选择，不该被这里写成固定包名。
	 * 包被删空时同样清空——留着旧文件名只会让下次启动多打一条「不在包列表里」的告警。</p>
	 */
	public void syncPackFieldToActive() {
		syncPackField(PackStore.get().activePack());
	}

	/**
	 * 把 {@code unattended.pack} 对齐到给定包。
	 *
	 * <p>空串（「沿用界面选中」）保持原样：那是显式选择，写死成包名反而失去了「跟随界面」的语义。</p>
	 */
	private static void syncPackField(ScriptPack active) {
		TurboMCConfig config = TurboMCConfig.get();
		String current = config.unattendedPack();
		if (current.isEmpty()) {
			return;
		}
		String next = active == null ? "" : active.fileName;
		if (next.equals(current)) {
			return;
		}
		config.unattended.pack = next;
		TurboMCConfig.save();
		LOG.info(TurboLog.TAG + "[script] 包字段已对齐：unattended.pack={}", next.isEmpty() ? "（清空）" : next);
	}

	/**
	 * 无人值守模式启用时打一次日志。
	 *
	 * <p>此前只在「重启 / 放弃 / 热重载」这些故障路径留痕，正常进入无人值守反而静默——
	 * 而没有窗口的部署里，这条日志是唯一能确认「这次真的按无人值守在跑」的证据。</p>
	 */
	private void logUnattendedOnce(TurboMCConfig config) {
		if (!config.unattendedEnabled()) {
			// 关掉后重新打开要能再打一次，否则第二次开启仍然静默
			unattendedLogged = false;
			return;
		}
		if (unattendedLogged) {
			return;
		}
		unattendedLogged = true;
		String pack = config.unattendedPack();
		LOG.info(TurboLog.TAG + "[script] 无人值守模式已启用：包={}，脚本自停={}，重启上限={}，退避={} ms，引擎开关={}",
				pack.isEmpty() ? "沿用界面选中" : pack,
				config.unattendedRestartOnHalt() ? "重启" : "停住",
				config.unattendedMaxRestarts(),
				config.unattendedBackoffMs(),
				config.scriptEngineEnabled ? "开" : "关");
	}

	/**
	 * 故障态下的无人值守恢复。
	 *
	 * <p>两类故障区别对待：<b>载入失败</b>优先等文件变更（{@link #pollAutoReload()}）；
	 * 只有热重载被关掉、或文件始终没变时，才由这里按配额退避重试。<b>运行期异常</b>则一律
	 * 按配额重试，因为它可能只是这一局的偶发状态（比如读到了一个还没加载的方块）。</p>
	 *
	 * <p>早先版本在 {@code LOAD_FAILED} 上直接返回，把那类故障完全交给热重载；
	 * 而 {@code autoReload=false} 时热重载第一行就返回，两个来源都不管，
	 * 无人值守会永久停在载入失败。</p>
	 */
	private void recoverUnattended() {
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.unattendedEnabled() || !config.scriptEngineEnabled) {
			return;
		}
		if (status == Status.LOAD_FAILED) {
			// 载入失败有两个可能的自愈源：包文件被替换（pollAutoReload），或这里按配额重试。
			// autoReload 关掉时前者永远不会触发——直接 return 会让两个来源都不管，
			// 无人值守永久停在 LOAD_FAILED（本意是「有外部刷新源就不自己重试」）。
			if (!config.shouldAutoReload()) {
				scheduleUnattendedRestart("载入失败");
			}
			return;
		}
		if (status != Status.RUNTIME_ERROR) {
			return;
		}
		scheduleUnattendedRestart("运行期异常");
	}

	/**
	 * 按配额与退避排一次重启。
	 *
	 * <p>退避不是可有可无的装饰：脚本若在启动的第一帧就抛异常，没有退避就是每 tick
	 * 一次「载入 + 反序列化 + 初始化」，比让引擎停着更糟。等待期间的判定放在这里，
	 * 调用方不必自己记时间。</p>
	 *
	 * @return {@code true} 表示已排队（尚未到点）或刚刚重启；{@code false} 表示配额用尽
	 */
	private boolean scheduleUnattendedRestart(String reason) {
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.unattendedEnabled()) {
			return false;
		}
		if (restartAttempts >= config.unattendedMaxRestarts()) {
			if (!unattendedGaveUp) {
				unattendedGaveUp = true;
				LOG.error(TurboLog.TAG + "[script] 无人值守：{}，已连续重启 {} 次，放弃（改配置或人工按 F6）",
						reason, restartAttempts);
			}
			return false;
		}
		long now = System.currentTimeMillis();
		if (now < nextRestartAt) {
			return true;
		}
		restartAttempts++;
		nextRestartAt = now + config.unattendedBackoffMs();
		LOG.warn(TurboLog.TAG + "[script] 无人值守：{}，第 {} 次重启（退避 {} ms）",
				reason, restartAttempts, config.unattendedBackoffMs());
		restart();
		return true;
	}

	private static int countScripts(ScriptPack pack) {
		Sb3Importer.Result result = PackStore.get().scripts(pack);
		return result.ok() ? result.scripts().size() : 0;
	}

	/**
	 * 收集工程里「当按下 [键]」用到的键名。
	 *
	 * <p>来源是 sb3 的解析结果（「当按下」帽子积木的 {@code KEY} 字段）。</p>
	 */
	private static Set<String> collectKeys(ScriptPack pack) {
		Set<String> keys = new HashSet<>();
		Sb3Importer.Result result = PackStore.get().scripts(pack);
		if (!result.ok()) {
			return keys;
		}
		for (ScriptDefinition definition : result.scripts()) {
			BlockNode hat = definition.hat;
			if (hat != null && "event.key".equals(hat.type)) {
				keys.add(hat.fieldOr("KEY", ""));
			}
		}
		keys.remove("");
		return Set.copyOf(keys);
	}

	/**
	 * 远程会话建立：内 VM 让位给浏览器那侧。
	 *
	 * <p>做法是复用 {@link #stop}——一次 {@code teardown} 把键表、寻路、转向、聊天队列、
	 * 监视器、画框全部收干净，与玩家手动关引擎走同一条路，不新增一套收尾逻辑。</p>
	 *
	 * <p><b>必须由主线程调用</b>：握手回调在 WebSocket I/O 线程上。</p>
	 */
	public void suspendForRemote(String detail) {
		if (status == Status.REMOTE) {
			return;
		}
		stop(Status.REMOTE, detail == null || detail.isBlank() ? Text.empty() : Text.literal(detail));
		// teardown 会把键表清空，而远程会话恰恰要靠它做按键边沿检测
		refreshRemoteContext();
		LOG.info(TurboLog.TAG + "[script] 远程会话建立，内 VM 让位");
	}

	/**
	 * 远程会话内的「停止全部」：只收手，不结束会话。
	 *
	 * <p>浏览器点红停止时线程在浏览器侧已经清空，但游戏侧的动作没人收——按住的键、
	 * 寻路会话、待发的聊天段落、脚本画的框都还在，人物会一直往前走。</p>
	 */
	public void abortForRemote(String reason) {
		if (status == Status.REMOTE) {
			teardown();
			// 收手同样会清键表，不清回来后续的「当按下 W」就再也不触发了
			refreshRemoteContext();
			LOG.info(TurboLog.TAG + "[script] 远程会话内停止全部：{}", reason == null ? "" : reason);
			return;
		}
		// 控制会话（内 VM 照跑）：浏览器红方块只能收回按住的键、寻路、待发聊天与画框。
		// 这里不能 teardown——那会把游戏内引擎一起停掉，而「不停 VM」正是控制会话的卖点。
		if (status == Status.RUNNING) {
			releaseHeldActions(reason);
			LOG.info(TurboLog.TAG + "[script] 控制会话收手（不停引擎）：{}", reason == null ? "" : reason);
		}
	}

	/**
	 * 只算「这个工程有哪些触发键」，不载入工程、不跑绿旗。
	 *
	 * <p>远程会话里内 VM 是停的，走不了 {@link #start()}；但按键边沿检测需要键表，
	 * 否则「当按下 W」在远程模式下永远不会触发。</p>
	 */
	private void refreshRemoteContext() {
		// 与 start() 同一个选包判据：这里若自己读 activePack()，无人值守指定包时键表会从
		// 另一个包收集——「按了没反应」就变成两套真相之间的裂缝。
		ScriptPack pack = pickPack();
		if (pack == null) {
			activeName = "";
			scriptCount = 0;
			applyTriggerKeys(Set.of());
			return;
		}
		try {
			activeName = pack.fileName;
			scriptCount = countScripts(pack);
			applyTriggerKeys(collectKeys(pack));
			// 按键帽子在远程模式下靠这份键表做边沿检测：为 0 就说明「按了没反应」不是 VM 的问题
			LOG.info(TurboLog.TAG + "[script] 远程会话：监听按键 {} 个{}", cachedTriggerKeys.size(),
					cachedTriggerKeys.isEmpty() ? "（工程里没有「当按下」帽子）" : "：" + cachedTriggerKeys);
		} catch (RuntimeException e) {
			// 工程本身有问题时不要连累远程会话：没有键表就只是按键帽子不触发
			applyTriggerKeys(Set.of());
			LOG.warn(TurboLog.TAG + "[script] 远程会话读取触发键失败：{}", e.toString());
		}
	}

	/**
	 * 远程会话结束：内 VM 保持关闭，等玩家按 F6 重新开启。
	 *
	 * <p>会把配置里的引擎开关一起关掉。不关的话下一 tick 的 {@code if (!running) start()}
	 * 会自己把脚本拉起来——玩家刚在浏览器里调完，游戏里突然开始跑，是最坏的那种意外。</p>
	 */
	public void endRemoteSession() {
		if (status != Status.REMOTE) {
			return;
		}
		TurboMCConfig config = TurboMCConfig.get();
		if (config.scriptEngineEnabled) {
			config.scriptEngineEnabled = false;
			TurboMCConfig.save();
		}
		stop(Status.OFF, null);
		LOG.info(TurboLog.TAG + "[script] 远程会话结束，脚本引擎保持关闭");
	}

	/** 停止并记录原因：界面靠 {@link #statusText()} 区分「没开」「包坏了」「跑崩了」。 */
	private void stop(Status status, Text detail) {
		teardown();
		setStatus(status, detail);
		LOG.info(TurboLog.TAG + "[script] 已停止：{}", statusText().getString());
	}

	/**
	 * 只做收尾，不改状态。
	 *
	 * <p>故障分支（载入失败、运行期异常）在别处已经写好了状态，这里若再写一次就会把
	 * 具体原因覆盖成「已停止」，等于把唯一的诊断信息抹掉。</p>
	 */
	private void teardown() {
		teardown("引擎停止");
	}

	private void teardown(String reason) {
		running = false;
		scriptCount = 0;
		// 键表与包名一起清：分发器只看 resolvedTriggerKeys()，留着旧键表就等于「引擎关了
		// 但按下 W 仍会被派发成一次帽子」，线程会堆进一个不再推进的 VM。
		activeName = "";
		applyTriggerKeys(Set.of());
		// 松开按键、停住寻路与转向、清待发聊天与画框：这部分与「谁在跑」无关，
		// 控制会话的红方块也要用它（见 abortForRemote）
		releaseHeldActions(reason);
		// 规划器的静态字段抓着当前 ClientWorld；停止后不再规划，就该放开它
		PathPlanner.reset();
		// 上一份工程登记的监视器与未交付的回答不该留给下一份
		MonitorStore.clear();
		ScriptBridge.clearPendingAnswer();
		// 在途的 AI 请求同样属于上一份工程：回调落到已停止的 VM 上只会白跑，连接还得占着
		AiService.get().cancelAll();
		ChatState.clear();
	}

	/**
	 * 只收回「手上的动作」，不动引擎与 VM。
	 *
	 * <p>移动会话要先停：它下一 tick 会把前进键按回去，光松键没用。按键必须显式松：
	 * 脚本按住的键由 {@code KeyBindingMixin} 从读取端接管，表里还登记着就恒返回 true。</p>
	 */
	private void releaseHeldActions(String reason) {
		PathFollower.abort(reason);
		TurnSession.abort(reason);
		ScriptKeys.releaseEveryKey();
		// 后台驱动的锁定目标同样不能留给下一份工程，否则新脚本可能接着挖上一份的方块
		HeldAttackDriver.reset();
		GameActions.clearChatQueue();
		// 引擎停了就没人能再清除这些框：留着等于世界里多出一批谁也消不掉的线框
		FrameOverlay.clear();
	}

	/**
	 * 退出存档/服务器时的收尾。
	 *
	 * <p>总开关是持久化的：上一局按过 F6，配置里就留着 {@code true}，下一局进世界
	 * 的第一帧会自动跑起来，玩家没有机会选择。是否在这里复位由配置
	 * {@code disableEngineOnExit} 决定（默认开）。</p>
	 *
	 * <p>调用方必须保证在主线程执行：本方法会写配置文件，并与 tick 争用会话状态。</p>
	 */
	public void onWorldExit() {
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.shouldDisableEngineOnExit() || !config.scriptEngineEnabled) {
			return;
		}
		config.scriptEngineEnabled = false;
		TurboMCConfig.save();
		// 不等下一 tick 的 player==null 分支：断线回调这一帧世界引用可能还在，
		// 立刻收尾才能保证按键、会话与聊天队列在同一帧内释放干净。
		stop(Status.OFF_WORLD_EXIT, null);
		LOG.info(TurboLog.TAG + "[script] 已按配置关闭引擎，下次进入世界需按 F6 开启");
	}

	/**
	 * 只有「运行中 + 未被停止全部 + VM 健康」才接受外部触发。
	 *
	 * <p>缺了这道判断，引擎关闭后按键与聊天仍会 {@code startHat}：线程被压进
	 * {@code runtime.threads} 但 {@code _step} 不再调用，表现为只进不出的堆积。</p>
	 *
	 * <p>{@code status} 必须是 {@link Status#RUNNING}：没有启用包时 {@code running}
	 * 仍为真（留着等导入），但那一刻没有任何工程可派发，算「活跃」会让触发空跑（B6）。</p>
	 */
	public boolean active() {
		return running && !halted && healthy && status == Status.RUNNING;
	}

	/**
	 * 触发是否应当派发：游戏内引擎在跑，或远程会话接管中。
	 *
	 * <p>远程会话的内 VM 是停的，{@link #active()} 恒为 false；若触发源仍只看
	 * {@code active()}，「当按下 W」「当受伤」在远程模式下永远不触发——帽子表下发得再全
	 * 也没人喂它。</p>
	 */
	public boolean acceptsTriggers() {
		return active() || status == Status.REMOTE;
	}

	/**
	 * 分发一次边沿事件（受伤 / 死亡）。
	 *
	 * <p>其余触发各有入口：{@link #fireKey}、{@link #fireScreen}、{@link #fireChat}。
	 * 过滤发生在 VM 内部（字段匹配），这里只负责把事件翻译成帽子 opcode。</p>
	 */
	public void fire(String trigger) {
		if (status == Status.REMOTE) {
			// 远程会话：内 VM 是停的，帽子由浏览器那侧按 §7.5 的帽子表起
			switch (trigger) {
				case "event.damage" -> RemoteBridge.get().publishEvent("damage", null);
				case "event.death" -> RemoteBridge.get().publishEvent("death", null);
				// event.chat 走 fireChat（要带文本），event.start / event.tick 由绿旗与 VM 自己负责
				default -> {
				}
			}
			return;
		}
		if (!active()) {
			return;
		}
		String opcode = switch (trigger) {
			case "event.damage" -> "turbomc_whenDamaged";
			case "event.death" -> "turbomc_whenDeath";
			default -> null;
		};
		if (opcode != null) {
			RhinoVm.get().startHat(opcode, (String) null);
		}
	}

	/**
	 * 界面打开触发：按 {@code SCREEN} 字段匹配。
	 *
	 * <p>宿主把界面归成三类：{@code inventory}（玩家背包）、{@code container}（箱子/熔炉等
	 * 带容器的界面）、{@code other}（聊天、暂停、书、告示牌等）。派发时先发具体类别，
	 * 再发一次 {@code any}——所以「当打开（任意）」的脚本只会被第二发命中一次，
	 * 不会因为两类都发而重复启动。</p>
	 *
	 * <p>为什么要有这块积木：界面打开时按键是被拦截的（见 {@code TriggerDispatcher}），
	 * 「打开箱子就执行」这类脚本原本只能靠轮询，而它本质上是事件。</p>
	 */
	public void fireScreen(String kind) {
		if (kind == null || kind.isBlank()) {
			return;
		}
		if (status == Status.REMOTE) {
			JsonObject data = new JsonObject();
			data.addProperty("screen", kind);
			RemoteBridge.get().publishEvent("screen_open", data);
			return;
		}
		if (!active()) {
			return;
		}
		int started = RhinoVm.get().startHat("turbomc_whenScreenOpen", "SCREEN", kind);
		if (!"any".equals(kind)) {
			started += RhinoVm.get().startHat("turbomc_whenScreenOpen", "SCREEN", "any");
		}
		if (started == 0) {
			LOG.debug(TurboLog.TAG + "[script] 界面「{}」派发帽子但没起线程（工程里没有这块帽子？）", kind);
		} else {
			LOG.debug(TurboLog.TAG + "[script] 界面「{}」派发帽子，起线程 {}", kind, started);
		}
	}

	/**
	 * 按键触发：按 field 精确匹配，只有对应键的脚本会启动。
	 *
	 * <p>链路出问题时现象是「按了没反应」，而三种原因（键名没收集到 / 物理键没读到 /
	 * startHats 匹配不上）在日志里看起来一模一样：没有这行是前两步的问题，有这行但
	 * 起 0 个线程是 VM 匹配的问题。所以正常派发走 debug，只有「起了 0 个线程」才告警。</p>
	 *
	 * @param key 物理键名，与「当按下 [键]」收集到的键名精确匹配
	 */
	public void fireKey(String key) {
		if (key == null || key.isBlank()) {
			return;
		}
		if (status == Status.REMOTE) {
			JsonObject data = new JsonObject();
			data.addProperty("key", key);
			RemoteBridge.get().publishEvent("key", data);
			return;
		}
		if (!active()) {
			return;
		}
		int started = RhinoVm.get().startHat("event_whenkeypressed", "KEY_OPTION", key);
		if (started == 0) {
			LOG.warn(TurboLog.TAG + "[script] 按键「{}」派发帽子但没起线程（工程里没有这个键的帽子？）", key);
		} else {
			LOG.debug(TurboLog.TAG + "[script] 按键「{}」派发帽子，起线程 {}", key, started);
		}
	}

	/**
	 * 聊天触发：按每个「当聊天包含」积木的关键词过滤，只有命中的脚本才启动。
	 *
	 * <p>消息为 null 直接丢弃（上游拿不到文本时不必派发）；关键词为空则命中所有
	 * 「当聊天包含」帽子。</p>
	 */
	public void fireChat(String message) {
		if (message == null) {
			return;
		}
		if (status == Status.REMOTE) {
			// 回声过滤沿用游戏内规则：脚本自己发的消息不能被自己再触发一次
			if (!SelfChatEcho.isEcho(message)) {
				JsonObject data = new JsonObject();
				data.addProperty("text", message);
				RemoteBridge.get().publishEvent("chat", data);
			}
			return;
		}
		if (!active()) {
			return;
		}
		// 脚本自己发的聊天会被服务端回传，若照常触发就会「自己触发自己」
		if (SelfChatEcho.isEcho(message)) {
			return;
		}
		RhinoVm.get().startChatHat(message);
	}

	/**
	 * 服务端消息通道的触发：代理服把玩家聊天包成 system 消息下发时走这里。
	 *
	 * <p>与 {@link #fireChat} 有两处刻意的差别：</p>
	 *
	 * <ol>
	 *   <li><b>只启动关键词可确定的帽子</b>（{@code chatServerAnyMatch} 为 {@code false} 时）。
	 *       这个通道里混着插件广告、加入离开提示、抢购倒计时，无关键词的帽子跟着走会被刷爆。
	 *       关键词是变量的仍会被精确求值——见 {@code __tmcResolveKeyword}。</li>
	 *   <li><b>命中才打日志</b>：这个通道的消息量在每分钟几十条，正常派发打 info 会把日志淹掉；
	 *       而「一条都不打」又让线上排查无从下手，所以只在真的起了线程时留一行。</li>
	 * </ol>
	 *
	 * <p>{@code ChatState} 的写入由调用方（事件源）负责，与玩家聊天通道保持同序：
	 * 先记录、再派发，脚本读到的就是触发它的那句话。</p>
	 */
	public void fireServerChat(String message) {
		if (message == null || message.isEmpty()) {
			return;
		}
		if (status == Status.REMOTE) {
			// 远程侧只有一种聊天匹配器（空关键词即全匹配），表达不了 chatServerAnyMatch=false
			// 那套「只起有关键词的帽子」的规则，这里按普通聊天转发，差异记在 §7.5
			if (!SelfChatEcho.isEcho(message)) {
				JsonObject data = new JsonObject();
				data.addProperty("text", message);
				data.addProperty("server", true);
				RemoteBridge.get().publishEvent("chat", data);
			}
			return;
		}
		if (!active()) {
			return;
		}
		if (SelfChatEcho.isEcho(message)) {
			return;
		}
		int started = RhinoVm.get().startChatHat(message,
				TurboMCConfig.get().chatServerAnyMatch);
		if (started > 0) {
			LOG.info(TurboLog.TAG + "[chat] 服务端消息命中帽子 {} 个", started);
		} else {
			LOG.debug(TurboLog.TAG + "[chat] 服务端消息未命中帽子");
		}
	}

	/** 预解析后的触发键表，供边沿检测直接读键码。 */
	public List<TriggerKey> resolvedTriggerKeys() {
		return cachedResolvedKeys;
	}

	/**
	 * 更新触发键表与其预解析结果。
	 *
	 * <p><b>必须成对更新</b>：只写 {@code cachedTriggerKeys} 会让边沿检测继续用上一份键码。
	 * 所有设置键表的地方（启动、远程上下文、收尾）都走这里，避免六处各写一遍。</p>
	 */
	private void applyTriggerKeys(Set<String> keys) {
		cachedTriggerKeys = keys;
		if (keys.isEmpty()) {
			cachedResolvedKeys = List.of();
			return;
		}
		List<TriggerKey> resolved = new ArrayList<>(keys.size());
		for (String key : keys) {
			if ("any".equalsIgnoreCase(key)) {
				resolved.add(new TriggerKey(key, ANY_KEY_CODE));
				continue;
			}
			InputUtil.Key parsed = InputKeys.resolve(key);
			resolved.add(new TriggerKey(key,
					parsed == InputUtil.UNKNOWN_KEY ? UNKNOWN_KEY_CODE : parsed.getCode()));
		}
		cachedResolvedKeys = List.copyOf(resolved);
	}

	/**
	 * 引擎阶段。
	 *
	 * <p>与「是否运行」分开：{@code running} 只说明 VM 在推进，状态还要说明<b>为什么</b>。
	 * 这几种情况在界面上若都显示同一句「已停止」，玩家无法判断是自己没开、包坏了，
	 * 还是脚本把自己跑崩了。</p>
	 */
	public enum Status {
		/** 总开关或引擎开关关闭。 */
		OFF,
		/** 退出世界时按配置自动关闭。 */
		OFF_WORLD_EXIT,
		/** 没有启用任何脚本包。 */
		NO_PACK,
		/** 还没有进入世界。 */
		NO_WORLD,
		/** 正在运行。 */
		RUNNING,
		/** 停止全部，需按 F6 重开。 */
		HALTED,
		/** 浏览器远程会话进行中：内 VM 让位，由浏览器那侧驱动。 */
		REMOTE,
		/** 工程读取 / 启动失败。 */
		LOAD_FAILED,
		/** 运行期异常，VM 已停止。 */
		RUNTIME_ERROR;

		/**
		 * 引擎关闭时，该状态是否属于「过期现场」。
		 *
		 * <p>只认这两个：{@link #NO_WORLD} 是标题界面（或引擎关闭时 {@code restart()}）写的，
		 * {@link #OFF_WORLD_EXIT} 是上一局退出时写的。人已经在世界里时它们都是假话。
		 * 故障态必须排除在外——把 {@code LOAD_FAILED} 改成「已关闭」等于抹掉唯一的诊断信息。</p>
		 */
		public boolean staleWhenEngineOff() {
			return this == NO_WORLD || this == OFF_WORLD_EXIT;
		}
	}

	public Status status() {
		return status;
	}

	/** 状态短语（不含具体原因）。 */
	public Text statusText() {
		return switch (status) {
			case OFF -> Text.translatable("status.turbomc.off");
			case OFF_WORLD_EXIT -> Text.translatable("status.turbomc.off_world_exit");
			case NO_PACK -> Text.translatable("status.turbomc.no_pack");
			case NO_WORLD -> Text.translatable("status.turbomc.no_world");
			case RUNNING -> activeName.isEmpty()
					? Text.translatable("status.turbomc.no_pack")
					: Text.translatable("status.turbomc.running", activeName);
			case HALTED -> Text.translatable("status.turbomc.halted");
			case REMOTE -> Text.translatable("status.turbomc.remote");
			case LOAD_FAILED -> Text.translatable("status.turbomc.load_failed");
			case RUNTIME_ERROR -> Text.translatable("status.turbomc.runtime_error");
		};
	}

	/** 具体原因：载入失败 / 运行期异常的摘要，正常时为空。 */
	public Text statusDetail() {
		return detail;
	}

	/** 异常完整正文（含调用栈）；正常时为空，仅供运行面板滚动展示。 */
	public Text statusDetailFull() {
		return detailFull;
	}

	/** 拼成一行的状态（含原因），HUD 与列表页用。 */
	public String hudLine() {
		String base = statusText().getString();
		String extra = detail.getString();
		return extra.isEmpty() ? base : base + "：" + extra;
	}

	/** 状态颜色：绿=运行，黄=停止全部，蓝=浏览器接管，红=故障，灰=未运行。 */
	public int statusColor() {
		return switch (status) {
			case RUNNING -> 0xFF55FF55;
			case HALTED -> 0xFFFFD54F;
			case REMOTE -> 0xFF55DDFF;
			case LOAD_FAILED, RUNTIME_ERROR -> 0xFFFF5555;
			default -> 0xFF9A9A9A;
		};
	}

	private void setStatus(Status status, Text detail) {
		setStatus(status, detail, Text.empty());
	}

	/** 带完整正文的状态；非故障路径把 detailFull 清空，避免旧堆栈留在面板里。 */
	private void setStatus(Status status, Text detail, Text detailFull) {
		this.status = status;
		this.detail = detail == null ? Text.empty() : detail;
		this.detailFull = detailFull == null ? Text.empty() : detailFull;
	}

	/** 异常摘要：HUD 一行只放得下几十个字。 */
	private static String shorten(String text) {
		if (text == null) {
			return "";
		}
		int limit = 60;
		if (text.codePointCount(0, text.length()) <= limit) {
			return text;
		}
		return text.substring(0, text.offsetByCodePoints(0, limit)) + "…";
	}

	/**
	 * 热重载：按配置间隔检查 {@code imports/}，变化则同步；启用中的包被更新时重启引擎。
	 *
	 * <p>这是「Ctrl+S 就生效」的实现。三个刻意的取舍：</p>
	 *
	 * <ul>
	 *   <li><b>按间隔轮询，不注册文件监听</b>：WatchService 在 Windows 上对「整体覆盖」
	 *       常报 ENTRY_MODIFY 多次、偶尔漏报，且要额外线程；每 2 秒扫一个只有几个文件的
	 *       目录，成本远低于维护一个监听器的坑。</li>
	 *   <li><b>指纹不取目录 mtime</b>：Windows 上覆盖同名文件不更新父目录时间，会永远不触发。</li>
	 *   <li><b>只在启用中的包被更新时重启</b>：导入一个新包不该打断正在跑的脚本。</li>
	 * </ul>
	 */
	private void pollAutoReload() {
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.shouldAutoReload()) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastReloadCheckMs < config.reloadIntervalMsValue()) {
			return;
		}
		lastReloadCheckMs = now;

		PackStore.SyncResult result = PackStore.get().pollImports();
		if (result == null || (result.added() == 0 && result.updated() == 0)) {
			return;
		}
		if (!result.activeUpdated()) {
			LOG.info(TurboLog.TAG + "[script] 热重载：新增 {}，更新 {}", result.added(), result.updated());
			return;
		}
		if (!running) {
			if (config.unattendedEnabled() && config.scriptEngineEnabled) {
				if (status == Status.REMOTE) {
					// 内 VM 已让位：包更新留到会话结束后的首次启动。这里若照常写 reloadNotice，
					// 玩家会以为内 VM 真的重载了，而它连工程都没载。
					LOG.info(TurboLog.TAG + "[script] 无人值守：启用中的包已更新（远程让位中，会话结束后生效）");
					return;
				}
				// 无人值守下「引擎没跑」正是最需要重载的时刻：载入失败停在那里时，
				// 换掉文件是唯一能自愈的动作，而没有人会去按 F6。
				reloadNotice = Text.translatable("status.turbomc.reloaded");
				LOG.info(TurboLog.TAG + "[script] 无人值守：启用中的包已更新，重新载入");
				restartAttempts = 0;
				restart();
				return;
			}
			// 引擎没在跑：包已更新，但没人会看到提示。下次按 F6 自然加载新版本。
			LOG.info(TurboLog.TAG + "[script] 热重载：启用中的包已更新（引擎未运行）");
			return;
		}
		// 提示留到下一次 start() 成功后再显示：此刻 restart 会把状态重置成 NO_WORLD
		reloadNotice = Text.translatable("status.turbomc.reloaded");
		LOG.info(TurboLog.TAG + "[script] 热重载：启用中的包已更新，重启引擎");
		restart();
	}

	/**
	 * 只在引擎真正运行时重启（换包这类「改了就该生效」的操作）。
	 *
	 * <p>不满足条件时**只落盘**，让新值在下次启动生效，而不是无条件 {@link #restart()}：</p>
	 * <ul>
	 *   <li>引擎开关关闭时重启会闪一帧「载入中」，并把键表/寻路/监视器清空一遍；</li>
	 *   <li>{@link Status#HALTED} 是脚本自己「停止全部」的结果，面板上一次换包不该把它
	 *       静默解除——那等于用户脚本的叫停被无关操作撤销；</li>
	 *   <li>{@link Status#REMOTE} 时内 VM 已让位，重启会抢浏览器的工程。</li>
	 * </ul>
	 *
	 * @param reason 日志里的动作说明
	 * @return {@code true} 表示已重启；{@code false} 表示下次启动生效
	 */
	public boolean reloadIfRunning(String reason) {
		if (!TurboMCConfig.get().scriptEngineEnabled || status != Status.RUNNING) {
			return false;
		}
		LOG.info(TurboLog.TAG + "[script] {}：重启引擎（{}）", reason == null ? "配置变更" : reason, activeName);
		restart();
		return true;
	}

	/**
	 * 重启：下次 tick 重新载入当前启用的包。
	 *
	 * <p><b>远程调试（{@code REMOTE}）下不重启</b>：内 VM 已让位，真正在跑的是浏览器侧那份工程。
	 * 这里若把状态改写成 {@code NO_WORLD}，下一 tick 的 {@code if (!running) start()} 就会拉起
	 * 内 VM，与浏览器同时驱动同一个玩家——按键、寻路、聊天、画框全部双份，坐标互相踩。
	 * 该状态下只重算远程会话要用的上下文（包名与触发键）。</p>
	 */
	public void restart() {
		if (status == Status.REMOTE) {
			refreshRemoteContext();
			LOG.info(TurboLog.TAG + "[script] 远程调试中：重启请求改为只重算键表，内 VM 保持让位");
			return;
		}
		// 收尾与「停止」同一条路径（键表、寻路、转向、监视器、AI、聊天队列、画框），
		// 这里只补重启独有的状态复位
		teardown("切换工程");
		halted = false;
		healthy = true;
		// 重启是「重新来过」，配额用尽的提示也应该能再出现一次
		unattendedGaveUp = false;
		// 故障标志复位后，状态也要跟着复位：下一次 tick 会重新判定成运行中/无包
		setStatus(Status.NO_WORLD, null);
		// 旧工程收过的消息不该挡住新工程
		ChatGate.reset();
	}

	/**
	 * 「停止全部」后按 F6：直接重开一次，不经过「先关再开」。
	 *
	 * <p>HALTED 时开关本来就是 true（否则 tick 早就走到关闭分支了），所以按键那侧
	 * 再反转一次只会先把引擎关掉，玩家要按两下才回来，而 HUD 明明写着「按 F6 重新开启」
	 * （DEF-02）。这里把这一下直接消费成重启。</p>
	 *
	 * @return {@code true} 表示确实处于「停止全部」并已重启，调用方不要再反转开关
	 */
	public boolean resumeFromHalt() {
		if (!halted) {
			return false;
		}
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.scriptEngineEnabled) {
			// halted 只可能在开关为真时产生；这里兜一手，避免留下「开了却不跑」的组合
			config.scriptEngineEnabled = true;
			TurboMCConfig.save();
		}
		restart();
		LOG.info(TurboLog.TAG + "[script] 从「停止全部」直接重开");
		return true;
	}

	/** 外部切换开关的结果；调用方据此决定提示文案。 */
	public enum ToggleResult {
		/** 远程会话进行中，内 VM 已让位，此时翻开关没有意义。 */
		REJECTED_REMOTE,
		/** 从「停止全部」直接重开：开关本来就是开的，不算翻转。 */
		RESUMED,
		/** 现在开着。 */
		ON,
		/** 现在关着。 */
		OFF
	}

	/**
	 * 外部切换引擎开关（F6 与远程面板共用的唯一入口）。
	 *
	 * <p>按键与面板走同一条路，语义不会漂移：远程会话拒翻、「停止全部」直接重开、
	 * 打开时清闩锁。任何一处自己写「改配置 + 保存」，都会漏掉其中一段。</p>
	 */
	public ToggleResult toggleFromHost() {
		if (status == Status.REMOTE) {
			return ToggleResult.REJECTED_REMOTE;
		}
		if (resumeFromHalt()) {
			return ToggleResult.RESUMED;
		}
		boolean enabled = !TurboMCConfig.get().scriptEngineEnabled;
		applyEnabled(enabled);
		return enabled ? ToggleResult.ON : ToggleResult.OFF;
	}

	/**
	 * 外部把开关设成确定值（远程面板的「开始 / 停止」）。
	 *
	 * <p>与 {@link #toggleFromHost()} 同一套语义，只是方向确定。已经是目标值时不动——
	 * 面板重复点「开始」不该把正在跑的工程重启一遍。</p>
	 */
	public ToggleResult setEnabledFromHost(boolean enabled) {
		if (status == Status.REMOTE) {
			return ToggleResult.REJECTED_REMOTE;
		}
		if (enabled && halted) {
			resumeFromHalt();
			return ToggleResult.RESUMED;
		}
		applyEnabled(enabled);
		return enabled ? ToggleResult.ON : ToggleResult.OFF;
	}

	/**
	 * 落盘并应用开关。
	 *
	 * <p>打开时必须 {@link #restart()}：只把配置改成 true 复位不了两个闩锁
	 * （{@code healthy=false}、{@code halted=true}），表现是「开了但脚本一动不动」。</p>
	 */
	private void applyEnabled(boolean enabled) {
		TurboMCConfig config = TurboMCConfig.get();
		if (config.scriptEngineEnabled == enabled) {
			// 已经开着但 VM 没在推进（例如无包 / 无世界）：补一次重启，让下一 tick 重新判定
			if (enabled && !running) {
				restart();
			}
			return;
		}
		config.scriptEngineEnabled = enabled;
		TurboMCConfig.save();
		LOG.info(TurboLog.TAG + "[script] 开关切换为 {}", enabled);
		if (enabled) {
			restartAttempts = 0;
			nextRestartAt = 0;
			restart();
		} else {
			restartAttempts = 0;
			nextRestartAt = 0;
			// 立即停，不等下一 tick：面板点完要能马上看到 OFF
			stop(Status.OFF, null);
		}
	}

	public int scriptCount() {
		return scriptCount;
	}

	/** 当前运行的包名，没有则为空串。 */
	public String activeName() {
		return activeName;
	}
}
