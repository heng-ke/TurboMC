package xyz.turbomc.client.script.action.path;

/** 「走向」纯算术（到达判定/会话超时/卡住窗口/氧气余量）：不引用任何 Minecraft 类型以便纯 JVM 单测；只判怎么做，不碰客户端状态。 */
public final class PathMath {
	private PathMath() {
	}

	// 会话超时

	/**
	 * 每格给多少 tick。128 格 × 0.216 格/tick ≈ 592 tick，绕路按 1.6 倍算 ≈ 950，
	 * 再加分段停顿的余量，由此定出下面的基数。
	 */
	public static final double TICKS_PER_BLOCK = 8.0;
	public static final int TICKS_BASE = 176;
	public static final int TICKS_MIN = 600;
	public static final int TICKS_MAX = 3600;
	/** 脚本侧等待上限比会话上限多留 40 tick，让 Java 侧的超时先发生。 */
	public static final int WAIT_SLACK = 40;

	/**
	 * 会话 tick 上限：{@code round(距离 × 8) + 176}，钳到 [600, 3600]。
	 *
	 * <p>128 格 → 1200；距离越远上限越高。按距离算是因为
	 * 「最远目标距离」已可配置，只放大距离而不动超时，远目标会在走完前被判超时。</p>
	 */
	public static int sessionTicks(double distance) {
		return clamp((int) Math.round(distance * TICKS_PER_BLOCK) + TICKS_BASE, TICKS_MIN, TICKS_MAX);
	}

	/** 脚本侧等待上限：会话上限 + 40。多出来的 40 是让 Java 侧的超时先结束。 */
	public static int waitTicks(double distance) {
		return sessionTicks(distance) + WAIT_SLACK;
	}

	// 到达判定

	/** 是否站在终点格：水平、垂直分开判（不能用 3D 距离）；判的是路径终点而非用户给的 target（A* 会把终点吸到相邻可站格）。 */
	public static boolean arrived(double x, double y, double z,
			int endX, int endY, int endZ,
			double toleranceHorizontal, double toleranceVertical) {
		double dx = endX + 0.5 - x;
		double dz = endZ + 0.5 - z;
		return dx * dx + dz * dz <= toleranceHorizontal * toleranceHorizontal
				&& Math.abs(y - endY) <= toleranceVertical;
	}

	// 卡住窗口

	/** 真卡住多少 tick 后重算。 */
	public static final int STUCK_TICKS = 10;
	/** 锚点位移超过半格即认为有进展。 */
	public static final double ANCHOR_PROGRESS = 0.5;
	/** 单 tick 位移低于它才算「这一 tick 没动」。 */
	public static final double STUCK_MIN_MOVE = 0.02;
	/** 卡住重算上限。与半截路的分段次数分开计：这是「原地打转」，那是「够不到目标」。 */
	public static final int MAX_REPLANS = 3;
	/** 两次重算之间的节流。 */
	public static final int REPLAN_INTERVAL = 20;

	/**
	 * 一 tick 的窗口判定结果。
	 *
	 * @param progressed 相对锚点已经走出半格，窗口重置
	 * @param stuckTicks 更新后的静止计数
	 */
	public record Window(boolean progressed, int stuckTicks) {
	}

	/** 卡住判定一步：STUCK_MIN_MOVE(0.02) 按三维位移判「动过」，ANCHOR_PROGRESS(0.5) 按水平位移判重置（避免垂直下坠被当成前进）。 */
	public static Window stuckWindow(double anchorX, double anchorZ,
			double lastX, double lastY, double lastZ,
			double nowX, double nowY, double nowZ, int stuckTicks) {
		if (horizontal(anchorX, anchorZ, nowX, nowZ) >= ANCHOR_PROGRESS) {
			return new Window(true, 0);
		}
		boolean moved = distance(lastX, lastY, lastZ, nowX, nowY, nowZ) >= STUCK_MIN_MOVE;
		return new Window(false, moved ? stuckTicks : stuckTicks + 1);
	}

	/** 卡住之后怎么处置。 */
	public enum Replan {
		/** 重算次数用尽，本次会话放弃。 */
		GIVE_UP,
		/** 距上次重算不足节流间隔，本次先跳过（计数已清零，下个窗口再试）。 */
		WAIT,
		/** 允许重算。 */
		REPLAN
	}

	/**
	 * 卡住后的重算决策。顺序是固定的：先看次数上限，再看节流——反过来的话，
	 * 第 4 次卡住会先被节流吞掉，一直不放弃。
	 */
	public static Replan replanStep(int replans, int ticksSinceLastReplan) {
		if (replans >= MAX_REPLANS) {
			return Replan.GIVE_UP;
		}
		if (ticksSinceLastReplan < REPLAN_INTERVAL) {
			return Replan.WAIT;
		}
		return Replan.REPLAN;
	}

	// 氧气余量

	/** 每格深度给多少 tick（水下上浮约 0.1 格/tick，保守取值）。 */
	public static final int AIR_PER_BLOCK = 10;
	/** 反应时间。 */
	public static final int AIR_BASE = 40;
	public static final int AIR_MIN = 80;
	/** 满氧 300 tick，上限压到 280：更深的水本来就浮不上来，早点中止比硬走好。 */
	public static final int AIR_MAX = 280;

	/**
	 * 按深度算需要的氧气余量：{@code 深度 × 10 + 40}，钳到 [80, 280]。
	 *
	 * @param depth 水面到所在方块层的格数；调用方已保证 ≥ 1，这里再兜一次
	 */
	public static int airReserveForDepth(int depth) {
		return clamp(Math.max(1, depth) * AIR_PER_BLOCK + AIR_BASE, AIR_MIN, AIR_MAX);
	}

	// 内部

	/** 语义与 {@code MathHelper.clamp(int,int,int)} 一致；自己写一份是为了不引 MC 类型。 */
	public static int clamp(int value, int min, int max) {
		return value < min ? min : Math.min(value, max);
	}

	/** 坐标/参数钳制：NaN（参数缺失或填了非数字）落到下限，其余夹在区间内。 */
	public static double clamp(double value, double min, double max) {
		if (Double.isNaN(value)) {
			return min;
		}
		return Math.max(min, Math.min(max, value));
	}

	/** 两点间的水平距离（忽略 y）。 */
	public static double horizontal(double ax, double az, double bx, double bz) {
		double dx = ax - bx;
		double dz = az - bz;
		return Math.sqrt(dx * dx + dz * dz);
	}

	/**
	 * 从 (ax, az) 看向 (bx, bz) 的 yaw（度）。
	 *
	 * <p>两点重合时返回 0；需要「保持当前朝向」的调用方自己先判距离
	 * （见 {@code TurnSession.yawTo} 的 {@code MIN_AIM_DISTANCE}）。</p>
	 */
	public static float yawTo(double ax, double az, double bx, double bz) {
		return (float) Math.toDegrees(Math.atan2(-(bx - ax), bz - az));
	}

	private static double distance(double ax, double ay, double az,
			double bx, double by, double bz) {
		double dx = ax - bx;
		double dy = ay - by;
		double dz = az - bz;
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
