package xyz.turbomc.client.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.util.ReferenceCountUtil;
import xyz.turbomc.TurboLog;
import xyz.turbomc.TurboMC;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.List;

/**
 * 把一条 Netty 出站连接改道到 SOCKS5 代理（放在 MC 自己的 handler 之前）。
 *
 * <p>时间线：Bootstrap 先连到 <em>代理</em> 的 host:port → 代理 TCP 就绪（channelActive）时
 * <b>不</b>向 MC 的 handler 传播，先完成 SOCKS5 握手 → 握手成功后才 fireChannelActive、
 * 放行提前到达的写请求，并把 CONNECT 回包之后多出来的字节交给 MC。这样 MC 不会在隧道尚未
 * 建立时把登录握手包写进代理连接里。</p>
 *
 * <p>这个 handler 自己负责对上层的失败：SOCKS5 任何一步失败都只让本次连接失败，
 * 绝不回退直连（failClosed）。</p>
 */
public final class Socks5ClientHandler extends ChannelDuplexHandler {
	public static final String NAME = "turbomc_socks5";

	private final InetSocketAddress target;
	private final ProxyRule rule;
	private final String label;
	private final Socks5Negotiation negotiation;
	private final List<PendingWrite> queued = new ArrayList<>();

	private ChannelHandlerContext ctx;
	private ChannelPromise connectPromise;
	private boolean ready;
	private boolean activeFired;
	private boolean failed;

	private record PendingWrite(Object message, ChannelPromise promise) {
	}

	/**
	 * @param target 真实游戏服务器地址（SOCKS5 CONNECT 的目标）
	 * @param rule   本次使用的代理规则
	 * @param label  日志标签："game"（进服）或 "ping"（服务器列表刷新）
	 */
	public Socks5ClientHandler(InetSocketAddress target, ProxyRule rule, String label) {
		this.target = target;
		this.rule = rule;
		this.label = label == null ? "" : label;
		this.negotiation = new Socks5Negotiation(target, rule.username(), rule.password());
	}

	/** 入站方向：connect 由 Bootstrap 发起，目标已经是代理地址（见 ProxyConnectionInjector）。 */
	@Override
	public void connect(ChannelHandlerContext ctx, SocketAddress remoteAddress, SocketAddress localAddress,
			ChannelPromise promise) {
		this.ctx = ctx;
		this.connectPromise = promise;
		ChannelPromise proxyPromise = ctx.newPromise();
		proxyPromise.addListener(future -> {
			if (!future.isSuccess()) {
				fail(future.cause() != null ? future.cause()
						: new IOException("无法连接 SOCKS5 代理 " + rule.display()));
			}
		});
		ctx.connect(remoteAddress, localAddress, proxyPromise);
	}

	@Override
	public void channelActive(ChannelHandlerContext ctx) {
		// 连上的是代理，不是目标服务器：先压住 channelActive，等 SOCKS5 握手完成再放行
		sendNegotiationBytes();
	}

	@Override
	public void channelRead(ChannelHandlerContext ctx, Object msg) {
		if (ready) {
			ctx.fireChannelRead(msg);
			return;
		}
		if (!(msg instanceof ByteBuf buf)) {
			ReferenceCountUtil.release(msg);
			return;
		}
		try {
			int length = buf.readableBytes();
			if (length > 0) {
				byte[] data = new byte[length];
				buf.readBytes(data);
				negotiation.feed(data, 0, length);
			}
		} finally {
			buf.release();
		}
		if (negotiation.status() == Socks5Negotiation.Status.FAILED) {
			fail(new IOException(negotiation.error()));
			return;
		}
		sendNegotiationBytes();
		if (negotiation.status() == Socks5Negotiation.Status.DONE) {
			finishHandshake();
		}
	}

	@Override
	public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
		if (ready) {
			ctx.write(msg, promise);
			return;
		}
		// 握手完成前 MC 可能已开始写（它只检查 channel 是否 open，不等 SOCKS5）：先排队，成功后再放行
		queued.add(new PendingWrite(msg, promise));
	}

	@Override
	public void channelInactive(ChannelHandlerContext ctx) {
		if (!ready) {
			fail(new IOException("SOCKS5 握手完成前连接已关闭（代理 " + rule.display() + "）"));
			return;
		}
		ctx.fireChannelInactive();
	}

	@Override
	public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
		if (!ready) {
			fail(cause);
			return;
		}
		ctx.fireExceptionCaught(cause);
	}

	@Override
	public void handlerRemoved(ChannelHandlerContext ctx) {
		releaseQueued(new IOException("SOCKS5 handler 被移除"));
	}

	private void sendNegotiationBytes() {
		byte[] data = negotiation.drainOutbound();
		if (data.length > 0 && ctx != null) {
			ctx.writeAndFlush(Unpooled.wrappedBuffer(data));
		}
	}

	private void finishHandshake() {
		ready = true;
		activeFired = true;
		// 顺序要紧：先让 MC 的 channelActive 把 channel/监听器装好，再完成 connect 承诺，
		// 这样调用方（ConnectScreen / 服务器列表）恢复后立刻能 submit 登录包
		ctx.fireChannelActive();
		if (connectPromise != null && !connectPromise.isDone()) {
			connectPromise.trySuccess();
		}
		byte[] extra = negotiation.leftover();
		if (extra.length > 0) {
			ctx.fireChannelRead(Unpooled.wrappedBuffer(extra));
		}
		List<PendingWrite> flush = new ArrayList<>(queued);
		queued.clear();
		for (PendingWrite pending : flush) {
			ctx.write(pending.message(), pending.promise());
		}
		if (!flush.isEmpty()) {
			ctx.flush();
		}
		String level = "game".equals(label) ? "游戏连接" : ("ping".equals(label) ? "服务器列表 ping" : label);
		if ("game".equals(label)) {
			TurboMC.LOGGER.info(TurboLog.TAG + "[proxy] {}已建立：目标 {}，经 {}（{}）",
					level, targetText(), rule.display(), rule.authText());
		} else {
			TurboMC.LOGGER.debug(TurboLog.TAG + "[proxy] {}已建立：目标 {}，经 {}（{}）",
					level, targetText(), rule.display(), rule.authText());
		}
	}

	private void fail(Throwable cause) {
		if (failed) {
			return;
		}
		failed = true;
		Throwable error = cause != null ? cause
				: new IOException("SOCKS5 代理连接失败（" + rule.display() + "）");
		releaseQueued(error);
		if (connectPromise != null && !connectPromise.isDone()) {
			connectPromise.tryFailure(error);
		}
		if (activeFired && ctx != null) {
			ctx.fireChannelInactive();
		}
		if (ctx != null) {
			ctx.close();
		}
		TurboMC.LOGGER.warn(TurboLog.TAG + "[proxy] {}经 {} 连接 {} 失败：{}",
				label.isEmpty() ? "" : label + " ", rule.display(), targetText(), error.getMessage());
	}

	private void releaseQueued(Throwable error) {
		if (queued.isEmpty()) {
			return;
		}
		List<PendingWrite> copy = new ArrayList<>(queued);
		queued.clear();
		for (PendingWrite pending : copy) {
			ReferenceCountUtil.release(pending.message());
			pending.promise().tryFailure(error);
		}
	}

	private String targetText() {
		return target.getHostString() + ":" + target.getPort();
	}
}
