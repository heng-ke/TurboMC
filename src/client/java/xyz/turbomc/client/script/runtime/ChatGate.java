package xyz.turbomc.client.script.runtime;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** 同一条聊天只触发一次：有签名按签名去重，无签名退化为「正文 + 时间窗」；不按正文永久去重（否则重复暗号失效）。 */
public final class ChatGate {
	/** 无签名时的去重窗口。 */
	private static final long UNSIGNED_WINDOW_MS = 1000L;
	/** 记录上限，防止长时间挂机积累。 */
	private static final int MAX_ENTRIES = 128;

	/** 键 → 过期时间；有签名的记为永不过期。 */
	private static final Map<String, Long> SEEN = new LinkedHashMap<>();

	private ChatGate() {
	}

	/**
	 * 这条消息是否还没处理过。
	 *
	 * @param text      消息正文（含 {@code <玩家名>} 前缀，原样传入即可）
	 * @param signature 消息签名摘要；无签名传 {@code null}
	 * @return {@code true} 表示首次收到，应当触发
	 */
	public static synchronized boolean accept(String text, String signature) {
		long now = System.currentTimeMillis();
		prune(now);

		String key;
		long deadline;
		if (signature != null && !signature.isEmpty()) {
			key = "s:" + signature;
			deadline = Long.MAX_VALUE;
		} else {
			key = "t:" + (text == null ? "" : text);
			deadline = now + UNSIGNED_WINDOW_MS;
		}

		if (SEEN.containsKey(key)) {
			return false;
		}
		SEEN.put(key, deadline);
		if (SEEN.size() > MAX_ENTRIES) {
			Iterator<String> oldest = SEEN.keySet().iterator();
			if (oldest.hasNext()) {
				oldest.next();
				oldest.remove();
			}
		}
		return true;
	}

	/** 清空记录。切换工程或重开引擎时调用，避免旧消息挡住新工程。 */
	public static synchronized void reset() {
		SEEN.clear();
	}

	private static void prune(long now) {
		SEEN.entrySet().removeIf(entry -> entry.getValue() != Long.MAX_VALUE && entry.getValue() < now);
	}
}
