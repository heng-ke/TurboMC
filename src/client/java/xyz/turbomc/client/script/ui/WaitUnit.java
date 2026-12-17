package xyz.turbomc.client.script.ui;

import net.minecraft.client.resource.language.I18n;
import xyz.turbomc.client.config.TurboMCConfig;

import java.math.BigDecimal;

/** 等待时长显示换算：内部存 tick，按配置 waitInSeconds 决定显示秒或 tick（默认秒，热改立即生效）；用 BigDecimal 保证除以 20 无损。 */
public final class WaitUnit {
	/** 20 tick = 1 秒，Minecraft 的固定换算，不随服务器 TPS 变化。 */
	private static final BigDecimal TICKS_PER_SECOND = BigDecimal.valueOf(20);

	private WaitUnit() {
	}

	/**
	 * 展示文本，带单位，如 {@code 1 秒} 或 {@code 20 tick}。
	 */
	public static String format(String ticksLiteral) {
		BigDecimal ticks = parseDecimal(ticksLiteral);
		if (ticks == null) {
			return ticksLiteral == null ? "" : ticksLiteral;
		}
		BigDecimal shown = showInSeconds() ? ticks.divide(TICKS_PER_SECOND) : ticks;
		return plain(shown) + " " + unitLabel();
	}

	private static boolean showInSeconds() {
		return TurboMCConfig.get().showWaitInSeconds();
	}

	private static String unitLabel() {
		return I18n.translate(showInSeconds() ? "unit.turbomc.second" : "unit.turbomc.tick");
	}

	private static BigDecimal parseDecimal(String text) {
		if (text == null) {
			return null;
		}
		String trimmed = text.trim();
		if (trimmed.isEmpty()) {
			return null;
		}
		try {
			return new BigDecimal(trimmed);
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * 去掉多余的零：{@code 1.00} → {@code 1}、{@code 0.05} → {@code 0.05}。
	 *
	 * <p>用 {@code toPlainString} 而不是 {@code toString}，否则 100 会显示成 {@code 1E+2}。</p>
	 */
	private static String plain(BigDecimal value) {
		return value.stripTrailingZeros().toPlainString();
	}
}
