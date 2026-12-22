package xyz.turbomc.client.proxy;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;

/**
 * 一条解析后的出口规则：直连，或者一条带可选 RFC 1929 凭据的 SOCKS5 链路。
 *
 * <p>凭据只保存在对象内部；{@link #display()} 与 {@link #toString()} 都不含用户名和密码，
 * 日志一律用它们，禁止把 {@link #password()} 打进日志。</p>
 */
public final class ProxyRule {
	public static final String SCHEME = "socks5";
	private static final ProxyRule DIRECT = new ProxyRule(true, "", 0, null, null);

	private final boolean direct;
	private final String host;
	private final int port;
	private final String username;
	private final String password;

	private ProxyRule(boolean direct, String host, int port, String username, String password) {
		this.direct = direct;
		this.host = host;
		this.port = port;
		this.username = username;
		this.password = password;
	}

	public static ProxyRule direct() {
		return DIRECT;
	}

	public static ProxyRule socks5(String host, int port, String username, String password) {
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("代理主机不能为空");
		}
		if (port <= 0 || port > 65535) {
			throw new IllegalArgumentException("代理端口必须在 1–65535 之间: " + port);
		}
		if (username == null) {
			if (password != null) {
				throw new IllegalArgumentException("提供了密码却没有用户名");
			}
		} else {
			if (username.isEmpty()) {
				throw new IllegalArgumentException("代理用户名不能为空字符串");
			}
			// RFC 1929 的 ULEN/PLEN 都是单字节长度
			if (username.getBytes(StandardCharsets.UTF_8).length > 255) {
				throw new IllegalArgumentException("代理用户名超过 255 字节（RFC 1929 长度字段上限）");
			}
			if (password != null && password.getBytes(StandardCharsets.UTF_8).length > 255) {
				throw new IllegalArgumentException("代理密码超过 255 字节（RFC 1929 长度字段上限）");
			}
		}
		return new ProxyRule(false, host, port, username, password);
	}

	/**
	 * 解析配置里的规则值：{@code direct}（或空串）或 {@code socks5://[user[:pass]@]host:port}。
	 *
	 * <p>用户名/密码里的特殊字符必须做百分号编码（如 {@code @} 写成 {@code %40}、{@code :} 写成 {@code %3A}），
	 * 否则 {@link URI} 会把它们当成结构分隔符。</p>
	 *
	 * @throws IllegalArgumentException 规则格式不合法，消息可直接给用户看
	 */
	public static ProxyRule parse(String raw) {
		String text = raw == null ? "" : raw.trim();
		if (text.isEmpty() || "direct".equalsIgnoreCase(text)) {
			return DIRECT;
		}
		URI uri;
		try {
			uri = new URI(text);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException("不是合法的代理 URI（密码等特殊字符请做百分号编码）: " + e.getReason());
		}
		if (!SCHEME.equalsIgnoreCase(uri.getScheme())) {
			throw new IllegalArgumentException("仅支持 socks5:// 或 direct，实际是: " + uri.getScheme());
		}
		String host = uri.getHost();
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("缺少代理主机");
		}
		// IPv6 字面量在 URI 里带方括号（socks5://[::1]:1080），socket 地址不能带
		if (host.startsWith("[") && host.endsWith("]")) {
			host = host.substring(1, host.length() - 1);
		}
		if (uri.getPort() <= 0) {
			throw new IllegalArgumentException("缺少代理端口");
		}
		String username = null;
		String password = null;
		String rawUserInfo = uri.getRawUserInfo();
		if (rawUserInfo != null && !rawUserInfo.isEmpty()) {
			int colon = rawUserInfo.indexOf(':');
			if (colon < 0) {
				username = percentDecode(rawUserInfo);
				password = "";
			} else {
				username = percentDecode(rawUserInfo.substring(0, colon));
				password = percentDecode(rawUserInfo.substring(colon + 1));
			}
		}
		return socks5(host, uri.getPort(), username, password);
	}

	private static String percentDecode(String text) {
		if (text.indexOf('%') < 0) {
			return text;
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream(text.length());
		for (int i = 0; i < text.length(); i++) {
			char c = text.charAt(i);
			if (c == '%' && i + 2 < text.length()) {
				int hi = hexValue(text.charAt(i + 1));
				int lo = hexValue(text.charAt(i + 2));
				if (hi >= 0 && lo >= 0) {
					out.write((hi << 4) | lo);
					i += 2;
					continue;
				}
			}
			byte[] bytes = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
			out.write(bytes, 0, bytes.length);
		}
		return out.toString(StandardCharsets.UTF_8);
	}

	private static int hexValue(char c) {
		if (c >= '0' && c <= '9') {
			return c - '0';
		}
		if (c >= 'a' && c <= 'f') {
			return c - 'a' + 10;
		}
		if (c >= 'A' && c <= 'F') {
			return c - 'A' + 10;
		}
		return -1;
	}

	public boolean isDirect() {
		return direct;
	}

	public String host() {
		return host;
	}

	public int port() {
		return port;
	}

	/** 无凭据时返回 {@code null}；有凭据时密码可能为空串。 */
	public String username() {
		return username;
	}

	/** 无凭据时返回 {@code null}；有凭据时密码可能为空串。 */
	public String password() {
		return password;
	}

	public boolean hasCredentials() {
		return username != null;
	}

	/** 可供日志与界面展示的脱敏描述（永不含凭据）。 */
	public String display() {
		if (direct) {
			return "direct";
		}
		return SCHEME + "://" + host + ":" + port;
	}

	/**
	 * 写回 {@code turbomc.json} 的 {@code proxy} 段 / 配置界面编辑用的完整规则串（<b>含</b>百分号编码后的凭据）。
	 * 仅用于落盘与界面回显，禁止进日志。
	 */
	public String configString() {
		if (direct) {
			return "direct";
		}
		StringBuilder out = new StringBuilder(SCHEME).append("://");
		if (username != null) {
			out.append(percentEncode(username));
			if (password != null) {
				out.append(':').append(percentEncode(password));
			}
			out.append('@');
		}
		// IPv6 字面量在 URI 里必须带方括号
		if (host.indexOf(':') >= 0) {
			out.append('[').append(host).append(']');
		} else {
			out.append(host);
		}
		out.append(':').append(port);
		return out.toString();
	}

	private static String percentEncode(String text) {
		byte[] raw = text.getBytes(StandardCharsets.UTF_8);
		StringBuilder out = new StringBuilder(raw.length + 8);
		for (byte b : raw) {
			int c = b & 0xFF;
			boolean unreserved = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
					|| (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_' || c == '~';
			if (unreserved) {
				out.append((char) c);
			} else {
				out.append('%');
				out.append(Character.toUpperCase(Character.forDigit(c >> 4, 16)));
				out.append(Character.toUpperCase(Character.forDigit(c & 0x0F, 16)));
			}
		}
		return out.toString();
	}

	/** 认证方式的文字说明，同样不含凭据。 */
	public String authText() {
		return hasCredentials() ? "用户名密码认证" : "无认证";
	}

	@Override
	public String toString() {
		return display();
	}
}
