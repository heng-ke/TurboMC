package xyz.turbomc.client.proxy;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelInitializer;
import net.minecraft.client.MinecraftClient;
import xyz.turbomc.TurboLog;
import xyz.turbomc.TurboMC;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 把 MC 的 Netty 建连（游戏连接与服务器列表 ping）改道到 SOCKS5 的桥。
 *
 * <p>用法（由 mixin 调用）：在 MC 建连方法入口 {@link #begin(InetSocketAddress)} 挂上目标和规则，
 * 紧跟其后的 {@code Bootstrap.connect(InetAddress,int)} 调用被重定向到
 * {@link #connect(Bootstrap, InetAddress, int, String)}，在那里包一层 pipeline 并连到代理。
 * 用 {@link ThreadLocal} 传递是因为这两个调用在同一条线程上同步发生，且 ping 与进服可能并发。</p>
 *
 * <p>规则解析失败（{@code BLOCKED}，例如 {@code turbomc.json} 的 proxy 段写错）时直接抛出异常
 * 让本次连接失败，不静默回退直连——failClosed 的底线。</p>
 */
public final class ProxyConnectionInjector {
	private record Pending(InetSocketAddress target, ProxyRules.Resolution resolution) {
	}

	private static final ThreadLocal<Pending> PENDING = new ThreadLocal<>();

	/** 已提示过「账号未命中」的会话名：每个进程只提示一次，避免每次刷新服务器列表都刷日志。 */
	private static final Set<String> WARNED_MISSES = ConcurrentHashMap.newKeySet();

	private ProxyConnectionInjector() {
	}

	/** 在 MC 建连入口（mixin {@code @Inject HEAD}）调用：按当前会话账号解析规则并暂存到当前线程。 */
	public static void begin(InetSocketAddress target) {
		String username = currentUsername();
		ProxyRules rules = ProxyManager.rules();
		ProxyRules.Resolution resolution = rules.resolve(username);
		if (resolution.kind() == ProxyRules.Kind.DIRECT && username != null
				&& rules.loadError() == null && rules.enabled()
				&& !rules.accounts().isEmpty() && !rules.accounts().containsKey(username)
				&& rules.defaultRule().isDirect()
				&& WARNED_MISSES.add(username)) {
			// 账号名与 byAccount 的键不一致时规则会静默失效、回落直连：拼错账号名是最常见的配置错误
			TurboMC.LOGGER.warn(TurboLog.TAG
					+ "[proxy] 账号 {} 未命中 byAccount（已配置 {} 条账号规则）且 default=direct，本次直连；请检查账号名拼写（区分大小写）",
					username, rules.accounts().size());
		}
		PENDING.set(new Pending(target, resolution));
	}

	private static String currentUsername() {
		MinecraftClient client = MinecraftClient.getInstance();
		return client == null || client.getSession() == null ? null : client.getSession().getUsername();
	}

	/**
	 * 替换 {@code Bootstrap.connect(InetAddress,int)} 调用。
	 *
	 * @param label 日志标签（"game" / "ping"）
	 * @return 原始语义的 future：走代理时要等 SOCKS5 握手完成才成功
	 */
	public static ChannelFuture connect(Bootstrap bootstrap, InetAddress address, int port, String label) {
		Pending pending = PENDING.get();
		PENDING.remove();
		if (pending == null) {
			// 不是从已挂规则的入口进来的（理论上不会发生）：保持原样直连
			return bootstrap.connect(address, port);
		}
		ProxyRules.Resolution resolution = pending.resolution();
		if (resolution.kind() == ProxyRules.Kind.BLOCKED) {
			// 调用方（ConnectScreen 线程 / 服务器列表）都有 try-catch，这里抛出即优雅失败
			throw new IllegalStateException("[turbomc/proxy] " + resolution.reason());
		}
		if (resolution.kind() != ProxyRules.Kind.SOCKS5) {
			return bootstrap.connect(address, port);
		}
		ProxyRule rule = resolution.rule();
		ChannelHandler original = bootstrap.config().handler();
		bootstrap.handler(new ChannelInitializer<Channel>() {
			@Override
			protected void initChannel(Channel channel) {
				// 放在 MC 的全部 handler 之前：先由它完成 SOCKS5 握手并压住 channelActive
				channel.pipeline().addLast(Socks5ClientHandler.NAME,
						new Socks5ClientHandler(pending.target(), rule, label));
				if (original != null) {
					channel.pipeline().addLast(original);
				}
			}
		});
		return bootstrap.connect(new InetSocketAddress(rule.host(), rule.port()));
	}
}
