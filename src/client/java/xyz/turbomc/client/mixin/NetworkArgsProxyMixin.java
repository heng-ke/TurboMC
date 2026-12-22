package xyz.turbomc.client.mixin;

import net.minecraft.client.RunArgs;
import net.minecraft.client.session.Session;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xyz.turbomc.TurboLog;
import xyz.turbomc.TurboMC;
import xyz.turbomc.client.proxy.ProxyAuthenticator;
import xyz.turbomc.client.proxy.ProxyManager;
import xyz.turbomc.client.proxy.ProxyRule;
import xyz.turbomc.client.proxy.ProxyRules;

import java.net.InetSocketAddress;
import java.net.Proxy;

/**
 * 把原版 {@code RunArgs.Network.netProxy} 换成按账号规则解析出的 SOCKS5 代理。
 *
 * <p>原版（1.21.11）自己就支持 SOCKS5：命令行 {@code --proxyHost/--proxyPort/--proxyUser/--proxyPass}
 * 会构建一个 {@code Proxy(Type.SOCKS)} 存进 {@code netProxy}，随后传给
 * {@code MinecraftClient}（authlib：joinServer 会话校验等）与 {@code ServerResourcePackLoader}
 * （服务器资源包下载，最终是 {@code HttpURLConnection}，原生支持 SOCKS）。但游戏连接（Netty）
 * 不走它，那部分由 {@code ClientConnectionProxyMixin} / {@code ServerListPingerProxyMixin} 负责。</p>
 *
 * <p>只在这里替换，不改下载/认证代码。凭据由 {@link ProxyAuthenticator} 通过全局
 * {@code Authenticator} 提供（{@code java.net.Proxy} 本身不带账号密码）。</p>
 *
 * <p>时机：{@code RunArgs.Network} 在 {@code Main} 里构造，早于 {@code MinecraftClient} 的构造与
 * 魔组客户端入口，所以这里只依赖 {@link ProxyManager} 的惰性加载（{@code TurboMCConfig.ensureLoaded()}），
 * 不依赖初始化顺序。也因为是启动时一次性读取，修改 {@code turbomc.json} 的 {@code proxy} 段后
 * 认证/资源包通道需要重启才生效；游戏连接每次建连都会重新解析，改完重连即可。</p>
 */
@Mixin(RunArgs.Network.class)
public abstract class NetworkArgsProxyMixin {
	@Shadow
	@Final
	@Mutable
	public Proxy netProxy;

	@Inject(method = "<init>", at = @At("TAIL"))
	private void turbomc$routeVanillaChannel(Session session, Proxy proxy, CallbackInfo ci) {
		String username = session == null ? null : session.getUsername();
		ProxyRules.Resolution resolution = ProxyManager.resolve(username);
		if (resolution.kind() == ProxyRules.Kind.BLOCKED) {
			// 规则文件损坏：认证/资源包通道无法改道；游戏连接侧同样会被拒绝，这里只明确记录原因
			TurboMC.LOGGER.error(TurboLog.TAG + "[proxy] {}（认证/资源包通道未启用代理；游戏连接也会被拒绝）",
					resolution.reason());
			return;
		}
		if (resolution.kind() != ProxyRules.Kind.SOCKS5) {
			return;
		}
		ProxyRule rule = resolution.rule();
		this.netProxy = new Proxy(Proxy.Type.SOCKS, new InetSocketAddress(rule.host(), rule.port()));
		ProxyAuthenticator.install(rule);
		TurboMC.LOGGER.info(TurboLog.TAG + "[proxy] 认证/资源包通道改道 {}（账号 {}，{}）",
				rule.display(), username == null ? "未知" : username, rule.authText());
	}
}
