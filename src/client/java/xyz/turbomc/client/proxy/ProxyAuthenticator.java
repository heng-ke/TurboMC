package xyz.turbomc.client.proxy;

import xyz.turbomc.TurboLog;
import xyz.turbomc.TurboMC;

import java.net.Authenticator;
import java.net.PasswordAuthentication;

/**
 * 给走 {@code java.net.Proxy}(SOCKS) 的原生通道提供用户名密码。
 *
 * <p>为什么需要它：{@code java.net.Proxy} 只带类型和地址，不带凭据。JDK 的 SOCKS 实现
 * （{@code SocksSocketImpl}）在代理要求用户名密码时，会以 protocol="SOCKS5" 回调
 * {@link Authenticator}；Minecraft 原版的命令行 SOCKS 代理也是用 {@code Authenticator.setDefault} 做的。
 * 受影响的是 authlib 的认证/会话请求与服务器资源包下载（二者都走 {@code HttpURLConnection} + {@code Proxy}）。</p>
 *
 * <p>限制：{@code Authenticator.setDefault} 是 JVM 全局唯一的。本模组一个进程只有一个账号一条链路，
 * 因此与其它设置不冲突；但会替换掉启动前已有的默认 Authenticator（原版传了
 * {@code --proxyUser/--proxyPass} 时也会设一个）。</p>
 */
public final class ProxyAuthenticator extends Authenticator {
	private static final Object LOCK = new Object();
	private static volatile ProxyRule active;
	private static boolean installed;

	private ProxyAuthenticator() {
	}

	/** 安装并记录当前生效的凭据；规则不含凭据时什么也不做。 */
	public static void install(ProxyRule rule) {
		if (rule == null || rule.isDirect() || !rule.hasCredentials()) {
			return;
		}
		synchronized (LOCK) {
			active = rule;
			if (installed) {
				return;
			}
			Authenticator.setDefault(new ProxyAuthenticator());
			installed = true;
			TurboMC.LOGGER.info(TurboLog.TAG + "[proxy] 已安装 SOCKS5 凭据回调（仅响应 SOCKS5 协议请求，密码不落日志）");
		}
	}

	@Override
	protected PasswordAuthentication getPasswordAuthentication() {
		ProxyRule rule = active;
		if (rule == null) {
			return null;
		}
		// JDK SocksSocketImpl 的请求参数固定为 protocol="SOCKS5"（见 JDK 源码 authenticate()）。
		// 其它协议（HTTP Basic 等）不回答，避免把代理密码发给无关服务。
		if (!"SOCKS5".equalsIgnoreCase(getRequestingProtocol())) {
			return null;
		}
		return new PasswordAuthentication(rule.username(), rule.password().toCharArray());
	}
}
