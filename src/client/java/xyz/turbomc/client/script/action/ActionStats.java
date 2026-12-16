package xyz.turbomc.client.script.action;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;
import xyz.turbomc.TurboLog;

/**
 * 动作调用的只读统计。
 *
 * <p>只观察、不干预：不改变任何动作的执行顺序、结果或频率，也不参与限速决策。目的只有一个——
 * 把「本地模式与远程模式的发包密度差异」从推断变成数据。两条动作入口
 * （{@code ScriptBridge.call} 与 {@code RemoteExecutor.execute}）各记一次来源，
 * tick 边界由 {@code ScriptEngine.tick} 每帧开头推进。</p>
 *
 * <p>结算放在「下一 tick 的开头」而不是每个 return 之前：{@code ScriptEngine.tick} 有七八个
 * 提前返回分支，逐个补 flush 迟早会漏一个；而下一 tick 一定会来，汇总自然完整。代价是最后
 * 一个 tick 的数据要等下一帧才结算，对统计结论没有影响。</p>
 */
public final class ActionStats {
	/** 动作来自哪条入口。两条路径最终都进 {@link NativeRegistry}，这是分辨它们的最小信息。 */
	public enum Source {
		LOCAL, REMOTE
	}

	private static final Logger LOG = LoggerFactory.getLogger("turbomc/stats");
	/** 汇总日志间隔：600 tick ≈ 30 秒。 */
	private static final int REPORT_TICKS = 600;
	/** 峰值明细里最多列几种积木。 */
	private static final int TOP_TYPES = 3;

	/** 已开始的 tick 数；只用于算间隔与「最近是否活跃」。 */
	private static long tick;
	/** 当前 tick（尚未结算）的计数。 */
	private static int localCalls;
	private static int remoteCalls;
	private static int rejected;
	private static final Map<String, Integer> types = new HashMap<>();

	/** 历史累计。 */
	private static long totalLocal;
	private static long totalRemote;
	private static long totalRejected;

	/** 单 tick 动作总数峰值，以及当时的分来源计数与类型明细。 */
	private static int peakTotal;
	private static int peakLocal;
	private static int peakRemote;
	private static long peakTick = -1L;
	private static Source peakSource = Source.LOCAL;
	private static String peakDetail = "";

	/** 汇总窗口（每 {@link #REPORT_TICKS} tick 归零）。 */
	private static int windowLocal;
	private static int windowRemote;
	private static int windowRejected;
	private static int windowPeak;
	private static long lastReportTick;

	/** 最近一次结算出的总数与所在 tick；HUD 只读这两个。 */
	private static int settledTotal;
	private static long lastActiveTick = -1L;

	private ActionStats() {
	}

	/** 每个游戏 tick 开头调用一次，由 {@code ScriptEngine.tick} 驱动。 */
	public static void beginTick() {
		settle();
		tick++;
		localCalls = 0;
		remoteCalls = 0;
		rejected = 0;
		types.clear();
	}

	/** 动作即将执行时调用。{@code type} 为空表示未映射，仍计入来源总数。 */
	public static void record(Source source, String type) {
		if (source == Source.REMOTE) {
			remoteCalls++;
		} else {
			localCalls++;
		}
		if (type != null && !type.isEmpty()) {
			types.merge(type, 1, Integer::sum);
		}
	}

	/** 动作因限速被拒时调用；当前只有远程桥的每 tick 上限会拒绝。 */
	public static void reject(Source source) {
		rejected++;
	}

	/** 结算上一 tick。没有动作也没有被拒时直接返回，空闲 tick 不产生任何开销。 */
	private static void settle() {
		int total = localCalls + remoteCalls;
		if (total == 0 && rejected == 0) {
			// 窗口计时必须照常推进：挂在「有动作」分支里会让长空闲后的第一次汇总
			// 立刻触发，报出的是 1 个 tick 的样本却标着 600 tick 的窗口
			reportWindow();
			return;
		}
		totalLocal += localCalls;
		totalRemote += remoteCalls;
		totalRejected += rejected;
		windowLocal += localCalls;
		windowRemote += remoteCalls;
		windowRejected += rejected;
		windowPeak = Math.max(windowPeak, total);
		settledTotal = total;
		lastActiveTick = tick;

		if (total > peakTotal) {
			peakTotal = total;
			peakLocal = localCalls;
			peakRemote = remoteCalls;
			peakTick = tick;
			peakSource = remoteCalls > localCalls ? Source.REMOTE : Source.LOCAL;
			peakDetail = topTypes();
			LOG.info(TurboLog.TAG + "[stats] 单 tick 峰值 {}（本地 {} / 远程 {}）tick={}{}",
					total, localCalls, remoteCalls, tick, peakDetail);
		}

		reportWindow();
	}

	private static void reportWindow() {
		if (tick - lastReportTick < REPORT_TICKS) {
			return;
		}
		lastReportTick = tick;
		if (windowLocal + windowRemote > 0) {
			LOG.debug(TurboLog.TAG + "[stats] 近 {} tick：动作 {}（本地 {} / 远程 {}），被拒 {}，窗口峰值 {}/tick",
					REPORT_TICKS, windowLocal + windowRemote, windowLocal, windowRemote,
					windowRejected, windowPeak);
		}
		windowLocal = 0;
		windowRemote = 0;
		windowRejected = 0;
		windowPeak = 0;
	}

	private static String topTypes() {
		if (types.isEmpty()) {
			return "";
		}
		return types.entrySet().stream()
				.sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
				.limit(TOP_TYPES)
				.map(e -> e.getKey() + "×" + e.getValue())
				.collect(Collectors.joining(", ", " 明细[", "]"));
	}

	/** 最近一次结算的 tick 动作总数；HUD 用来显示「上一 tick」的真实密度。 */
	public static int settledTotal() {
		return settledTotal;
	}

	public static int peakTotal() {
		return peakTotal;
	}

	/** 峰值来自哪条入口：本地突发还是远程批量。 */
	public static Source peakSource() {
		return peakSource;
	}

	public static long peakTick() {
		return peakTick;
	}

	/** 最近 {@code ticks} 个 tick 内是否有动作；HUD 据此决定要不要占一行。 */
	public static boolean activeWithin(long ticks) {
		return lastActiveTick >= 0 && tick - lastActiveTick <= ticks;
	}

	public static long totalLocal() {
		return totalLocal;
	}

	public static long totalRemote() {
		return totalRemote;
	}

	public static long totalRejected() {
		return totalRejected;
	}
}
