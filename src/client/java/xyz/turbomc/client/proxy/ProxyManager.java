package xyz.turbomc.client.proxy;

import xyz.turbomc.TurboLog;
import xyz.turbomc.TurboMC;
import xyz.turbomc.client.config.TurboMCConfig;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把 {@code turbomc.json} 的 {@code proxy} 段解析成 {@link ProxyRules}。
 *
 * <p>规则并入了主配置，不再维护单独的 proxy.json。生效时机：</p>
 * <ul>
 *   <li>在模组配置界面修改并保存 → {@link TurboMCConfig} 的内存实例立即更新，下一次建立
 *       游戏连接 / 服务器列表 ping 即按新规则选路；</li>
 *   <li>手改 {@code turbomc.json} 不会在运行中热重载（与其它配置项一致），需要重启客户端；</li>
 *   <li>启动早期（{@code RunArgs.Network} 构造）先通过 {@link TurboMCConfig#ensureLoaded()}
 *       加载一次，保证认证/资源包通道在客户端入口执行前就能读到规则。</li>
 * </ul>
 *
 * <p>解析失败（规则写错）时返回 {@link ProxyRules#broken(String)}：一律拒绝连接，不静默回退直连。</p>
 */
public final class ProxyManager {
	private static volatile Draft cachedDraft;
	private static volatile ProxyRules cachedRules;

	private record Draft(boolean enabled, String defaultRule, Map<String, String> byAccount) {
	}

	private ProxyManager() {
	}

	/**
	 * 按账号名解析当前规则。
	 *
	 * @param username 会话账号名（{@code Session.getUsername()}），可为 null
	 */
	public static ProxyRules.Resolution resolve(String username) {
		return rules().resolve(username);
	}

	/** 读取当前配置段并解析（按原始字段内容缓存，变化时才重新解析并打日志）。 */
	public static ProxyRules rules() {
		TurboMCConfig.ensureLoaded();
		TurboMCConfig.Proxy section = TurboMCConfig.get().proxy;
		// normalizeSections 已保证非空；这里兜底防御（配置界面可能替换整个段）
		boolean enabled = section == null || section.isEnabled();
		String defaultRule = section == null || section.defaultRule == null ? "direct" : section.defaultRule;
		Map<String, String> rawAccounts = section == null || section.byAccount == null
				? Map.of() : section.byAccount;
		Draft draft = new Draft(enabled, defaultRule,
				Collections.unmodifiableMap(new LinkedHashMap<>(rawAccounts)));
		ProxyRules rules = cachedRules;
		if (rules != null && draft.equals(cachedDraft)) {
			return rules;
		}
		synchronized (ProxyManager.class) {
			rules = cachedRules;
			if (rules != null && draft.equals(cachedDraft)) {
				return rules;
			}
			String error = null;
			try {
				rules = ProxyRules.fromRaw(enabled, defaultRule, rawAccounts);
			} catch (IllegalArgumentException e) {
				error = "turbomc.json 的 proxy 段无效: " + e.getMessage();
				rules = ProxyRules.broken(error);
			}
			cachedDraft = draft;
			cachedRules = rules;
			if (error != null) {
				// failClosed 语义：规则写坏了就拒绝连接，绝不悄悄回到直连
				TurboMC.LOGGER.error(TurboLog.TAG + "[proxy] {}（按 failClosed 处理：多人连接会被拒绝，直到配置修好）", error);
			} else {
				TurboMC.LOGGER.info(TurboLog.TAG + "[proxy] 已加载规则：{}", rules.describe());
			}
			return rules;
		}
	}
}
