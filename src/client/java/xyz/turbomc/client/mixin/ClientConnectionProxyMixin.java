package xyz.turbomc.client.mixin;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import net.minecraft.network.ClientConnection;
import net.minecraft.network.NetworkingBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import xyz.turbomc.client.proxy.ProxyConnectionInjector;

import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * 游戏连接（进服/快速加入等）改走 SOCKS5。
 *
 * <p>1.21.11 的客户端建连路径：{@code ConnectScreen} 解析出服务器地址后调用静态
 * {@code ClientConnection.connect(InetSocketAddress, NetworkingBackend, ClientConnection)}；
 * 它在这里 new Bootstrap、设 handler、然后 {@code connect(InetAddress,int)}。
 * 我们在 HEAD 按当前会话账号解析规则，再把那个 {@code connect} 改道到
 * {@link ProxyConnectionInjector}。</p>
 *
 * <p>注意：静态 connect 的第三个参数（连接对象）只用于构造 pipeline，不参与选路；
 * 另一条本地连接 {@code connectLocal} 不经过这里，单机/局域网保持直连。</p>
 */
@Mixin(ClientConnection.class)
public abstract class ClientConnectionProxyMixin {
	private static final String CONNECT =
			"connect(Ljava/net/InetSocketAddress;Lnet/minecraft/network/NetworkingBackend;Lnet/minecraft/network/ClientConnection;)Lio/netty/channel/ChannelFuture;";

	@Inject(method = CONNECT, at = @At("HEAD"))
	private static void turbomc$planProxy(InetSocketAddress target, NetworkingBackend backend,
			ClientConnection connection, CallbackInfoReturnable<ChannelFuture> cir) {
		ProxyConnectionInjector.begin(target);
	}

	@Redirect(method = CONNECT,
			at = @At(value = "INVOKE",
					target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"))
	private static ChannelFuture turbomc$connectViaProxy(Bootstrap bootstrap, InetAddress address, int port) {
		return ProxyConnectionInjector.connect(bootstrap, address, port, "game");
	}
}
