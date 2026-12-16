package xyz.turbomc.client.script.runtime;

import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import xyz.turbomc.TurboLog;

/**
 * 折叠聚合日志：同一个 key 在窗口内只出首条，其余计数，窗口到期补一条带计数的摘要。
 *
 * <p><b>为什么不能只做「每 N 秒一条」</b>：那样读者只知道「发生过一次」，无法区分
 * 「偶发 1 次」与「持续 480 次」，也无法知道最后一次发生在什么状态。这里在桶里同时保留
 * 首样本与末样本，摘要里把次数和最后一条一起给出——信息被压缩，但没有被丢弃。</p>
 *
 * <p><b>为什么不丢全量</b>：每次调用无论是否被折叠，都会先落一条 {@code debug}。默认级别下
 * 玩家看不到重复行，排查时把对应 logger 调到 debug 就能拿到逐条明细。</p>
 *
 * <p><b>key 的设计规则</b>：{@code 子系统.事件:有限维度指纹}。维度必须是有限枚举
 * （opcode、包名、按键名）或可量化值（坐标量化到区块），否则 key 空间会无限增长。
 * 只用「日志模板」当 key 是错的——不同参数的同类错误会被压成一条。</p>
 *
 * <p><b>线程</b>：{@code [remote]} 的日志来自 WebSocket 连接线程，{@code [vm]}/{@code [path]}
 * 来自主线程，因此用 {@link ConcurrentHashMap}，桶内用桶级锁而不是全局锁。</p>
 */
public final class FoldedLog {
	/** 桶表硬上限：超出后不再新建桶，统一计入溢出计数。 */
	private static final int MAX_KEYS = 512;
	/** 单条描述的长度上限，防止脚本可控内容把日志行撑爆。 */
	private static final int MAX_DETAIL = 256;

	private static final Map<String, Bucket> BUCKETS = new ConcurrentHashMap<>();
	private static int overflow;

	private FoldedLog() {
	}

	private static final class Bucket {
		final Logger log;
		String first;
		String last;
		int count;
		long windowStartNanos;
		boolean escalated;
		/**
		 * 永久桶：{@link #once} 与 {@link #escalate} 的语义覆盖整个 JVM 生命周期，
		 * 不能被 {@link #flushExpired()} 清掉——否则「只提示一次」会退化成「每个窗口一次」。
		 * 这类桶数量受 {@link #MAX_KEYS} 约束，常驻不会无限增长。
		 */
		boolean permanent;

		Bucket(Logger log) {
			this.log = log;
		}
	}

	/**
	 * 窗口节流：窗口内首条立即输出，其余只计数；窗口到期后先补摘要再开新窗口。
	 *
	 * @param log      调用方的 logger，保证摘要与明细落在同一条通道上
	 * @param key      折叠键，见类注释的 key 规则
	 * @param windowMs 窗口长度（毫秒）
	 * @param fmt      SLF4J 风格的 {@code {}} 占位模板
	 */
	public static void warn(Logger log, String key, long windowMs, String fmt, Object... args) {
		String detail = sanitize(format(fmt, args));
		log.debug("{}（折叠键 {}）", detail, key);
		long now = System.nanoTime();
		Bucket b = bucket(log, key);
		if (b == null) {
			return;
		}
		synchronized (b) {
			boolean expired = now - b.windowStartNanos > windowMs * 1_000_000L;
			if (b.count == 0 || expired) {
				if (b.count > 0) {
					summary(b);
				}
				b.first = detail;
				b.last = detail;
				b.count = 1;
				b.windowStartNanos = now;
				log.warn(detail);
			} else {
				b.count++;
				b.last = detail;
			}
		}
	}

	/** 永久只打一次：适合「同一错误重复无意义」的配置类提示。 */
	public static void once(Logger log, String key, String fmt, Object... args) {
		String detail = sanitize(format(fmt, args));
		log.debug("{}（折叠键 {}）", detail, key);
		Bucket b = bucket(log, key);
		if (b == null) {
			return;
		}
		synchronized (b) {
			b.permanent = true;
			if (b.count == 0) {
				b.count = 1;
				b.first = detail;
				b.last = detail;
				b.windowStartNanos = System.nanoTime();
				log.warn(detail);
			} else {
				b.count++;
				b.last = detail;
			}
		}
	}

	/**
	 * 首次 {@code warn}，之后同类降为 {@code debug} 全量。
	 *
	 * <p>与 {@link #warn} 的区别：这里不做窗口重置，一个 key 在整个 JVM 生命周期内
	 * 只升级一次，适合「允许失败但不该完全静默」的内部调用。</p>
	 */
	public static void escalate(Logger log, String key, String fmt, Object... args) {
		String detail = sanitize(format(fmt, args));
		Bucket b = bucket(log, key);
		if (b == null) {
			return;
		}
		boolean first;
		synchronized (b) {
			first = !b.escalated;
			b.escalated = true;
			b.permanent = true;
			if (first) {
				b.count++;
				b.first = detail;
				b.last = detail;
				b.windowStartNanos = System.nanoTime();
			} else {
				b.count++;
				b.last = detail;
			}
		}
		if (first) {
			log.warn("{}（后续同类降为 debug）", detail);
		} else {
			log.debug(detail);
		}
	}

	/**
	 * 输出并移除所有窗口已过期的桶，给「错误停下来之后」收尾。
	 *
	 * <p>不调用也不会丢首条，只是最后一批的计数与末样本会缺失。挂到已有的周期点
	 * （{@code PerfProbe.flush()}）即可，无需额外线程。</p>
	 */
	public static void flushExpired() {
		long now = System.nanoTime();
		List<String> stale = null;
		for (Map.Entry<String, Bucket> entry : BUCKETS.entrySet()) {
			Bucket b = entry.getValue();
			// 永久桶（once / escalate）必须留在表里，否则「只提示一次」会被这次清理破坏
			if (b.permanent || now - b.windowStartNanos < 1_000_000_000L) {
				continue;
			}
			if (stale == null) {
				stale = new ArrayList<>();
			}
			stale.add(entry.getKey());
		}
		if (stale == null) {
			return;
		}
		for (String key : stale) {
			Bucket b = BUCKETS.remove(key);
			if (b == null) {
				continue;
			}
			synchronized (b) {
				if (b.count > 1) {
					summary(b);
				}
				b.count = 0;
			}
		}
	}

	/** 清空全部桶（退出世界、停止引擎时调用，避免跨会话残留计数）。 */
	public static void reset() {
		BUCKETS.clear();
		synchronized (FoldedLog.class) {
			overflow = 0;
		}
	}

	/** 当前桶数量，仅用于自检与冒烟测试。 */
	public static int size() {
		return BUCKETS.size();
	}

	private static Bucket bucket(Logger log, String key) {
		Bucket existing = BUCKETS.get(key);
		if (existing != null) {
			return existing;
		}
		if (BUCKETS.size() >= MAX_KEYS) {
			// 溢出时不能回退成「每次都直打」——那等于丢掉折叠本身。这里只说明一次，
			// 之后静默：512 个不同的错误维度已经足够说明问题了。
			boolean first;
			synchronized (FoldedLog.class) {
				first = overflow++ == 0;
			}
			if (first) {
				log.warn(TurboLog.TAG + "[log] 折叠表已满（上限 {} 键），后续重复提示已抑制；已发生的不同问题共 {} 种以上",
						MAX_KEYS, MAX_KEYS);
			}
			return null;
		}
		return BUCKETS.computeIfAbsent(key, k -> new Bucket(log));
	}

	private static void summary(Bucket b) {
		if (b.count <= 1) {
			return;
		}
		b.log.warn("{}（窗口内另有 {} 次同类，最后一次：{}）", b.first, b.count - 1, b.last);
	}

	/** SLF4J 风格的 {@code {}} 替换；不依赖 slf4j 的格式化器，便于在测试里直接调用。 */
	private static String format(String fmt, Object... args) {
		if (args == null || args.length == 0 || fmt == null) {
			return fmt == null ? "" : fmt;
		}
		StringBuilder out = new StringBuilder(fmt.length() + 24 * args.length);
		int argIndex = 0;
		int cursor = 0;
		while (cursor < fmt.length()) {
			int placeholder = fmt.indexOf("{}", cursor);
			if (placeholder < 0 || argIndex >= args.length) {
				out.append(fmt, cursor, fmt.length());
				break;
			}
			out.append(fmt, cursor, placeholder).append(stringOf(args[argIndex++]));
			cursor = placeholder + 2;
		}
		return out.toString();
	}

	private static String stringOf(Object value) {
		return value == null ? "null" : String.valueOf(value);
	}

	/**
	 * 折叠了换行与控制字符。
	 *
	 * <p>脚本可以往日志里写任意文本；不处理的话一行 {@code \n} 就能伪造成两条记录
	 * （包括伪造的 ERROR 行），排障与用户取证都会被污染。</p>
	 */
	private static String sanitize(String text) {
		int length = Math.min(text.length(), MAX_DETAIL);
		StringBuilder out = new StringBuilder(length + 8);
		for (int i = 0; i < length; i++) {
			char c = text.charAt(i);
			switch (c) {
				case '\r' -> out.append("\\r");
				case '\n' -> out.append("\\n");
				case '\t' -> out.append("\\t");
				default -> {
					if (c < 0x20 || c == 0x7F) {
						out.append("\\x").append(String.format("%02x", (int) c));
					} else {
						out.append(c);
					}
				}
			}
		}
		if (text.length() > length) {
			out.append("…（已截断）");
		}
		return out.toString();
	}
}
