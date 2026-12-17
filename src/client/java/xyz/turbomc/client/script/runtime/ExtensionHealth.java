package xyz.turbomc.client.script.runtime;

/** 启动期自检结果（扩展与宿主 opcode 对不上时的一句提示）：常驻 HUD，明细走日志。 */
public final class ExtensionHealth {
	private static volatile String warning = "";

	private ExtensionHealth() {
	}

	/** 记录自检结论；空串表示一致（正常状态）。 */
	public static void report(String message) {
		warning = message == null ? "" : message;
	}

	public static String warning() {
		return warning;
	}
}
