package xyz.turbomc.client.mixin;

import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import net.minecraft.client.network.MultiplayerServerListPinger;
import net.minecraft.client.network.ServerAddress;
import net.minecraft.client.network.ServerInfo;
import net.minecraft.network.NetworkingBackend;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xyz.turbomc.client.proxy.ProxyConnectionInjector;

import java.net.InetAddress;
import java.net.InetSocketAddress;

/**
 * 多人列表的服务器 ping 也走 SOCKS5。
 *
 * <p>刷新服务器列表时客户端会独立连一次目标服务器去取 MOTD；这一步同样暴露真实 IP，
 * 按“与目标游戏服务器交互的都走代理”的口径一并覆盖。它自己 new Bootstrap，不走
 * {@code ClientConnection.connect}，所以需要单独注入。</p>
 */
@Mixin(MultiplayerServerListPinger.class)
public abstract class ServerListPingerProxyMixin {
	private static final String PING =
			"ping(Ljava/net/InetSocketAddress;Lnet/minecraft/client/network/ServerAddress;Lnet/minecraft/client/network/ServerInfo;Lnet/minecraft/network/NetworkingBackend;)V";

	@Inject(method = PING, at = @At("HEAD"))
	private void turbomc$planProxy(InetSocketAddress address, ServerAddress serverAddress,
			ServerInfo info, NetworkingBackend backend, CallbackInfo ci) {
		ProxyConnectionInjector.begin(address);
	}

	@Redirect(method = PING,
			at = @At(value = "INVOKE",
					target = "Lio/netty/bootstrap/Bootstrap;connect(Ljava/net/InetAddress;I)Lio/netty/channel/ChannelFuture;"))
	private ChannelFuture turbomc$connectViaProxy(Bootstrap bootstrap, InetAddress address, int port) {
		return ProxyConnectionInjector.connect(bootstrap, address, port, "ping");
	}
}
