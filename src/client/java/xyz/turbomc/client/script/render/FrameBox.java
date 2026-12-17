package xyz.turbomc.client.script.render;

/** 待绘制方块范围（世界坐标，min/max 均含端点，渲染时 max 侧 +1）；纯数据不依赖 Minecraft，便于单测颜色/坐标归一化。 */
public record FrameBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, int color,
		float lineWidth) {

	/** 颜色解析失败时的回退色：亮绿，在线框层里对比度最好。 */
	public static final int DEFAULT_COLOR = 0xFF33FF66;

	/**
	 * 线宽默认值（屏幕像素），与积木参数、配置项的默认值保持一致。
	 *
	 * <p>2 像素是原版准星线框的观感量级：比 1 像素在深色地形前更清楚，
	 * 又不会在几十格的框上糊掉棱角。</p>
	 */
	public static final float DEFAULT_LINE_WIDTH = 2.0f;

	/** 线宽下限：0 像素等于不画，脚本填 0 会让人以为积木坏了。 */
	public static final float MIN_LINE_WIDTH = 1.0f;

	/** 线宽上限：再粗相邻棱就会互相压盖，框看起来像一团色块。 */
	public static final float MAX_LINE_WIDTH = 10.0f;

	/**
	 * 世界坐标绝对上限，与 {@code GameActions#clampCoord} 保持一致。
	 *
	 * <p>脚本传入 {@code 1e20} 这类值时，直接取整会饱和到 {@code Integer.MAX_VALUE}，
	 * 之后 {@code max + 1} 还会溢出成负数，画出来的框会翻到世界另一头。</p>
	 */
	private static final double LIMIT = 30_000_000d;

	/** 由两角构造：向下取整、夹世界边界、摆正大小；非法颜色回退默认色，非正/NaN 线宽回落 fallbackWidth。 */
	public static FrameBox of(double x1, double y1, double z1, double x2, double y2, double z2,
			String rawColor, double rawWidth, float fallbackWidth) {
		int ax = clamp(x1);
		int ay = clamp(y1);
		int az = clamp(z1);
		int bx = clamp(x2);
		int by = clamp(y2);
		int bz = clamp(z2);
		return new FrameBox(
				Math.min(ax, bx), Math.min(ay, by), Math.min(az, bz),
				Math.max(ax, bx), Math.max(ay, by), Math.max(az, bz),
				parseColor(rawColor), parseLineWidth(rawWidth, fallbackWidth));
	}

	/** 不指定线宽时的构造：用于单测与内部默认路径。 */
	public static FrameBox of(double x1, double y1, double z1, double x2, double y2, double z2,
			String rawColor) {
		return of(x1, y1, z1, x2, y2, z2, rawColor, 0, DEFAULT_LINE_WIDTH);
	}

	/**
	 * 坐标 → 方块坐标：NaN 归零，越界夹紧，其余向下取整。
	 *
	 * <p>用 floor 而不是截断：{@code -0.5} 截断成 0 会跑到格子另一边，
	 * 而玩家/脚本算出来的坐标是连续值，向下取整才对应"所在方块"。</p>
	 */
	static int clamp(double value) {
		if (Double.isNaN(value)) {
			return 0;
		}
		double clamped = Math.max(-LIMIT, Math.min(LIMIT, value));
		return (int) Math.floor(clamped);
	}

	/**
	 * 解析 {@code #rrggbb} / {@code #rgb}（也接受不带 {@code #}、带 {@code 0x} 前缀、
	 * 大小写混写）。
	 *
	 * <p>alpha 固定为 {@code 0xFF}：线框层不做混合，半透明线段在深度测试下会时隐时现，
	 * 看起来像渲染故障。需要"淡一点"请换更暗的 RGB。</p>
	 */
	public static int parseColor(String raw) {
		if (raw == null) {
			return DEFAULT_COLOR;
		}
		String text = raw.trim();
		if (text.startsWith("#")) {
			text = text.substring(1);
		} else if (text.regionMatches(true, 0, "0x", 0, 2)) {
			text = text.substring(2);
		}
		if (text.length() == 3) {
			// #abc → #aabbcc：逐位展开，免得用户写了简写就静默回退成默认色
			StringBuilder expanded = new StringBuilder(6);
			for (int i = 0; i < 3; i++) {
				char c = text.charAt(i);
				expanded.append(c).append(c);
			}
			text = expanded.toString();
		}
		if (text.length() != 6) {
			return DEFAULT_COLOR;
		}
		try {
			return 0xFF000000 | Integer.parseInt(text, 16);
		} catch (NumberFormatException e) {
			return DEFAULT_COLOR;
		}
	}

	/** 解析线宽：非正数与 NaN 按「没填」回落默认值（Scratch 数字输入留空为 0，0 像素框会消失）。 */
	public static float parseLineWidth(double raw, float fallbackWidth) {
		float width = (Double.isNaN(raw) || raw <= 0.0) ? fallbackWidth : (float) raw;
		return clampLineWidth(width);
	}

	/**
	 * 线宽钳到 1～10 像素。
	 *
	 * <p>非法值（NaN、非正数，含非法默认值）一律回退 {@link #DEFAULT_LINE_WIDTH}：
	 * 与其画一条看不见的线，不如退回可用的默认值。</p>
	 */
	static float clampLineWidth(float width) {
		if (!(width > 0.0f)) {
			return DEFAULT_LINE_WIDTH;
		}
		return Math.max(MIN_LINE_WIDTH, Math.min(MAX_LINE_WIDTH, width));
	}

	public int sizeX() {
		return maxX - minX + 1;
	}

	public int sizeY() {
		return maxY - minY + 1;
	}

	public int sizeZ() {
		return maxZ - minZ + 1;
	}

	/** 含端点计算的方块数；超大范围可能溢出，仅作日志/诊断用途。 */
	public long volume() {
		return (long) sizeX() * sizeY() * sizeZ();
	}
}
