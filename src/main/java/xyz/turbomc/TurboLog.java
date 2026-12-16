package xyz.turbomc;

/**
 * TurboMC 日志的统一标识。
 *
 * <p><b>为什么需要它</b>：Minecraft 的 log4j2 pattern 只输出 {@code [时间] [线程/级别]: 消息}，
 * <b>不含 logger 名</b>。也就是说 {@code LoggerFactory.getLogger("turbomc/script")} 这个归属信息
 * 永远不会出现在日志行上，玩家贴一份 {@code latest.log} 时无法区分哪些行来自本模组——
 * 而 {@code [script]}、{@code [chat]}、{@code [frame]} 这类分类前缀都是通用词，别的模组也在用。</p>
 *
 * <p><b>约定</b>：所有面向日志输出的消息都以 {@code TurboLog.TAG} 开头，形如
 * {@code LOG.warn(TurboLog.TAG + "[path] ...")}，最终日志行为
 * {@code [01:44:53] [main/INFO]: [TurboMC] [path] ...}。原有的分类前缀保留，
 * 因此 {@code grep "[TurboMC]"} 抓全部、{@code grep "[path]"} 仍能按子系统筛。</p>
 *
 * <p><b>为什么不封装 logger</b>：写一个 {@code TLog.info(...)} 包装层是社区公认的反模式
 * （SLF4J FAQ 有 "wrap the logger" 条目）——异常栈的行号会指向包装层、惰性求值
 * （{@code if (log.isDebugEnabled())}）容易被破坏、且无法覆盖第三方库的日志调用。
 * 这里只提供一个常量，调用点保持 SLF4J 原生形态。</p>
 */
public final class TurboLog {
	/** 每条日志消息的统一起始标识，末尾带一个空格，便于与后续分类前缀拼接。 */
	public static final String TAG = "[TurboMC] ";

	private TurboLog() {
	}
}
