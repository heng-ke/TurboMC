package xyz.turbomc.client.script.runtime;

import java.util.ArrayDeque;
import java.util.Deque;

/** 自身聊天回声抑制：发送时登记、收到包含该文本的消息时抵消；登记有 WINDOW_MS 寿命，避免吞掉玩家手打的相同内容。 */
public final class SelfChatEcho {
	/** 超过这个时长还没被回收就丢弃。 */
	private static final long WINDOW_MS = 3000L;
	/** 未回收登记的上限，防止脚本高频刷屏时无限堆积。 */
	private static final int MAX_PENDING = 16;
	/**
	 * 允许「子串命中」的最短文本长度。
	 *
	 * <p>短文本一律只认整串相等：脚本发一句 {@code hi}，3 秒窗口内任何含 {@code hi}
	 * 的消息（{@code this}、{@code hint}）都会被当成回声吞掉。长文本仍保留子串匹配，
	 * 因为服务端可能给消息加前后缀。</p>
	 */
	private static final int MIN_SUBSTRING_LENGTH = 8;

	private record Sent(String text, long at) {
	}

	private static final Deque<Sent> PENDING = new ArrayDeque<>();

	private SelfChatEcho() {
	}

	/** 脚本发出了一条聊天。 */
	public static synchronized void sentByScript(String text) {
		if (text == null || text.isBlank()) {
			return;
		}
		prune();
		if (PENDING.size() >= MAX_PENDING) {
			PENDING.removeFirst();
		}
		PENDING.addLast(new Sent(text.trim(), System.currentTimeMillis()));
	}

	/**
	 * 这条收到的消息是不是脚本自己刚发的。
	 *
	 * <p>是则抵消一条登记并返回 {@code true}——同一条消息只会被吞一次，
	 * 玩家随后手打相同内容仍然会正常触发。</p>
	 */
	public static synchronized boolean isEcho(String incoming) {
		if (incoming == null || incoming.isEmpty() || PENDING.isEmpty()) {
			return false;
		}
		prune();
		for (var iterator = PENDING.iterator(); iterator.hasNext(); ) {
			Sent sent = iterator.next();
			String text = sent.text();
			// 先整串比（去掉服务端加的「<玩家名> 」前缀后），不中再退回子串。
			// 子串只对长文本开放：见 MIN_SUBSTRING_LENGTH 的理由。
			if (stripSender(incoming).equals(text)
					|| (text.length() >= MIN_SUBSTRING_LENGTH && incoming.contains(text))) {
				iterator.remove();
				return true;
			}
		}
		return false;
	}

	/** 去掉「{@code <玩家名> }」前缀；没有则原样返回。 */
	private static String stripSender(String incoming) {
		if (incoming.startsWith("<")) {
			int close = incoming.indexOf("> ");
			if (close > 0) {
				return incoming.substring(close + 2);
			}
		}
		return incoming;
	}

	private static void prune() {
		long now = System.currentTimeMillis();
		while (!PENDING.isEmpty() && now - PENDING.peekFirst().at() > WINDOW_MS) {
			PENDING.removeFirst();
		}
	}
}
