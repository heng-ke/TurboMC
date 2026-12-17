package xyz.turbomc.client.script.ui;

/** 时长显示：毫秒 → 一位小数的秒，HUD 与运行面板共用同一精度；不同于受配置影响的 WaitUnit。 */
public final class DurationText {
	private DurationText() {
	}

	/** 如 {@code 1234 → "1.2"}。 */
	public static String seconds(long millis) {
		return String.format("%.1f", millis / 1000.0);
	}
}
