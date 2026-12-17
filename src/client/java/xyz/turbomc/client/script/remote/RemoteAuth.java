package xyz.turbomc.client.script.remote;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 令牌算法与绑定地址校验（纯函数/无状态，可在纯 JVM 单测）；Origin 可伪造，非回环绑定时令牌是唯一准入控制；令牌用 Crockford Base32 便于 F7 手抄。 */
public final class RemoteAuth {
	/**
	 * 令牌字符表（Crockford Base32，去 I/L/O/U）。
	 *
	 * <p>顺序必须保持字典序：{@link #normalize} 依赖「输入只含表内字符」这一前提，
	 * 换表就等于换掉所有历史令牌的语义。</p>
	 */
	private static final char[] ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

	/** 令牌长度：12 位 × 5 bit = 60 bit。 */
	public static final int TOKEN_LENGTH = 12;

	/** 展示时分几字符一组，便于手抄核对：{@code A7K2-9XMD-3QRF}。 */
	private static final int GROUP_SIZE = 4;

	/** 手动设置令牌的下限：低于这个长度等于让用户把边界关掉。 */
	public static final int MIN_MANUAL_LENGTH = 8;

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final Pattern IPV4 =
			Pattern.compile("^(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})$");

	private RemoteAuth() {
	}

	/**
	 * 生成一个新令牌（大写、无分隔符）。
	 *
	 * <p>用 {@link SecureRandom} 而不是 {@code Random}：后者的种子可从时序推断，
	 * 60 bit 的空间一旦能被预测就退化成 0 bit。</p>
	 */
	public static String newToken() {
		char[] chars = new char[TOKEN_LENGTH];
		for (int i = 0; i < TOKEN_LENGTH; i++) {
			chars[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
		}
		return new String(chars);
	}

	/**
	 * 归一化用户输入：去掉分隔符与空白，转大写。
	 *
	 * <p>只做这一步、<b>不做</b> {@code I→1} / {@code O→0} 的宽容映射：我们的生成器
	 * 从不产出这些字符，宽容映射只会让「抄错了一笔」也通过，反而掩盖真实的输入错误。</p>
	 */
	public static String normalize(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder(raw.length());
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c == '-' || c == ' ' || c == '\t') {
				continue;
			}
			out.append(Character.toUpperCase(c));
		}
		return out.toString();
	}

	/** 常量时间比较令牌；期望值为空一律拒绝，避免配置写入失败时静默变成无认证。 */
	public static boolean matches(String input, String expected) {
		String want = normalize(expected);
		if (want.isEmpty()) {
			return false;
		}
		String got = normalize(input);
		return MessageDigest.isEqual(
				got.getBytes(StandardCharsets.UTF_8),
				want.getBytes(StandardCharsets.UTF_8));
	}

	/** 加分隔符用于展示：{@code A7K2-9XMD-3QRF}。归一化后的输入同样适用。 */
	public static String format(String token) {
		String value = normalize(token);
		if (value.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder(value.length() + value.length() / GROUP_SIZE);
		for (int i = 0; i < value.length(); i++) {
			if (i > 0 && i % GROUP_SIZE == 0) {
				out.append('-');
			}
			out.append(value.charAt(i));
		}
		return out.toString();
	}

	/**
	 * 手动设置的令牌是否可用。
	 *
	 * <p>只允许<b>字母与数字</b>（长度 ≥ {@value #MIN_MANUAL_LENGTH}）：{@link #normalize}
	 * 会去掉分隔符并转大写，若允许符号类口令，归一化就会改变它的实际值——用户填进去一个、
	 * 浏览器发另一个，症状是「看着一样却认证失败」。收窄字符集让归一化成为幂等操作。</p>
	 */
	public static boolean isAcceptableManual(String raw) {
		String value = normalize(raw);
		if (value.length() < MIN_MANUAL_LENGTH) {
			return false;
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			boolean digit = c >= '0' && c <= '9';
			boolean letter = c >= 'A' && c <= 'Z';
			if (!digit && !letter) {
				return false;
			}
		}
		return true;
	}

	/**
	 * 绑定地址是否回环。
	 *
	 * <p>回环以外的绑定会让同网段任何设备可达，因此这条判断决定「是否必须携带令牌」
	 * 与「HUD/F7 是否显示内网地址」。{@code 0.0.0.0} 与 {@code ::} 都不是回环。</p>
	 */
	public static boolean isLoopback(String host) {
		String value = host == null ? "" : host.trim();
		if (value.isEmpty() || value.equalsIgnoreCase("localhost")) {
			return true;
		}
		if (value.equals("::1")) {
			return true;
		}
		Matcher matcher = IPV4.matcher(value);
		return matcher.matches() && matcher.group(1).equals("127");
	}

	/**
	 * 绑定地址是否可解析为「本地可监听的字面量」。
	 *
	 * <p><b>只接受 IP 字面量与 {@code localhost}，不接受域名</b>：解析域名要发 DNS 查询，
	 * 而 {@code bind()} 跑在主线程上（每 tick 的变化检测也会走到），一次 DNS 超时就
	 * 卡住整个游戏。{@code 0.0.0.0} 与 {@code ::} 允许，因为它们是通配监听的标准写法。</p>
	 */
	public static boolean isValidBindAddress(String host) {
		String value = host == null ? "" : host.trim();
		if (value.isEmpty()) {
			return false;
		}
		if (value.equalsIgnoreCase("localhost") || value.equals("::") || value.equals("::1")) {
			return true;
		}
		Matcher matcher = IPV4.matcher(value);
		if (!matcher.matches()) {
			return false;
		}
		for (int group = 1; group <= 4; group++) {
			if (Integer.parseInt(matcher.group(group)) > 255) {
				return false;
			}
		}
		return true;
	}
}
