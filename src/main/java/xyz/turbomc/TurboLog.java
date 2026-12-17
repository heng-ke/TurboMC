package xyz.turbomc;

/** 日志统一标识：Minecraft 的 log4j2 pattern 不输出 logger 名，所有本模组日志消息以 TurboLog.TAG 开头以便筛选；不封装 logger 以免破坏异常栈行号与惰性求值。 */
public final class TurboLog {
	/** 每条日志消息的统一起始标识，末尾带一个空格，便于与后续分类前缀拼接。 */
	public static final String TAG = "[TurboMC] ";

	private TurboLog() {
	}
}
