package xyz.turbomc.client.script.action;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** 聊天文本清洗：换行→空格、删 §/控制字符/孤立代理项、折叠空格；只做「不这么做就被踢」的调整，并支持按上限切段。 */
public final class ChatText {
	/**
	 * 单条聊天上限（字符数）。
	 *
	 * <p>原版客户端输入框同样是 256（{@code ChatScreen.MAX_CHAT_LENGTH}）。</p>
	 */
	public static final int MAX_LENGTH = 256;

	/** 单条 UTF-8 字节上限：服务端 ByteBuf.readUtf(256) 按 256×3=768 字节校验，emoji 等多字节字符会超限，因此字符与字节两个上限都要满足。 */
	public static final int MAX_BYTES = MAX_LENGTH * 3;

	/**
	 * 连续空格的折叠规则。
	 *
	 * <p>预编译而不是内联 {@code replaceAll}：聊天是高频路径（服务端广播 + 脚本主动发送），
	 * 内联写法每次调用都会重新 {@code Pattern.compile} 一次，纯属白付的编译开销。</p>
	 */
	private static final Pattern MULTI_SPACE = Pattern.compile(" {2,}");

	/** 截断标记：让玩家知道后半段没了，而不是以为模型只回了这么多。 */
	private static final String ELLIPSIS = "…";

	private ChatText() {
	}

	/**
	 * 只做清洗，<b>不截断</b>：先完整清洗、再交给 {@link #split} 分段。在分段前砍到 256 字
	 * 会让它永远只有一段（1000 字只发出 256 字，日志里也没有「已分成 N 段」）。
	 */
	public static String clean(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder(raw.length());
		for (int i = 0; i < raw.length(); ) {
			int codePoint = raw.codePointAt(i);
			int width = Character.charCount(codePoint);
			i += width;
			if (codePoint == '\u00A7') {
				// § 后面的一位是格式码（0-9 a-f 颜色、k-o/r 样式），一并丢弃，
				// 否则会留下一串孤立的字母：§c红色 → "c红色"
				if (i < raw.length() && isFormatCode(raw.charAt(i))) {
					i++;
				}
				continue;
			}
			if (codePoint == '\n' || codePoint == '\r' || codePoint == '\t') {
				out.append(' ');
				continue;
			}
			if (Character.isISOControl(codePoint)) {
				continue;
			}
			// 孤立代理项：UTF-16 里半截 emoji，发出去服务端会判非法
			if (width == 1 && Character.isSurrogate((char) codePoint)) {
				continue;
			}
			out.appendCodePoint(codePoint);
		}
		String text = out.toString().trim();
		// 换行折成空格后常留下「话  。」这种双空格
		return MULTI_SPACE.matcher(text).replaceAll(" ");
	}

	/** 一个码点按 UTF-8 编码后的字节数。 */
	private static int utf8Bytes(int codePoint) {
		if (codePoint < 0x80) {
			return 1;
		}
		if (codePoint < 0x800) {
			return 2;
		}
		return codePoint < 0x10000 ? 3 : 4;
	}

	private static int utf8Bytes(String text) {
		int total = 0;
		for (int i = 0; i < text.length(); ) {
			int codePoint = text.codePointAt(i);
			total += utf8Bytes(codePoint);
			i += Character.charCount(codePoint);
		}
		return total;
	}

	/** 按单条上限切段（输入为未截断的 clean 结果）：优先在标点后切，超段数时末段以省略号收尾。 */
	public static List<String> split(String text, int maxSegments) {
		List<String> segments = new ArrayList<>();
		if (text == null || text.isBlank()) {
			return segments;
		}
		int limit = Math.max(1, maxSegments);
		String rest = text;
		while (!rest.isEmpty()) {
			if (segments.size() >= limit) {
				int last = segments.size() - 1;
				segments.set(last, withEllipsis(segments.get(last)));
				break;
			}
			int end = boundary(rest);
			if (end >= rest.length()) {
				segments.add(rest);
				break;
			}
			int cut = lastBreak(rest, end);
			if (cut <= 0) {
				// 理论上到不了这里（boundary 至少能放进一个码点）。但若 cut 为 0，
				// 下面的 substring(0) 会让 rest 原样不变 —— while 永不退出，主线程卡死。
				cut = Math.max(1, end);
			}
			String head = rest.substring(0, cut).trim();
			if (!head.isEmpty()) {
				segments.add(head);
			}
			rest = rest.substring(cut).trim();
		}
		return segments;
	}

	/** 在当前预算内能容纳的最大结束位置（码点边界，不会切开代理对）。 */
	private static int boundary(String text) {
		int chars = 0;
		int bytes = 0;
		int i = 0;
		while (i < text.length()) {
			int codePoint = text.codePointAt(i);
			int width = Character.charCount(codePoint);
			int size = utf8Bytes(codePoint);
			if (chars + width > MAX_LENGTH || bytes + size > MAX_BYTES) {
				break;
			}
			chars += width;
			bytes += size;
			i += width;
		}
		return i;
	}

	/** 优先切在标点之后；只在后半段找，避免切出「你好。」这种过短的段。 */
	private static int lastBreak(String text, int end) {
		for (int i = end - 1; i > end / 2; i--) {
			if (BREAKS.indexOf(text.charAt(i)) >= 0) {
				return i + 1;
			}
		}
		return end;
	}

	/** 末尾补省略号；放不下就先削掉末尾一个码点。 */
	private static String withEllipsis(String text) {
		if (text.endsWith(ELLIPSIS)) {
			return text;
		}
		String body = text;
		while (!body.isEmpty()) {
			String candidate = body + ELLIPSIS;
			if (candidate.length() <= MAX_LENGTH && utf8Bytes(candidate) <= MAX_BYTES) {
				return candidate;
			}
			int codePoint = body.codePointBefore(body.length());
			body = body.substring(0, body.length() - Character.charCount(codePoint));
		}
		return ELLIPSIS;
	}

	/** 切点候选：中英文标点与空格。 */
	private static final String BREAKS = "。！？；，、.!?;, ";

	/** 原版的聊天格式码：0-9 与 a-f 是颜色，k-o 与 r 是样式。 */
	private static boolean isFormatCode(char c) {
		char lower = Character.toLowerCase(c);
		return (lower >= '0' && lower <= '9')
				|| (lower >= 'a' && lower <= 'f')
				|| (lower >= 'k' && lower <= 'o')
				|| lower == 'r';
	}
}
