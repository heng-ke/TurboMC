package xyz.turbomc.client.script.remote;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.config.PathEffort;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.detect.HeadlessDetect;
import xyz.turbomc.client.script.ScriptEngine;
import xyz.turbomc.client.script.store.PackStore;
import xyz.turbomc.client.script.store.ScriptPack;
import xyz.turbomc.TurboLog;

/**
 * {@code control} 会话的业务侧：改配置、控制引擎。
 *
 * <p><b>只在主线程调用</b>。{@link RemoteBridge} 的入站回调跑在 WebSocket I/O 线程上，
 * 由它投递过来；本类不做任何线程切换，避免两处各写一套。</p>
 *
 * <p><b>为什么不是「复用 drive 会话」</b>：{@code drive} 一握手就让内 VM 让位，
 * 而控制会话的全部意义正是「不下线也能操作」。两者的生命周期、状态归属都不同，
 * 共用一条路径迟早会把 REMOTE 状态写脏。</p>
 *
 * <p>字段白名单是手写的 switch 而不是反射：反射会把 {@code ai.apiKey} 这类
 * 只写不读的字段、以及内部状态一起暴露出去，而白名单的价值就在于「没列出来的碰不到」。</p>
 */
public final class ControlService {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/control");
	private static final Gson GSON = new Gson();
	private static final ControlService INSTANCE = new ControlService();

	/** 连续改数值（拖滑块）时的写盘间隔；整文件替换，太快只会打满磁盘。 */
	private static final long SAVE_DEBOUNCE_MS = 400L;

	/** 字段的生效级别，决定回执里怎么写、以及要不要触发引擎动作。 */
	public enum Grade {
		/** 下一 tick 就读到，无需重启。 */
		LIVE("live"),
		/** 改完要重启引擎才生效。 */
		ENGINE("engine"),
		/** 需要重启客户端。 */
		PROCESS("process");

		public final String id;

		Grade(String id) {
			this.id = id;
		}
	}

	private boolean dirty;
	private long lastSaveAt;

	private ControlService() {
	}

	public static ControlService get() {
		return INSTANCE;
	}

	/** 主线程 tick：把攒下的配置改动落一次盘。 */
	public void tick() {
		if (!dirty) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastSaveAt < SAVE_DEBOUNCE_MS) {
			return;
		}
		flush();
	}

	private void flush() {
		dirty = false;
		lastSaveAt = System.currentTimeMillis();
		TurboMCConfig.save();
	}

	private void requestSave(boolean immediate) {
		dirty = true;
		if (immediate) {
			flush();
		}
	}

	// ---- 引擎控制 ----

	/**
	 * 处理 {@code {"t":"engine","op":"start|stop|reload|status","id":"..."}}。
	 *
	 * <p>start / stop 走 {@link ScriptEngine#setEnabledFromHost(boolean)}——与 F6 同一个入口。
	 * 自己写「改配置 + 保存」会漏掉 {@code restart()}，表现为面板点了开始、脚本一动不动。</p>
	 */
	public void handleEngine(JsonObject message) {
		String id = optString(message, "id");
		String op = optString(message, "op");
		switch (op) {
			case "start" -> replyEngine(id, ScriptEngine.get().setEnabledFromHost(true));
			case "stop" -> replyEngine(id, ScriptEngine.get().setEnabledFromHost(false));
			case "reload" -> {
				ScriptEngine.get().restart();
				JsonObject ret = base(RemoteProtocol.T_ENGINE, id);
				ret.addProperty("ok", true);
				ret.addProperty("result", "reload");
				send(ret);
				LOG.info(TurboLog.TAG + "[control] 远程请求重启引擎");
			}
			case "status" -> {
				JsonObject ret = base(RemoteProtocol.T_ENGINE, id);
				ret.addProperty("ok", true);
				ret.add("state", engineState());
				send(ret);
			}
			default -> fail(RemoteProtocol.T_ENGINE, id, RemoteProtocol.E_INTERNAL,
					"未知的引擎操作：" + op);
		}
	}

	private void replyEngine(String id, ScriptEngine.ToggleResult result) {
		JsonObject ret = base(RemoteProtocol.T_ENGINE, id);
		switch (result) {
			case REJECTED_REMOTE -> {
				ret.addProperty("ok", false);
				ret.addProperty("code", RemoteProtocol.E_MODE);
				ret.addProperty("error", "远程会话进行中，内 VM 已让位");
			}
			case RESUMED -> {
				ret.addProperty("ok", true);
				ret.addProperty("result", "resumed");
			}
			case ON -> {
				ret.addProperty("ok", true);
				ret.addProperty("result", "on");
			}
			case OFF -> {
				ret.addProperty("ok", true);
				ret.addProperty("result", "off");
			}
		}
		ret.add("state", engineState());
		send(ret);
	}

	/** 引擎状态快照：字段与 HUD 同源，面板不再自己拼一套文案。 */
	public static JsonObject engineState() {
		ScriptEngine engine = ScriptEngine.get();
		JsonObject state = new JsonObject();
		state.addProperty("status", engine.status().name());
		state.addProperty("text", engine.statusText().getString());
		state.addProperty("pack", engine.activeName());
		state.addProperty("scripts", engine.scriptCount());
		state.addProperty("detail", engine.statusDetail().getString());
		state.addProperty("enabled", TurboMCConfig.get().scriptEngineEnabled);
		return state;
	}

	// ---- 配置读写 ----

	/**
	 * 处理 {@code {"t":"config","op":"get"}} 或 {@code {"op":"set","name":"...","value":...}}。
	 */
	public void handleConfig(JsonObject message) {
		String id = optString(message, "id");
		String op = optString(message, "op");
		if ("get".equals(op)) {
			JsonObject ret = base(RemoteProtocol.T_CONFIG_STATE, id);
			ret.addProperty("ok", true);
			ret.add("values", configValues());
			send(ret);
			return;
		}
		if (!"set".equals(op)) {
			fail(RemoteProtocol.T_CONFIG_STATE, id, RemoteProtocol.E_INTERNAL,
					"未知的配置操作：" + op);
			return;
		}
		String name = optString(message, "name");
		JsonElement value = message.get("value");
		if (value == null) {
			fail(RemoteProtocol.T_CONFIG_STATE, id, RemoteProtocol.E_VALUE, "缺少 value");
			return;
		}
		Grade grade;
		try {
			grade = apply(name, value);
		} catch (IllegalArgumentException e) {
			fail(RemoteProtocol.T_CONFIG_STATE, id, RemoteProtocol.E_VALUE, e.getMessage());
			return;
		} catch (UnsupportedOperationException e) {
			fail(RemoteProtocol.T_CONFIG_STATE, id, RemoteProtocol.E_FIELD, e.getMessage());
			return;
		}
		JsonObject ret = base(RemoteProtocol.T_CONFIG_STATE, id);
		ret.addProperty("ok", true);
		ret.addProperty("name", name);
		ret.addProperty("grade", grade.id);
		ret.add("values", configValues());
		send(ret);
	}

	/**
	 * 写一个字段。
	 *
	 * @throws UnsupportedOperationException 字段不在白名单
	 * @throws IllegalArgumentException      类型或范围不合法
	 */
	private Grade apply(String name, JsonElement value) {
		TurboMCConfig config = TurboMCConfig.get();
		switch (name) {
			// ---- 开关与数值：下一 tick 生效 ----
			case "masterEnabled" -> {
				config.masterEnabled = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "scratchVmBudgetMs" -> {
				config.scratchVmBudgetMs = clampInt(name, value, 1, 32);
				requestSave(false);
				return Grade.LIVE;
			}
			case "reloadIntervalMs" -> {
				config.reloadIntervalMs = clampInt(name, value, 500, 30_000);
				requestSave(false);
				return Grade.LIVE;
			}
			case "monitorListItems" -> {
				config.monitorListItems = clampInt(name, value, 1, 20);
				requestSave(false);
				return Grade.LIVE;
			}
			case "hudOffsetX" -> {
				config.hudOffsetX = clampDouble(name, value, 0, 100);
				requestSave(false);
				return Grade.LIVE;
			}
			case "hudOffsetY" -> {
				config.hudOffsetY = clampDouble(name, value, 0, 100);
				requestSave(false);
				return Grade.LIVE;
			}
			case "autoReload" -> {
				config.autoReload = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "keepRunningWhenUnfocused" -> {
				config.keepRunningWhenUnfocused = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			// ---- 引擎开关：走 F6 同一入口，保证闩锁被清 ----
			case "scriptEngineEnabled" -> {
				ScriptEngine.get().setEnabledFromHost(bool(name, value));
				return Grade.ENGINE;
			}
			// ---- 引擎生命周期：下一 tick 生效 ----
			case "disableEngineOnExit" -> {
				config.disableEngineOnExit = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			// ---- 寻路：下一 tick 由 PathFollower / PathPlanner 读取 ----
			case "pathArriveHorizontal" -> {
				config.pathing.arriveHorizontal = clampDouble(name, value, 0.30, 1.20);
				requestSave(false);
				return Grade.LIVE;
			}
			case "pathArriveVertical" -> {
				config.pathing.arriveVertical = clampDouble(name, value, 0.50, 0.90);
				requestSave(false);
				return Grade.LIVE;
			}
			case "pathNodeReach" -> {
				config.pathing.nodeReach = clampDouble(name, value, 0.35, 0.60);
				requestSave(false);
				return Grade.LIVE;
			}
			case "pathAccuracy" -> {
				config.pathing.accuracy = clampInt(name, value, 0, 2);
				requestSave(false);
				return Grade.LIVE;
			}
			case "pathStandTurnDeg" -> {
				config.pathing.standTurnDeg = clampDouble(name, value, 20.0, 60.0);
				requestSave(false);
				return Grade.LIVE;
			}
			case "pathEffort" -> {
				String effort = string(name, value).trim().toLowerCase(java.util.Locale.ROOT);
				config.pathing.effort = switch (effort) {
					case "light" -> PathEffort.LIGHT;
					case "normal" -> PathEffort.NORMAL;
					case "heavy" -> PathEffort.HEAVY;
					default -> throw new IllegalArgumentException(
							"pathEffort 只能是 light / normal / heavy");
				};
				requestSave(true);
				return Grade.LIVE;
			}
			case "pathMaxDistance" -> {
				config.pathing.maxDistance = clampInt(name, value, 32, 192);
				requestSave(false);
				return Grade.LIVE;
			}
			// ---- 聊天 ----
			case "chatIntervalTicks" -> {
				config.chatIntervalTicks = clampInt(name, value, 1, 20);
				requestSave(false);
				return Grade.LIVE;
			}
			case "chatMaxSegments" -> {
				config.chatMaxSegments = clampInt(name, value, 1, 16);
				requestSave(false);
				return Grade.LIVE;
			}
			case "chatFromServerMessages" -> {
				config.chatFromServerMessages = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "chatServerAnyMatch" -> {
				config.chatServerAnyMatch = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "autoRespawn" -> {
				config.autoRespawn = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			// ---- 显示与 HUD ----
			case "hudMaxBubbles" -> {
				config.hudMaxBubbles = clampInt(name, value, 1, 6);
				requestSave(false);
				return Grade.LIVE;
			}
			case "hudBubbleHoldMs" -> {
				config.hudBubbleHoldMs = clampInt(name, value, 1000, 15_000);
				requestSave(false);
				return Grade.LIVE;
			}
			case "frameMaxBoxes" -> {
				config.frameMaxBoxes = clampInt(name, value, 16, 512);
				requestSave(false);
				return Grade.LIVE;
			}
			case "frameLineWidth" -> {
				config.frameLineWidth = clampInt(name, value, 1, 10);
				requestSave(false);
				return Grade.LIVE;
			}
			case "waitInSeconds" -> {
				config.waitInSeconds = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "showPath" -> {
				config.showPath = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "showPathHud" -> {
				config.showPathHud = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "showActionStats" -> {
				config.showActionStats = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "guiReflectLabels" -> {
				config.guiReflectLabels = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "aiHudHoldSeconds" -> {
				config.ai.hudHoldSeconds = clampInt(name, value, 1, 20);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiHudMaxRows" -> {
				config.ai.hudMaxRows = clampInt(name, value, 1, 5);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiHudReplyChars" -> {
				config.ai.hudReplyChars = clampInt(name, value, 8, 64);
				requestSave(false);
				return Grade.LIVE;
			}
			// ---- 无人值守 ----
			case "unattendedEnabled" -> {
				config.unattended.enabled = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			case "unattendedPack" -> {
				String wanted = string(name, value).trim();
				// 空串 = 面板上的「沿用启用中的包」：只撤掉显式指定，不动 index.json
				if (wanted.isEmpty()) {
					config.unattended.pack = "";
					requestSave(true);
					LOG.info(TurboLog.TAG + "[control] 面板选择「沿用启用中的包」，不再显式指定");
					return Grade.LIVE;
				}
				ScriptPack target = findPack(wanted);
				if (target == null) {
					// 静默回落会把面板留在一个「实际不存在的包」上，两处信息永远对不上
					throw new IllegalArgumentException("没有这个包：" + wanted);
				}
				// 单一真相：index.json 与 unattended.pack 指向同一个包，
				// F7 的启用圆点与面板选择因此同步，不会再出现「显示 A、实际跑 B」
				PackStore.get().setActive(target);
				config.unattended.pack = target.fileName;
				requestSave(true);
				boolean reloaded = ScriptEngine.get().reloadIfRunning("面板切换工程");
				LOG.info(TurboLog.TAG + "[control] 面板切包 → {}（{}）", target.fileName,
						reloaded ? "内 VM 已重启" : "引擎未运行 / 自停 / 让位，下次启动生效");
				// 已重启就不必再提示「需重启引擎」；没重启时才把「下次启动生效」说清楚
				return reloaded ? Grade.LIVE : Grade.ENGINE;
			}
			case "unattendedOnHalt" -> {
				String mode = string(name, value).trim().toLowerCase(java.util.Locale.ROOT);
				if (!mode.equals("stop") && !mode.equals("restart")) {
					throw new IllegalArgumentException("unattendedOnHalt 只能是 stop 或 restart");
				}
				config.unattended.onHalt = mode;
				requestSave(true);
				return Grade.LIVE;
			}
			case "unattendedMaxRestarts" -> {
				config.unattended.maxRestarts = clampInt(name, value, 1, 20);
				requestSave(false);
				return Grade.LIVE;
			}
			case "unattendedBackoffMs" -> {
				config.unattended.backoffMs = clampInt(name, value, 500, 300_000);
				requestSave(false);
				return Grade.LIVE;
			}
			// ---- 远程桥：都在下一 tick 生效（监听参数变更会就地重绑，不必重启进程） ----
			case "devEnabled" -> {
				config.dev.enabled = bool(name, value);
				// 无头下自动开启会每 tick 把「关」掰回「开」，这里显式抑制，
				// 否则面板上的开关是假的（拉锯）
				if (config.dev.enabled) {
					HeadlessDetect.resumeAuto();
				} else {
					HeadlessDetect.suppressAuto();
				}
				requestSave(true);
				return Grade.LIVE;
			}
			case "devPort" -> {
				config.dev.port = clampInt(name, value, 0, 65_535);
				requestSave(true);
				// 端口/地址的热重绑在 RemoteBridge.tick 里（B12），不是「重启进程才生效」
				return Grade.LIVE;
			}
			case "devBindAddress" -> {
				String address = string(name, value).trim();
				if (address.isEmpty()) {
					throw new IllegalArgumentException("devBindAddress 不能为空");
				}
				config.dev.bindAddress = address;
				requestSave(true);
				return Grade.LIVE;
			}
			case "devInstanceName" -> {
				config.dev.instanceName = string(name, value).trim();
				requestSave(true);
				return Grade.LIVE;
			}
			case "devToken" -> {
				// 只写不回显：写入后 RemoteBridge.tick 检测到令牌变化会断开现有连接——
				// 这正是「换令牌」的意义，旧令牌必须立刻失效
				config.setRemoteToken(string(name, value).trim());
				return Grade.LIVE;
			}
			case "devHeadlessDetect" -> {
				String mode = string(name, value).trim().toLowerCase(java.util.Locale.ROOT);
				if (!mode.equals("auto") && !mode.equals("always") && !mode.equals("never")) {
					throw new IllegalArgumentException(
							"devHeadlessDetect 只能是 auto / always / never");
				}
				config.dev.headlessDetect = mode;
				requestSave(true);
				return Grade.LIVE;
			}
			case "devAutoEnableOnHeadless" -> {
				config.dev.autoEnableOnHeadless = bool(name, value);
				requestSave(true);
				return Grade.LIVE;
			}
			// ---- 只写：写入即生效，但永不回显（见 configValues） ----
			case "aiBaseUrl" -> {
				config.ai.baseUrl = string(name, value).trim();
				requestSave(true);
				return Grade.LIVE;
			}
			case "aiApiKey" -> {
				config.ai.apiKey = string(name, value).trim();
				requestSave(true);
				return Grade.LIVE;
			}
			case "aiModel" -> {
				config.ai.model = string(name, value).trim();
				requestSave(true);
				return Grade.LIVE;
			}
			case "aiTemperature" -> {
				config.ai.temperature = clampDouble(name, value, 0.0, 2.0);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiMaxTokens" -> {
				config.ai.maxTokens = clampInt(name, value,
						TurboMCConfig.MIN_MAX_TOKENS, TurboMCConfig.MAX_MAX_TOKENS);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiTimeoutMs" -> {
				config.ai.timeoutMs = clampInt(name, value,
						TurboMCConfig.MIN_TIMEOUT_MS, TurboMCConfig.MAX_TIMEOUT_MS);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiHistoryTurns" -> {
				config.ai.historyTurns = clampInt(name, value, 0, 50);
				requestSave(false);
				return Grade.LIVE;
			}
			case "aiMaxConcurrent" -> {
				config.ai.maxConcurrent = clampInt(name, value, 1, 16);
				requestSave(false);
				return Grade.LIVE;
			}
			default -> throw new UnsupportedOperationException("字段不在白名单：" + name);
		}
	}

	/** 面板要显示的当前值。密钥类字段一律返回空串，只表示「已设置 / 未设置」。 */
	private static JsonObject configValues() {
		TurboMCConfig config = TurboMCConfig.get();
		JsonObject out = new JsonObject();
		out.addProperty("masterEnabled", config.masterEnabled);
		out.addProperty("scriptEngineEnabled", config.scriptEngineEnabled);
		out.addProperty("scratchVmBudgetMs", config.scratchVmBudgetMs);
		out.addProperty("reloadIntervalMs", config.reloadIntervalMs);
		out.addProperty("monitorListItems", config.monitorListItems);
		out.addProperty("hudOffsetX", config.hudOffsetX);
		out.addProperty("hudOffsetY", config.hudOffsetY);
		out.addProperty("autoReload", config.shouldAutoReload());
		out.addProperty("keepRunningWhenUnfocused", config.shouldKeepRunningWhenUnfocused());
		out.addProperty("disableEngineOnExit", config.shouldDisableEngineOnExit());
		// ---- 寻路（与 PathFollower / PathPlanner 同一份 getter）----
		out.addProperty("pathArriveHorizontal", config.pathArriveHorizontal());
		out.addProperty("pathArriveVertical", config.pathArriveVertical());
		out.addProperty("pathNodeReach", config.pathNodeReach());
		out.addProperty("pathAccuracy", config.pathAccuracy());
		out.addProperty("pathStandTurnDeg", config.pathStandTurnDeg());
		out.addProperty("pathEffort", config.pathEffort().name().toLowerCase(java.util.Locale.ROOT));
		out.addProperty("pathMaxDistance", config.pathMaxDistance());
		// ---- 聊天 ----
		out.addProperty("chatIntervalTicks", config.chatIntervalTicksValue());
		out.addProperty("chatMaxSegments", config.chatMaxSegmentsValue());
		out.addProperty("chatFromServerMessages", config.chatFromServerMessages);
		out.addProperty("chatServerAnyMatch", config.chatServerAnyMatch);
		out.addProperty("autoRespawn", config.autoRespawn);
		// ---- 显示与 HUD ----
		out.addProperty("hudMaxBubbles", config.hudBubbleLimit());
		out.addProperty("hudBubbleHoldMs", config.hudBubbleHoldMsValue());
		out.addProperty("frameMaxBoxes", config.frameLimit());
		out.addProperty("frameLineWidth", config.frameWidth());
		out.addProperty("waitInSeconds", config.showWaitInSeconds());
		out.addProperty("showPath", config.showPath);
		out.addProperty("showPathHud", config.showPathHud);
		out.addProperty("showActionStats", config.showActionStats);
		out.addProperty("guiReflectLabels", config.guiReflectLabels);
		// AI 的 HUD 展示（接口参数在 ai 段单独一组）
		out.addProperty("aiHudHoldSeconds", config.aiHudHoldMs() / 1000);
		out.addProperty("aiHudMaxRows", config.aiHudMaxRows());
		out.addProperty("aiHudReplyChars", config.aiHudReplyChars());
		out.addProperty("unattendedEnabled", config.unattendedEnabled());
		// 下发「实际按哪个包跑」，不是配置里的字面值：无人值守关闭时 unattended.pack 不参与选择，
		// 直接下发它会让面板显示一个与运行无关的旧包名——「两处信息」从读的那一刻就不一致。
		out.addProperty("unattendedPack", effectivePackName());
		out.addProperty("unattendedOnHalt", config.unattendedRestartOnHalt() ? "restart" : "stop");
		out.addProperty("unattendedMaxRestarts", config.unattendedMaxRestarts());
		out.addProperty("unattendedBackoffMs", config.unattendedBackoffMs());
		// 实际是否在监听，而不是配置里「想不想监听」：无头自动开启不落盘，
		// 只看 dev.enabled 会与 HUD 长期矛盾（HUD 显示监听中，面板说没开）
		boolean bridgeRunning = RemoteBridge.get().running();
		out.addProperty("devEnabled", bridgeRunning);
		out.addProperty("devEnabledAuto", bridgeRunning && !config.remoteEnabled());
		out.addProperty("devPort", config.remotePort());
		out.addProperty("devBindAddress", config.remoteBindAddress());
		out.addProperty("devInstanceName", config.remoteInstanceName());
		out.addProperty("devHeadlessDetect", config.headlessDetectMode());
		out.addProperty("devAutoEnableOnHeadless", config.shouldAutoEnableOnHeadless());
		// 令牌只写不回显，与 aiApiKey 同口径；只给「有没有配过」
		out.addProperty("devTokenSet", !config.remoteToken().isEmpty());
		out.addProperty("devToken", "");
		out.addProperty("aiBaseUrl", config.ai == null ? "" : config.ai.baseUrl);
		out.addProperty("aiModel", config.ai == null ? "" : config.ai.model);
		out.addProperty("aiTemperature", config.ai == null || config.ai.temperature == null
				? 0.7 : config.ai.temperature);
		out.addProperty("aiMaxTokens", config.ai == null || config.ai.maxTokens == null
				? TurboMCConfig.DEFAULT_MAX_TOKENS : config.ai.maxTokens);
		out.addProperty("aiTimeoutMs", config.ai == null || config.ai.timeoutMs == null
				? 30000 : config.ai.timeoutMs);
		out.addProperty("aiHistoryTurns", config.ai == null || config.ai.historyTurns == null
				? 8 : config.ai.historyTurns);
		out.addProperty("aiMaxConcurrent", config.ai == null || config.ai.maxConcurrent == null
				? 2 : config.ai.maxConcurrent);
		out.addProperty("aiApiKeySet", config.ai != null && config.ai.apiKey != null
				&& !config.ai.apiKey.isBlank());
		// 密钥本体不出现：面板只需要知道有没有配过
		out.addProperty("aiApiKey", "");
		JsonArray packs = new JsonArray();
		for (ScriptPack pack : PackStore.get().packs()) {
			JsonObject item = new JsonObject();
			item.addProperty("name", pack.fileName);
			item.addProperty("enabled", pack.enabled);
			item.addProperty("display", pack.displayName());
			packs.add(item);
		}
		out.add("packs", packs);
		return out;
	}

	// ---- 工具 ----

	/**
	 * 当前真正参与选包的包名，供面板回显。
	 *
	 * <p>与 {@code ScriptEngine.pickPack()} 同一判据：只有无人值守开启时 {@code unattended.pack}
	 * 才算数，否则以 {@code index.json} 的 {@code active} 为准。</p>
	 */
	private static String effectivePackName() {
		TurboMCConfig config = TurboMCConfig.get();
		String wanted = config.unattendedPack();
		if (config.unattendedEnabled() && !wanted.isEmpty()) {
			for (ScriptPack pack : PackStore.get().packs()) {
				if (pack.fileName.equals(wanted) || pack.displayName().equals(wanted)) {
					return pack.fileName;
				}
			}
			// 指定的包不存在：pickPack 会回落，面板也该回显实际生效的那个，而不是一个空选项
		}
		ScriptPack active = PackStore.get().activePack();
		return active == null ? "" : active.fileName;
	}

	/**
	 * 按文件名或显示名找包。
	 *
	 * <p>找不到返回 {@code null} 而不是回落第一个包：调用方（换包）需要把它变成一条
	 * 明确的错误回执，否则面板会一直显示一个不存在的包。</p>
	 */
	private static ScriptPack findPack(String name) {
		for (ScriptPack pack : PackStore.get().packs()) {
			if (pack.fileName.equals(name) || pack.displayName().equals(name)) {
				return pack;
			}
		}
		return null;
	}

	private static JsonObject base(String type, String id) {
		JsonObject ret = new JsonObject();
		ret.addProperty("t", type);
		if (id != null && !id.isEmpty()) {
			ret.addProperty("id", id);
		}
		return ret;
	}

	private static void fail(String type, String id, String code, String error) {
		JsonObject ret = base(type, id);
		ret.addProperty("ok", false);
		ret.addProperty("code", code);
		ret.addProperty("error", error == null ? "" : error);
		send(ret);
	}

	private static void send(JsonObject message) {
		RemoteBridge.get().sendRaw(GSON.toJson(message));
	}

	private static String optString(JsonObject message, String key) {
		JsonElement element = message.get(key);
		if (element == null || element.isJsonNull()) {
			return "";
		}
		try {
			return element.getAsString();
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static boolean bool(String name, JsonElement value) {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) {
			throw new IllegalArgumentException(name + " 需要布尔值");
		}
		return value.getAsBoolean();
	}

	private static int clampInt(String name, JsonElement value, int min, int max) {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException(name + " 需要数字");
		}
		double raw = value.getAsDouble();
		if (Double.isNaN(raw) || Double.isInfinite(raw)) {
			throw new IllegalArgumentException(name + " 不是有效数字");
		}
		return (int) Math.max(min, Math.min(max, Math.round(raw)));
	}

	private static double clampDouble(String name, JsonElement value, double min, double max) {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException(name + " 需要数字");
		}
		double raw = value.getAsDouble();
		if (Double.isNaN(raw) || Double.isInfinite(raw)) {
			throw new IllegalArgumentException(name + " 不是有效数字");
		}
		return Math.max(min, Math.min(max, raw));
	}

	private static String string(String name, JsonElement value) {
		if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
			throw new IllegalArgumentException(name + " 需要字符串");
		}
		return value.getAsString();
	}
}
