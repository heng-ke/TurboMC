package xyz.turbomc.client.script.ui;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElement;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.text.Text;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.script.ScriptEngine;
import xyz.turbomc.client.script.action.ActionStats;
import xyz.turbomc.client.script.action.path.PathFollower;
import xyz.turbomc.client.script.ai.AiService;
import xyz.turbomc.client.script.runtime.ExtensionHealth;
import xyz.turbomc.client.script.runtime.MonitorStore;
import xyz.turbomc.client.script.runtime.PerfProbe;
import xyz.turbomc.client.script.remote.RemoteBridge;
import xyz.turbomc.client.script.vm.RhinoVm;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 脚本 HUD：引擎状态行 + 脚本「说 / 思考」的气泡。
 *
 * <p>之所以要显示气泡，是因为 {@code looks_say} / {@code looks_think} 是 scratch-vm 的原生积木，
 * 游戏内没有任何渲染出口——不在这里补，脚本就没法对外说话。</p>
 *
 * <p>气泡状态从 VM 的每个 target 上读取，用 {@code usageId} 判定是否是新的一句；
 * 每句停留 {@value #HOLD_MS} 毫秒后自动消失，避免一句「你好」永久挡住画面。</p>
 *
 * <p>同时显示几条由配置 {@code hudMaxBubbles} 决定（默认 3，范围 1～6）：气泡是叠在
 * 画面上的，条数必须封顶。被挤掉的不静默丢弃——末尾补一行「…还有 N 条」，
 * 否则四五个角色同时说话时，玩家会以为某个角色根本没开口。</p>
 */
public final class ScriptHudElement implements HudElement {
	/** 一句气泡停留时长。 */
	private static final long HOLD_MS = 5000L;
	/** 单行最大像素宽度，超出按宽度截断。 */
	private static final int MAX_WIDTH = 200;
	private static final int LINE_HEIGHT = 10;
	private static final int PADDING = 3;
	private static final int MARGIN = 4;

	/** 气泡簿记：到期删除并记住 usageId，避免「删掉即复活」（DEF-06）。 */
	private final SpeechBubbleBook bubbles = new SpeechBubbleBook(HOLD_MS);

	/**
	 * 气泡轮询间隔。
	 *
	 * <p>VM 侧 `__tmcSpeech` 每次调用都要遍历全部 target、构建对象数组并 {@code JSON.stringify}，
	 * 即使没有人说话也要跑一遍。气泡停留 5 秒，66 ms（15 Hz）的抽样延迟不可感知，
	 * 但把这份固定开销降到原来的四分之一。过期判定仍每帧跑，依赖 {@code now} 推进。</p>
	 */
	private static final long SPEECH_POLL_INTERVAL_MS = 66L;
	private long lastSpeechPollAtMs;

	/** 寻路两行的缓存：内容没变就不重建 Row（含宽度），避免每帧重测。 */
	private String pathCacheKey;
	private Row pathRow1;
	private Row pathRow2;

	/** 气泡 JSON 的解析缓存：字符串没变就不重复解析（每帧都要取一次）。 */
	private String cachedSpeechJson;
	private JsonArray cachedSpeech;

	/**
	 * 状态行（含故障原因行）的缓存：内容没变就不重建 Text、不重做 trimToWidth。
	 *
	 * <p>与 {@link #pathCacheKey} 同构。key 由「参与这两行渲染的全部值」拼成，
	 * 状态与原因都不变时命中率接近 100%。</p>
	 */
	private String cachedHeaderKey;
	private List<Row> cachedHeaderRows = List.of();

	/** 列表监视器的解析缓存：名字 → 上一次的原始 JSON 与解析结果。 */
	private final Map<String, ListCache> listCache = new java.util.HashMap<>();

	/**
	 * 行缓存：内容 key → 已经裁剪好、量好宽度的 {@link Row}。
	 *
	 * <p><b>只覆盖两类</b>：监视器行（变量/列表）与气泡行。它们的文本来自 VM（纯字面量），
	 * 不经 {@code Text.translatable}，所以**不存在语言切换后缓存不更新**的问题；
	 * 状态行/寻路行已有各自的 key 缓存，AI 行的秒数每 100 ms 变、命中率低且涉及翻译，暂不纳入。</p>
	 *
	 * <p><b>为什么值得</b>：这些行每帧都要「拼字符串 → {@code trimToWidth} → {@code Text.literal}
	 * → 量宽度」，而值 100 ms 才变一次（气泡 5 秒）。缓存命中时整条 Row 直接复用。</p>
	 *
	 * <p>{@code accessOrder=true} + 手动逐出：命中会刷新顺序，逐出的是最久未访问的那条。
	 * 容量按「20 个监视器 + 20 个列表 + 6 个气泡 + 值变化的残留」留了余量。</p>
	 */
	private static final int ROW_CACHE_MAX = 128;
	private final Map<String, Row> rowCache = new java.util.LinkedHashMap<>(64, 0.75f, true);

	/** 列表缓存项；{@code limit} 也纳入比较，因为 HUD 的显示条数可热改。 */
	private record ListCache(String json, int limit, ListSnapshot snapshot) {
	}

	/**
	 * 监视器 VM 读数缓存（PERF-03）：每 {@link #MONITOR_READ_INTERVAL_NANOS} 才进一次 Rhino。
	 * 变量显示延迟最多 100 ms——监视器是「看趋势」用的，不是逐帧同步；气泡轮询不在这里，
	 * 仍保持每帧（它有 usageId 去重，延迟会漏掉短暂发言）。
	 */
	private static final long MONITOR_READ_INTERVAL_NANOS = 100_000_000L;
	private final Map<String, String> cachedMonitorVars = new java.util.HashMap<>();
	private final Map<String, ListSnapshot> cachedMonitorLists = new java.util.HashMap<>();
	private long monitorReadAtNanos;

	/** AI 快照的采样缓存：HUD 状态行不需要每帧新建一份（含每会话加锁与排序）。 */
	private AiService.Snapshot cachedAi;
	private long cachedAiAtNanos;
	private static final long AI_SNAPSHOT_INTERVAL_NANOS = 250_000_000L;

	@Override
	public void render(DrawContext context, RenderTickCounter tickCounter) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.player == null || client.world == null) {
			bubbles.clear();
			return;
		}
		// F1 隐藏 HUD 时跟随隐藏，不去抢玩家的画面
		if (client.options.hudHidden) {
			return;
		}
		// 打开任何界面（背包、F7、聊天）时不再绘制，避免压在 GUI 上
		if (client.currentScreen != null) {
			return;
		}
		TurboMCConfig config = TurboMCConfig.get();
		if (!config.masterEnabled) {
			bubbles.clear();
			return;
		}

		long now = System.currentTimeMillis();
		// 这一段每帧都进 Rhino 读气泡与监视器，是 HUD 侧唯一的可变开销；绘制本身不算在内
		long perf = PerfProbe.begin();
		// 轮询按 15 Hz 抽样：VM 侧每次都要遍历全部 target + JSON.stringify，
		// 而气泡停留 5 秒，66 ms 的延迟看不出来。过期判定仍每帧跑。
		if (now - lastSpeechPollAtMs >= SPEECH_POLL_INTERVAL_MS) {
			lastSpeechPollAtMs = now;
			pollSpeech(now);
		}
		expire(now);

		TextRenderer textRenderer = client.textRenderer;
		List<Row> rows = buildRows(textRenderer);
		PerfProbe.end("hud.read", perf);
		if (rows.isEmpty()) {
			return;
		}
		draw(context, textRenderer, config, rows);
	}

	/**
	 * 渲染单位：一行文字 + 颜色 + 预先量好的宽度。
	 *
	 * <p>宽度在构造时算一次：{@link TextRenderer#getWidth(Text)} 要逐字符查字形宽度，而
	 * {@link #draw} 每帧都要求「最宽的一行」。缓存行（状态行、寻路行）因此可以跨帧复用宽度，
	 * 不再每帧重测。字体单位宽度不受 GUI 缩放影响，缓存是安全的。</p>
	 */
	private record Row(Text text, int color, int width) {
	}

	/** 构造带宽度的一行；所有 Row 都走这里，避免 draw 里再逐行测量。 */
	private static Row row(TextRenderer textRenderer, Text text, int color) {
		return new Row(text, color, textRenderer.getWidth(text));
	}

	/** 记住一条已渲染的行，超出容量时逐出最久未访问的一条。 */
	private void rememberRow(String key, Row row) {
		rowCache.put(key, row);
		while (rowCache.size() > ROW_CACHE_MAX) {
			java.util.Iterator<String> eldest = rowCache.keySet().iterator();
			eldest.next();
			eldest.remove();
		}
	}

	/**
	 * 动作密度一行：上一 tick 的动作数与历史峰值（含峰值来自哪条入口）。
	 *
	 * <p>受配置 {@code showActionStats} 控制，默认关闭——诊断信息不该无条件占屏。
	 * 打开后仍只在最近 10 秒内有动作时出现，空闲不占位，与 AI 状态行同一原则。
	 * 数值来自 {@link ActionStats}，纯只读，不参与任何限速或调度决策。</p>
	 */
	private void addStatsRow(List<Row> rows, TextRenderer textRenderer) {
		if (!TurboMCConfig.get().showActionStats || !ActionStats.activeWithin(200)) {
			return;
		}
		String source = Text.translatable("hud.turbomc.action_stats."
				+ (ActionStats.peakSource() == ActionStats.Source.REMOTE ? "remote" : "local")).getString();
		Text line = Text.translatable("hud.turbomc.action_stats",
				ActionStats.settledTotal(), ActionStats.peakTotal(), source);
		rows.add(row(textRenderer,
				Text.literal(textRenderer.trimToWidth(line.getString(), MAX_WIDTH)), 0xFF8FD3FF));
	}

	private List<Row> buildRows(TextRenderer textRenderer) {
		List<Row> rows = new ArrayList<>();

		// 状态行：不再只有「运行中 / 已停用」两态。载入失败、跑崩、停止全部各有各的说法，
		// 而且原因直接跟在后面——HUD 是玩家在游戏内唯一的自查出口。
		ScriptEngine engine = ScriptEngine.get();
		String prefix = switch (engine.status()) {
			case RUNNING -> "\u25CF ";
			case LOAD_FAILED, RUNTIME_ERROR -> "\u2715 ";
			default -> "\u25CB ";
		};
		// 故障原因单独一行：挤在状态行里会被宽度裁掉，等于没显示。
		// 远程会话的 detail 只有「实例 · 端口」，hudLine() 已经把它拼在状态行里了，
		// 再单列一行就是同一句话打两遍。
		String detail = engine.statusDetail().getString();
		// 这两行每帧都要 trimToWidth（量宽），而它们绝大多数帧不变。
		// key 由「参与渲染的全部值」拼成，key 不变就复用上一帧的 Row——与 pathCacheKey 同构。
		String headerKey = engine.status() + "\u0000" + engine.hudLine() + "\u0000" + detail;
		if (!headerKey.equals(cachedHeaderKey)) {
			List<Row> header = new ArrayList<>(2);
			header.add(row(textRenderer,
					Text.literal(textRenderer.trimToWidth(prefix + engine.hudLine(), MAX_WIDTH)),
					engine.statusColor()));
			if (!detail.isEmpty() && engine.status() != ScriptEngine.Status.REMOTE) {
				header.add(row(textRenderer,
						Text.literal(textRenderer.trimToWidth(detail, MAX_WIDTH)),
						engine.statusColor()));
			}
			cachedHeaderKey = headerKey;
			cachedHeaderRows = header;
		}
		rows.addAll(cachedHeaderRows);
		addStatsRow(rows, textRenderer);

		// 远程调试：端口是扩展面板唯一要手填的参数，只能在 HUD 拿到。
		// 会话中（REMOTE）状态行本身已经带了端口，这里不再重复。
		RemoteBridge bridge = RemoteBridge.get();
		if (bridge.running() && engine.status() != ScriptEngine.Status.REMOTE) {
			boolean connected = bridge.hasController();
			// 显示「地址:端口」而不是裸端口：绑定非回环时用户要填的是两段
			Text line = Text.translatable(
					connected ? "hud.turbomc.remote_connected" : "hud.turbomc.remote_listening",
					bridge.endpoint());
			rows.add(row(textRenderer,
					Text.literal(textRenderer.trimToWidth(
							(connected ? "\u25CF " : "\u25CB ") + line.getString(), MAX_WIDTH)),
					connected ? 0xFF55DDFF : 0xFF9A9A9A));
		} else if (!bridge.running() && TurboMCConfig.get().remoteEnabled()) {
			// 开了开关却没在监听，通常是端口被占。不说的话玩家只会看到「没有那一行」，
			// 以为是模组没生效
			String why = bridge.lastError();
			Text line = Text.translatable("hud.turbomc.remote_failed");
			String text = why.isEmpty() ? line.getString() : line.getString() + "：" + why;
			rows.add(row(textRenderer,
					Text.literal(textRenderer.trimToWidth("\u2715 " + text, MAX_WIDTH)),
					0xFFFF6B6B));
		}

		// 扩展与模组对不上时，症状是「积木拖不出来」或「点了没反应」——都像模组坏了。
		// 常驻一行，玩家才知道该重载扩展还是换 jar（明细在日志里）
		String extensionWarning = ExtensionHealth.warning();
		if (!extensionWarning.isEmpty()) {
			rows.add(row(textRenderer, Text.literal(textRenderer.trimToWidth(
					"\u26A0 " + extensionWarning, MAX_WIDTH)), 0xFFFF6B6B));
		}

		TurboMCConfig config = TurboMCConfig.get();
		// 停留时长可热改：每次渲染同步一次，设置界面改完不必重启
		bubbles.setHoldMs(config.hudBubbleHoldMsValue());
		if (config.showPathHud) {
			addPathRows(rows, textRenderer);
		}
		addMonitorRows(rows, textRenderer);
		addAiRows(rows, textRenderer);

		// 按时间正序：旧消息在上，新消息贴着状态行往下排。
		// 条数上限走配置（默认 3）：气泡是叠在画面上的，必须封顶；
		// 被挤掉的不静默丢弃，补一行「…还有 N 条」，否则会以为某个角色没说话。
		SpeechBubbleBook.View bubbleView = bubbles.view(config.hudBubbleLimit());
		for (SpeechBubbleBook.Bubble bubble : bubbleView.shown()) {
			// 气泡文本 5 秒内不变，按「名字 + 文本 + 是否思考」缓存整行
			String key = "b\u0000" + bubble.name() + '\u0000' + bubble.text() + '\u0000' + bubble.think();
			Row cached = rowCache.get(key);
			if (cached == null) {
				String line = bubble.name() + "：" + bubble.text();
				cached = row(textRenderer, Text.literal(textRenderer.trimToWidth(line, MAX_WIDTH)),
						bubble.think() ? 0xFFB0B0B0 : 0xFFFFFFFF);
				rememberRow(key, cached);
			}
			rows.add(cached);
		}
		if (bubbleView.hidden() > 0) {
			rows.add(row(textRenderer,
					Text.translatable("hud.turbomc.bubbles_more", bubbleView.hidden()), 0xFF9E9E9E));
		}
		return rows;
	}

	/**
	 * 变量 / 列表监视器。
	 *
	 * <p>scratch-vm 的监视器本来由舞台 GUI 绘制，游戏内没有那一层，改由 HUD 承担：
	 * 脚本「显示变量」只是登记名字，值在这里现读 VM。Minecraft 的 tick 与渲染同在
	 * 主线程，和 {@link #pollSpeech} 取气泡是同一条路，不存在并发读写。</p>
	 */
	private void addMonitorRows(List<Row> rows, TextRenderer textRenderer) {
		List<MonitorStore.Entry> monitors = MonitorStore.snapshot();
		if (monitors.isEmpty()) {
			return;
		}
		RhinoVm vm = RhinoVm.get();
		int limit = TurboMCConfig.get().monitorListItems();
		// PERF-03：VM 往返（getVariable / getList）节流到 100ms 一次。
		// 渲染仍每帧跑，只是从缓存读文本；气泡不在本方法里，保持每帧。
		long now = System.nanoTime();
		if (cachedMonitorVars.isEmpty() && cachedMonitorLists.isEmpty()
				|| now - monitorReadAtNanos > MONITOR_READ_INTERVAL_NANOS) {
			cachedMonitorVars.clear();
			cachedMonitorLists.clear();
			for (MonitorStore.Entry entry : monitors) {
				String name = entry.name();
				if (entry.kind() == MonitorStore.Kind.LIST) {
					cachedMonitorLists.put(name, snapshotList(vm, name, limit));
				} else {
					cachedMonitorVars.put(name, stringify(vm.getVariable(name)));
				}
			}
			monitorReadAtNanos = now;
		}
		for (MonitorStore.Entry entry : monitors) {
			String name = entry.name();
			if (entry.kind() == MonitorStore.Kind.LIST) {
				ListSnapshot snapshot = cachedMonitorLists.get(name);
				if (snapshot != null) {
					// 列表行要拼头/尾/项目三段并两次量宽，按快照内容缓存最划算
					String key = "l\u0000" + name + '\u0000' + snapshot.items() + '\u0000'
							+ snapshot.total() + '\u0000' + snapshot.truncated();
					Row cached = rowCache.get(key);
					if (cached == null) {
						cached = row(textRenderer, listRow(textRenderer, name, snapshot), 0xFFFFD54F);
						rememberRow(key, cached);
					}
					rows.add(cached);
				}
				continue;
			}
			// 变量值 100 ms 才刷一次，同一值的多帧直接复用整行
			String value = cachedMonitorVars.getOrDefault(name, "");
			String key = "v\u0000" + name + '\u0000' + value;
			Row cached = rowCache.get(key);
			if (cached == null) {
				String text = name + " = " + value;
				cached = row(textRenderer,
						Text.literal(textRenderer.trimToWidth(text, MAX_WIDTH)), 0xFFFFD54F);
				rememberRow(key, cached);
			}
			rows.add(cached);
		}
	}

	/**
	 * AI 会话状态。
	 *
	 * <p>三条原则：<b>有活动才出现</b>（空闲时不留一行「AI 空闲」占位）、
	 * <b>回复只给开头若干字</b>（可配，聊天原文可能很长，也可能涉及别人的话，完整内容留给面板）、
	 * <b>失败必须给原因</b>——这是「为什么没回话」在游戏内唯一能自查的出口。</p>
	 *
	 * <p>未配置时只在「用过」之后提示一次，避免从没用过 AI 的人被一行红字长期打扰。</p>
	 */
	private void addAiRows(List<Row> rows, TextRenderer textRenderer) {
		AiService.Snapshot snapshot = aiSnapshot();
		if (!snapshot.configured()) {
			if (snapshot.attempted()) {
				addAiRow(rows, textRenderer,
						Text.translatable("hud.turbomc.ai.unconfigured"), 0xFFFF7F7F);
			}
			return;
		}
		TurboMCConfig config = TurboMCConfig.get();
		int maxRows = config.aiHudMaxRows();
		int replyChars = config.aiHudReplyChars();
		long holdMs = config.aiHudHoldMs();
		long now = System.currentTimeMillis();
		int shown = 0;
		for (AiService.SessionStatus status : snapshot.sessions()) {
			if (shown >= maxRows) {
				break;
			}
			String name = status.name();
			switch (status.phase()) {
				case WAITING -> {
					addAiRow(rows, textRenderer, Text.translatable("hud.turbomc.ai.waiting", name,
							DurationText.seconds(status.pendingMs())), 0xFFFFD54F);
					shown++;
				}
				case OK -> {
					// 结论只停留几秒：常驻会把屏幕变成日志
					if (now - status.updatedAt() > holdMs) {
						continue;
					}
					// 头部走翻译键，尾巴直接拼字面量：回复内容不该经过格式串，
					// 少一个 %s 就整段消失，这种坑排查成本远大于省下来的几行代码
					String head = Text.translatable("hud.turbomc.ai.ok", name,
							DurationText.seconds(status.costMs())).getString();
					String tail = status.reply().isEmpty()
							? Text.translatable("hud.turbomc.ai.empty_reply").getString()
							: preview(status.reply(), replyChars);
					addAiRow(rows, textRenderer, Text.literal(head + "  " + tail), 0xFF55FF55);
					shown++;
				}
				case FAILED -> {
					if (now - status.updatedAt() > holdMs) {
						continue;
					}
					addAiRow(rows, textRenderer, Text.translatable("hud.turbomc.ai.failed", name,
							preview(status.error(), 20)), 0xFFFF5555);
					shown++;
				}
				default -> {
					// IDLE：还没发过请求，不占位
				}
			}
		}
	}

	/**
	 * AI 快照每 250 ms 采一次。
	 *
	 * <p>每次调用都要遍历全部会话、各加一次锁、为每个会话生成三个截断字符串再排序；
	 * HUD 上只是两行状态，用不着每帧新建。250 ms 与界面显示「等待 0.1 秒」的精度同量级，
	 * 再快也看不出差别。</p>
	 */
	private AiService.Snapshot aiSnapshot() {
		long now = System.nanoTime();
		if (cachedAi == null || now - cachedAiAtNanos > AI_SNAPSHOT_INTERVAL_NANOS) {
			cachedAi = AiService.get().snapshot();
			cachedAiAtNanos = now;
		}
		return cachedAi;
	}

	/** 统一按 {@link #MAX_WIDTH} 裁剪：行太宽会把整个 HUD 底板撑出屏幕。 */
	private void addAiRow(List<Row> rows, TextRenderer textRenderer, Text text, int color) {
		rows.add(row(textRenderer,
				Text.literal(textRenderer.trimToWidth(text.getString(), MAX_WIDTH)), color));
	}

	/** 按码点截断，避免把 emoji 的代理对切成半个。 */
	private static String preview(String text, int limit) {
		if (text == null || text.isEmpty()) {
			return "";
		}
		if (text.codePointCount(0, text.length()) <= limit) {
			return text;
		}
		return text.substring(0, text.offsetByCodePoints(0, limit)) + "…";
	}

	/**
	 * 列表监视器一行：总数必须留在屏上。
	 *
	 * <p>先前把「…(共 N 项)」接在项目后面，再由 {@code trimToWidth} 整体裁剪——被裁掉的
	 * 永远是结尾，也就是总数那一截，玩家只看得到前几项、不知道列表到底多长（DEF-07）。
	 * 这里反过来：先给头（名字）与尾（总数）留出宽度，中间的项目用剩余宽度截断。</p>
	 */
	private Text listRow(TextRenderer textRenderer, String name, ListSnapshot snapshot) {
		String head = name + " = [";
		String suffix = snapshot.truncated() ? " …(共 " + snapshot.total() + " 项)]" : "]";
		int room = MAX_WIDTH - textRenderer.getWidth(head) - textRenderer.getWidth(suffix);
		String items = room > 0 ? textRenderer.trimToWidth(snapshot.items(), room) : "";
		// 兜底：名字本身超长时（head + suffix 已经放不下），仍以不越界为先
		return Text.literal(textRenderer.trimToWidth(head + items + suffix, MAX_WIDTH));
	}

	/** 列表快照：前 N 项的文本、总项数、是否被截断。 */
	private record ListSnapshot(String items, int total, boolean truncated) {
	}

	/** 列表前 N 项，整表刷在 HUD 上会挡住半个屏幕。 */
	private ListSnapshot snapshotList(RhinoVm vm, String name, int limit) {
		String json;
		try {
			json = vm.getList(name);
		} catch (RuntimeException e) {
			return new ListSnapshot("", 0, false);
		}
		// 列表内容大多时候不变，缓存解析结果：getList 是字符串快照，比较比解析便宜得多
		ListCache cached = listCache.get(name);
		if (cached != null && cached.limit() == limit && cached.json().equals(json)) {
			return cached.snapshot();
		}
		ListSnapshot snapshot = parseList(json, limit);
		listCache.put(name, new ListCache(json, limit, snapshot));
		return snapshot;
	}

	private static ListSnapshot parseList(String json, int limit) {
		try {
			JsonElement parsed = JsonParser.parseString(json);
			if (!parsed.isJsonArray()) {
				return new ListSnapshot("", 0, false);
			}
			JsonArray array = parsed.getAsJsonArray();
			int shown = Math.min(limit, array.size());
			StringBuilder builder = new StringBuilder();
			for (int i = 0; i < shown; i++) {
				if (i > 0) {
					builder.append(", ");
				}
				JsonElement item = array.get(i);
				builder.append(item.isJsonNull() ? "" : item.getAsString());
			}
			return new ListSnapshot(builder.toString(), array.size(), array.size() > shown);
		} catch (RuntimeException e) {
			return new ListSnapshot("", 0, false);
		}
	}

	/** 值转文本：VM 未就绪时可能拿到 null，别让 HUD 上出现 "null"。 */
	private static String stringify(Object value) {
		if (value == null) {
			return "";
		}
		String text = String.valueOf(value);
		return "null".equals(text) ? "" : text;
	}

	/**
	 * 寻路状态两行。没有会话时什么都不加——终端 HUD 不该常年挂一个「空闲」。
	 *
	 * <p>内容变化才重建 {@link Text}：距离每 tick 都在变，但取到 0.1 格后大约每 5 tick 才变一次，
	 * 中间这些帧直接复用同一对对象。</p>
	 */
	private void addPathRows(List<Row> rows, TextRenderer textRenderer) {
		PathFollower.Status status = PathFollower.status();
		if (status == null) {
			pathCacheKey = null;
			return;
		}
		// key 里用 asLong 而不是目标坐标的 toString：每帧都在拼这个 key，
		// toString 会新建一个 "(x, y, z)" 字符串，纯属白白分配
		String key = status.phase() + '|' + status.fail().id() + '|' + status.target().asLong() + '|'
				+ status.nodeIndex() + '/' + status.nodeCount() + '|'
				+ status.replans() + '|' + status.partialReplans() + '|' + status.planMs() + '|'
				+ Math.round(status.distance() * 10.0);
		if (!key.equals(pathCacheKey)) {
			pathCacheKey = key;
			int color = switch (status.phase()) {
				case "follow", "turning", "planning" -> 0xFF55FFFF;
				case "arrived" -> 0xFF55FF55;
				default -> 0xFFFFAA55;
			};
			Text line1 = Text.translatable("hud.turbomc.path.distance",
					String.format("%.1f", status.distance()),
					status.target().getX(), status.target().getY(), status.target().getZ());
			Text phase = Text.translatable("hud.turbomc.path.phase." + status.phase());
			// 失败态第二行换成原因：日志已降为 debug，「为什么没走成」只能靠这里交代
			boolean failed = "gave_up".equals(status.phase()) || "timeout".equals(status.phase());
			Text line2 = failed
					? Text.translatable("hud.turbomc.path.fail",
							Text.translatable("hud.turbomc.path.fail." + status.fail().id()), phase)
					: status.nodeCount() == 0
							? Text.translatable("hud.turbomc.path.planning")
							: status.partialReplans() > 0
									// 分段过：多显示「分段 N」，否则看不出「重算 0」其实已经走了好几段
									? Text.translatable("hud.turbomc.path.progress.partial",
											status.nodeIndex(), status.nodeCount(), status.replans(),
											status.partialReplans(), status.planMs(), phase)
									: Text.translatable("hud.turbomc.path.progress",
											status.nodeIndex(), status.nodeCount(), status.replans(),
											status.planMs(), phase);
			pathRow1 = row(textRenderer, line1, color);
			pathRow2 = row(textRenderer, line2, color);
		}
		rows.add(pathRow1);
		rows.add(pathRow2);
	}

	private void draw(DrawContext context, TextRenderer textRenderer, TurboMCConfig config, List<Row> rows) {
		int widest = 0;
		for (Row row : rows) {
			widest = Math.max(widest, row.width());
		}
		int boxWidth = widest + PADDING * 2;
		int boxHeight = rows.size() * LINE_HEIGHT + PADDING * 2;

		// 位置由百分比决定，与旧的四角枚举解耦：角落只是「0 / 100」的特例
		int x = axisOffset(context.getScaledWindowWidth(), boxWidth, config.hudPercentX());
		int y = axisOffset(context.getScaledWindowHeight(), boxHeight, config.hudPercentY());

		// 半透明底衬：白字直接压在高对比度场景上会看不清
		context.fill(x, y, x + boxWidth, y + boxHeight, 0x90000000);

		int textY = y + PADDING;
		for (Row row : rows) {
			context.drawTextWithShadow(textRenderer, row.text(), x + PADDING, textY, row.color());
			textY += LINE_HEIGHT;
		}
	}

	/**
	 * 百分比 → 该轴上的像素坐标。
	 *
	 * <p>映射的是「可放置区间」而不是裸屏幕坐标：0% 贴住边距，100% 贴住另一侧边距，
	 * 50% 居中。这样任意百分比都天然落在屏幕内，不需要事后裁剪；代价是面板越宽，
	 * 同一个百分比对应的左边界越靠左——刻意取舍，换来的是「永远不会有一半跑出屏幕」。</p>
	 *
	 * <p>面板比可用区域还宽时（小窗口 + 长监视器名），区间取 0 并贴住起始边距：
	 * 右侧溢出至少保证开头可读，居中会让两侧都被裁掉。</p>
	 */
	private static int axisOffset(int screenSize, int boxSize, double percent) {
		int range = screenSize - boxSize - MARGIN * 2;
		if (range <= 0) {
			return MARGIN;
		}
		return MARGIN + (int) Math.round(range * (percent / 100.0));
	}

	/**
	 * 读取 VM 当前的说话状态，把新出现的句子记下来。
	 *
	 * <p>VM 未就绪或没有工程时直接跳过，不清空已有气泡——重载工程的瞬间不该把话抹掉。</p>
	 */
	private void pollSpeech(long now) {
		RhinoVm vm = RhinoVm.get();
		if (!vm.isReady()) {
			return;
		}
		String json = vm.speechJson();
		if (json == null || json.isEmpty()) {
			return;
		}
		// 解析结果按原始字符串缓存：VM 每帧都返回同一份 JSON，重复解析纯属浪费。
		// 循环本身仍每帧跑——气泡过期依赖 now 推进，不能跟着一起缓存
		if (!json.equals(cachedSpeechJson) || cachedSpeech == null) {
			try {
				cachedSpeech = JsonParser.parseString(json).getAsJsonArray();
				cachedSpeechJson = json;
			} catch (RuntimeException e) {
				// 解析失败不该影响渲染，最坏情况只是这一帧没有新气泡
				return;
			}
		}
		for (JsonElement element : cachedSpeech) {
			if (!element.isJsonObject()) {
				continue;
			}
			JsonObject item = element.getAsJsonObject();
			boolean think = item.has("think") && item.get("think").getAsBoolean();
			// usageId 每次说话都会变，比比对文本可靠：同一句话连说两次也能识别。
			// 是否该显示、是否已经播完，交给簿记判断（DEF-06 的复活就在那里拦住）
			bubbles.poll(string(item, "name"), string(item, "text"), think, string(item, "id"), now);
		}
	}

	private void expire(long now) {
		bubbles.expire(now);
	}

	private static String string(JsonObject object, String key) {
		return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : "";
	}
}
