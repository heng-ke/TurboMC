package xyz.turbomc.client.proxy;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次加载后的规则集（纯数据，不碰文件与 Minecraft，方便单测）。
 *
 * <p>对应 {@code turbomc.json} 的 {@code proxy} 段：按会话账号名（{@code byAccount}）命中优先，
 * 否则用 {@code default}。账号映射只允许字符串 → 字符串；规则解析失败时由调用方按
 * {@link #broken(String)} 处理（failClosed：宁可连不上也不泄露真实 IP）。</p>
 */
public final class ProxyRules {
	public enum Kind {
		/** 走原网络。 */
		DIRECT,
		/** 经规则里的 SOCKS5。 */
		SOCKS5,
		/** 配置损坏等无法安全选路的情况：拒绝连接。 */
		BLOCKED
	}

	/** 某个账号的一次选路结果。 */
	public record Resolution(Kind kind, ProxyRule rule, String reason) {
		public static Resolution direct() {
			return new Resolution(Kind.DIRECT, ProxyRule.direct(), null);
		}

		public static Resolution socks5(ProxyRule rule) {
			return new Resolution(Kind.SOCKS5, rule, null);
		}

		public static Resolution blocked(String reason) {
			return new Resolution(Kind.BLOCKED, null, reason);
		}
	}

	private final boolean enabled;
	private final boolean failClosed;
	private final ProxyRule defaultRule;
	private final Map<String, ProxyRule> byAccount;
	private final String loadError;

	private ProxyRules(boolean enabled, boolean failClosed, ProxyRule defaultRule,
			Map<String, ProxyRule> byAccount, String loadError) {
		this.enabled = enabled;
		this.failClosed = failClosed;
		this.defaultRule = defaultRule;
		this.byAccount = byAccount;
		this.loadError = loadError;
	}

	/** 关闭态的默认：所有账号直连。 */
	public static ProxyRules disabled() {
		return new ProxyRules(false, true, ProxyRule.direct(), Map.of(), null);
	}

	/** 规则解析失败：一律阻塞（不静默回退直连，避免配置写错时真实 IP 泄露）。 */
	public static ProxyRules broken(String message) {
		return new ProxyRules(true, true, ProxyRule.direct(), Map.of(), message);
	}

	/**
	 * 从 {@code turbomc.json} 的 proxy 段原始字段解析（与 JSON 文本无关的纯函数）。
	 *
	 * @param enabled      总开关
	 * @param defaultRaw   默认规则原文（{@code direct} 或 {@code socks5://...}）
	 * @param rawAccounts  账号名 → 规则原文
	 * @throws IllegalArgumentException 任一规则非法，消息可直接给用户看（带账号名）
	 */
	public static ProxyRules fromRaw(boolean enabled, String defaultRaw, Map<String, String> rawAccounts) {
		ProxyRule defaultRule;
		try {
			defaultRule = ProxyRule.parse(defaultRaw);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("default: " + e.getMessage());
		}
		Map<String, ProxyRule> byAccount = new LinkedHashMap<>();
		if (rawAccounts != null) {
			for (Map.Entry<String, String> entry : rawAccounts.entrySet()) {
				String account = entry.getKey() == null ? "" : entry.getKey().trim();
				if (account.isEmpty()) {
					throw new IllegalArgumentException("byAccount 不允许空账号名");
				}
				String raw = entry.getValue() == null ? "" : entry.getValue();
				try {
					byAccount.put(account, ProxyRule.parse(raw));
				} catch (IllegalArgumentException e) {
					throw new IllegalArgumentException("byAccount." + account + ": " + e.getMessage());
				}
			}
		}
		return new ProxyRules(enabled, true, defaultRule, Collections.unmodifiableMap(byAccount), null);
	}

	/**
	 * 按会话账号名选出该次连接用的规则。
	 *
	 * <p>账号名精确匹配（区分大小写，与 {@code Session.getUsername()} 的规范形式一致）；
	 * 未命中时回落到 {@code default}。{@code enabled=false} 时全部直连。</p>
	 */
	public Resolution resolve(String username) {
		if (loadError != null) {
			return Resolution.blocked(loadError);
		}
		if (!enabled) {
			return Resolution.direct();
		}
		ProxyRule rule = username == null ? null : byAccount.get(username);
		if (rule == null) {
			rule = defaultRule;
		}
		if (rule == null || rule.isDirect()) {
			return Resolution.direct();
		}
		return Resolution.socks5(rule);
	}

	public boolean enabled() {
		return enabled;
	}

	public boolean failClosed() {
		return failClosed;
	}

	/** {@code default} 规则（配置损坏时也会回落到 direct；损坏请先看 {@link #loadError()}）。 */
	public ProxyRule defaultRule() {
		return defaultRule;
	}

	/** {@code byAccount} 的只读视图（配置损坏时为空表）。 */
	public Map<String, ProxyRule> accounts() {
		return byAccount;
	}

	/** 解析/读取失败的原因；正常加载时为 {@code null}。 */
	public String loadError() {
		return loadError;
	}

	/** 供日志展示的摘要（不含任何凭据）。 */
	public String describe() {
		if (loadError != null) {
			return "配置错误: " + loadError;
		}
		return "enabled=" + enabled + ", failClosed=" + failClosed
				+ ", byAccount=" + byAccount.size() + " 条, default=" + defaultRule.display();
	}
}
