package xyz.turbomc.client.script.ui;

/**
 * 时长显示：毫秒 → 一位小数的秒。
 *
 * <p>HUD 与运行面板各有一处同样的 {@code String.format("%.1f", millis / 1000.0)}，
 * 抽到这里是为了两边永远显示同一个精度——否则同一段等待在两个界面上可能一个是
 * {@code 1.2} 一个是 {@code 1.25}，排查时反而添乱。</p>
 *
 * <p>与 {@link WaitUnit} 分工：那个处理「tick ↔ 秒」且受配置开关控制（脚本写的等待时长），
 * 这里处理引擎侧的毫秒耗时，固定一位小数、不受配置影响。</p>
 */
public final class DurationText {
	private DurationText() {
	}

	/** 如 {@code 1234 → "1.2"}。 */
	public static String seconds(long millis) {
		return String.format("%.1f", millis / 1000.0);
	}
}
