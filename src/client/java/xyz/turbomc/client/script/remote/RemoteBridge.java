package xyz.turbomc.client.script.remote;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import org.java_websocket.WebSocket;
import org.java_websocket.WebSocketImpl;
import org.java_websocket.drafts.Draft;
import org.java_websocket.drafts.Draft_6455;
import org.java_websocket.exceptions.InvalidDataException;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.handshake.ServerHandshakeBuilder;
import org.java_websocket.server.WebSocketServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.script.ScriptEngine;
import xyz.turbomc.client.script.action.Snapshots;
import xyz.turbomc.client.script.sb3.Sb3Mapping;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import xyz.turbomc.TurboLog;

/**
 * 远程开发桥的 WebSocket 服务端，也是协议的唯一入口。
 *
 * <p>职责边界：端口绑定、Origin 校验、握手、心跳、单控制者；把三类消息分发给协作对象
 * ——动作交给 {@link RemoteExecutor}（FIFO + 每 tick 预算），状态读交给
 * {@link SnapshotPublisher}（每 tick 一帧）。本类不直接碰 VM，也不做动作的业务语义。</p>
 *
 * <p><b>线程模型</b>：所有回调都在 Java-WebSocket 的 I/O 线程上。因此这里只处理
 * 无状态消息（hello / ping / 未知类型）；任何要碰客户端状态的动作，一律投递回主线程，
 * 与项目其它跨线程边界（如聊天回调）保持同一约定。</p>
 *
 * <p><b>默认不监听</b>：只有 {@code dev.enabled} 为真时才 {@link #start()}。
 * 开发环境与正式实例都默认关闭，玩家不受影响。</p>
 */
public final class RemoteBridge {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/remote");
	private static final Gson GSON = new Gson();
	private static final RemoteBridge INSTANCE = new RemoteBridge();
	/** 启动失败后的重试间隔。取 5 秒：够躲开「端口刚被释放」这类瞬时冲突，又不会让人等太久。 */
	private static final long RETRY_MS = 5_000L;
	/** 默认与回退用的绑定地址。 */
	private static final String LOOPBACK = "127.0.0.1";
	/** 同一来源连续失败几次后暂停受理。 */
	private static final int MAX_AUTH_FAILURES = 5;
	/** 暂停受理的时长。 */
	private static final long AUTH_BLOCK_MS = 60_000L;
	/**
	 * 连上后多久没发 {@code hello} 就关掉。
	 *
	 * <p>不加这条的话，一个只建连接不说话的程序可以一直占着一个待认证槽位：它不会超时，
	 * 因为服务端发的 WS ping 它照样会回 pong。</p>
	 */
	private static final long HELLO_TIMEOUT_MS = 5_000L;
	/** 出站队列超过这个长度就丢弃画面帧：画面必须让路给快照。 */
	private static final int MAX_PENDING_FRAMES = 2;

	private Server server;
	private int port;
	/** 本次监听使用的配置端口（{@code 0} = 自动）。运行中配置变了要重开监听（B12）。 */
	private int wantedPort;
	/**
	 * 本次监听的地址（原文，未经回退）。
	 *
	 * <p>与 {@link #wantedPort} 同一用途：运行中改了绑定地址就要重开监听，
	 * 否则用户填了 {@code 0.0.0.0} 却仍然只有本机能连。</p>
	 */
	private String wantedAddress = "";
	/**
	 * HUD / F7 展示用的主机部分。
	 *
	 * <p><b>必须缓存</b>：绑定 {@code 0.0.0.0} 时用户要知道的是「这台机器的内网 IP」，
	 * 而枚举网卡（{@code NetworkInterface}）在 Windows 上并不便宜；HUD 每帧都渲染，
	 * 在那里现算会直接掉帧。绑定成功时算一次即可。</p>
	 */
	private volatile String displayHost = "127.0.0.1";
	/** 上一次因非法绑定地址而告警的内容；避免每 tick 刷一条同样的 WARN。 */
	private String warnedBindAddress;
	/** 待认证连接建立时刻，用于 {@link #HELLO_TIMEOUT_MS} 超时。 */
	private volatile long pendingSince;
	/**
	 * 各来源的认证失败计数。
	 *
	 * <p>键是来源 IP。自动生成的 60 bit 令牌并不需要限速，但<b>手动设置</b>的令牌可以很短，
	 * 那时这层就是唯一的防线。表本身也要防滥用：公网扫描会给每个来源留一条记录。</p>
	 */
	private final Map<String, AuthFailure> authFailures = new ConcurrentHashMap<>();
	private volatile WebSocket controller;
	/**
	 * 当前会话是否为 {@code control}（只改配置、控制启停，内 VM 不让位）。
	 *
	 * <p>与 {@link #controller} 同生命周期：握手时写、断开时清。断开路径必须看它——
	 * 控制会话若走了 {@code endRemoteSession()}，会把 {@code scriptEngineEnabled}
	 * 写 false 并落盘，用户看一眼配置就把无人值守开关关死了。</p>
	 */
	private volatile boolean controlSession;
	/**
	 * 控制会话的快照节流计数：每 {@link #CONTROL_SNAPSHOT_EVERY_TICKS} tick 推一帧。
	 *
	 * <p>浏览器侧所有 reporter 都同步读快照，完全不给就是「恒返回空」；
	 * 但控制面板不需要 20 Hz，降频既保功能又不占带宽。</p>
	 */
	private int controlSnapTicks;
	/** 控制会话推快照的间隔（tick）；4 = 5 Hz。 */
	private static final int CONTROL_SNAPSHOT_EVERY_TICKS = 4;
	/** 上一次推给控制面板的引擎状态；只在变化时推，避免每 tick 一帧。 */
	private String lastEngineState = "";
	/**
	 * 启动失败后的冷却截止时刻（{@link System#currentTimeMillis()}）。
	 *
	 * <p>{@code TurboMCClient} 每 tick 都会问一次「该起没起」，而 {@link #bind} 失败时要
	 * 阻塞等 latch（最长 2 秒）。没有冷却的话，端口被占的情况下每 tick 都白等一次，
	 * 主线程直接卡死——症状是「一开远程就掉帧到 0」。</p>
	 */
	private long retryAfter;
	/** 上一次启动失败的原因，供 HUD 显示。成功或停止后清空。 */
	private volatile String lastError = "";
	/**
	 * 握手要用的世界名与实例名，由主线程每 tick 刷新。
	 *
	 * <p>握手跑在 WebSocket I/O 线程上：直接读 {@code client.world} 会撞上主线程切维度 /
	 * 退出世界，欢迎包里就可能出现旧维度或空串；读配置同理（界面正在改）。
	 * 这两个字段只在主线程写、I/O 线程读，用 {@code volatile} 保证可见性即可。</p>
	 */
	private volatile String cachedWorld = "";
	private volatile String cachedInstance = "";
	/**
	 * 生效中的 Origin 白名单，由主线程每 tick 从配置刷新。
	 *
	 * <p>握手在 WebSocket I/O 线程上，不能去遍历配置里的那个 {@code ArrayList}（界面随时会改它）。
	 * 每 tick 拷一份不可变快照放在这里：改配置最迟下一 tick 生效，不需要重开监听。
	 * 从列表里去掉的来源会被 {@link #revokeRemovedOrigin()} 断开当前连接。</p>
	 */
	private volatile List<String> allowedOrigins = List.of();
	/** 当前控制者的 Origin，用于「来源被移除后断开它」。{@code null} 表示握手没带。 */
	private volatile String controllerOrigin;
	/**
	 * 生效中的令牌，由主线程每 tick 从配置刷新。
	 *
	 * <p>与 {@link #allowedOrigins} 同一套理由：{@code hello} 跑在 WebSocket I/O 线程上，
	 * 不能去读配置对象（界面随时在改）；也不能在那里调「懒生成」，因为那会写盘——I/O
	 * 线程上做文件写入会把整个连接的握手卡住。</p>
	 */
	private volatile String activeToken = "";
	/**
	 * 已连接但尚未通过 {@code hello} 认证的连接。
	 *
	 * <p><b>为什么要有这个字段</b>：认证失败不能影响已有会话。若在 {@code onOpen} 就把
	 * {@code controller} 指向新连接，任何一个错误的连接都会走 {@code onClose} →
	 * {@code endRemoteSession()}，把用户正在跑的内 VM 或正常远程会话顶掉——那是无需令牌
	 * 就能触发的拒绝服务。所以新连接先进 {@code pending}，认证通过才接管。</p>
	 *
	 * <p>只保留最近一条：同一时刻不需要两个待认证连接，多余的直接关掉。</p>
	 */
	private volatile WebSocket pending;
	private final SnapshotPublisher snapshotPublisher = new SnapshotPublisher();
	/**
	 * 快照序列化缓冲。
	 *
	 * <p>Gson 的 {@code toJson(Object)} 内部先建 {@code StringWriter} 再取 {@code toString()}，
	 * 一份快照要复制两次。这些快照每 tick 一份（20 Hz），缓冲复用后只剩一次 {@code toString()}
	 * （{@code send(String)} 必须给 String，这一步省不掉）。</p>
	 *
	 * <p>只在渲染线程的 {@code tick} 里使用，天然串行；不要把这个缓冲挪到会并发发送的路径上。</p>
	 */
	private final StringBuilder snapshotBuffer = new StringBuilder(8192);
	private final RemoteExecutor executor = new RemoteExecutor();

	private RemoteBridge() {
	}

	public static RemoteBridge get() {
		return INSTANCE;
	}

	/** 是否已在监听。 */
	public boolean running() {
		return server != null;
	}

	/** 实际监听的端口；未监听时为 0。HUD 用它显示「远程调试 127.0.0.1:端口」。 */
	public int port() {
		return port;
	}

	/**
	 * 展示用的接入点，如 {@code 127.0.0.1:35671} 或 {@code 192.168.1.5:35671}。
	 *
	 * <p>HUD 与 F7 面板都显示它而不是裸端口：非回环绑定时用户要填进浏览器的是
	 * 「地址 + 端口」两段，只给端口等于让他自己去查 IP。</p>
	 */
	public String endpoint() {
		if (!running()) {
			return "";
		}
		return displayHost + ":" + port;
	}

	/** 当前是否只监听回环（HUD 据此决定措辞）。 */
	public boolean loopbackOnly() {
		return RemoteAuth.isLoopback(wantedAddress) || wantedAddress.isEmpty();
	}

	/** 最近一次启动失败的原因；正常监听时为空串。 */
	public String lastError() {
		return lastError;
	}

	/**
	 * 按配置启动监听。
	 *
	 * <p>自动分配时从 {@link RemoteProtocol#BASE_PORT} 起逐个尝试；固定端口被占则失败并写日志，
	 * 不静默改成自动——用户填了具体端口就是要求那个端口。</p>
	 *
	 * @return 是否成功监听
	 */
	public boolean start() {
		if (running()) {
			return true;
		}
		long now = System.currentTimeMillis();
		if (now < retryAfter) {
			return false;
		}
		TurboMCConfig config = TurboMCConfig.get();
		int wanted = config.remotePort();
		wantedPort = wanted;
		wantedAddress = config.remoteBindAddress();
		// 先把白名单拍一份快照：监听可能在下一 tick 之前就收到连接，那时 tick 还没来得及刷新
		allowedOrigins = config.remoteAllowedOrigins();
		// 地址在这里定一次，整个 bind 循环用同一个值：中途读配置可能拿到半改状态
		String host = resolveBindHost(wantedAddress);

		if (wanted > 0) {
			if (bind(host, wanted)) {
				return started(host, wanted, "固定端口");
			}
			return failed("端口 " + wanted + " 被占用或无法绑定");
		}

		for (int i = 0; i < RemoteProtocol.MAX_PORT_TRIES; i++) {
			int candidate = RemoteProtocol.BASE_PORT + i;
			if (bind(host, candidate)) {
				return started(host, candidate, "自动分配");
			}
		}
		return failed(RemoteProtocol.BASE_PORT + " 起的 " + RemoteProtocol.MAX_PORT_TRIES + " 个端口都不可用");
	}

	/**
	 * 把配置里的绑定地址解析成可直接交给 {@code InetSocketAddress} 的主机串。
	 *
	 * <p>非法值回退到回环并告警一次——不是静默忽略：用户填了 {@code 192.168.1.5 }（尾随空格）
	 * 或 {@code 192.168.1.256} 时，若只是「没生效」，他会以为模组坏了。</p>
	 */
	private String resolveBindHost(String configured) {
		String value = configured == null ? "" : configured.trim();
		if (value.isEmpty()) {
			return LOOPBACK;
		}
		if (value.equalsIgnoreCase("localhost")) {
			return LOOPBACK;
		}
		if (RemoteAuth.isValidBindAddress(value)) {
			return value;
		}
		if (!value.equals(warnedBindAddress)) {
			warnedBindAddress = value;
			LOG.warn(TurboLog.TAG + "[remote] 绑定地址 \"{}\" 不是合法的 IP 字面量，按 127.0.0.1 处理", value);
		}
		return LOOPBACK;
	}

	private boolean started(String host, int boundPort, String how) {
		port = boundPort;
		retryAfter = 0L;
		lastError = "";
		// 本方法在主线程（syncRemoteBridge → tick）上：先把手里的两个字段暖起来，
		// 万一握手在下一帧 tick 之前就到了，读到的也不是空串
		cachedWorld = currentWorld();
		cachedInstance = instanceName();
		activeToken = ensureToken();
		displayHost = displayHostFor(host);
		LOG.info(TurboLog.TAG + "[remote] 监听 {}:{}（{}）{}", host, boundPort, how,
				RemoteAuth.isLoopback(host) ? "" : "—— 局域网可访问，连接需要令牌");
		return true;
	}

	/**
	 * 展示用的主机部分。
	 *
	 * <p>绑定 {@code 0.0.0.0} 时它本身对用户毫无操作意义——他要填的是「这台机器在局域网里
	 * 的地址」，所以换成第一个非回环 IPv4。</p>
	 */
	private static String displayHostFor(String host) {
		if (RemoteAuth.isLoopback(host)) {
			return LOOPBACK;
		}
		if (host.equals("0.0.0.0") || host.equals("::")) {
			String local = firstNonLoopbackIpv4();
			return local.isEmpty() ? host : local;
		}
		return host;
	}

	/**
	 * 第一个非回环、非链路本地、非虚拟网卡的 IPv4。
	 *
	 * <p>跳过虚拟网卡（VMware / VirtualBox / Hyper-V / WSL）是必要的：那些地址在局域网里
	 * 根本不可达，显示出来只会让用户填一个永远连不上的 IP。</p>
	 */
	private static String firstNonLoopbackIpv4() {
		try {
			Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
			if (interfaces == null) {
				return "";
			}
			while (interfaces.hasMoreElements()) {
				NetworkInterface nic = interfaces.nextElement();
				if (!nic.isUp() || nic.isLoopback() || nic.isVirtual()) {
					continue;
				}
				Enumeration<InetAddress> addresses = nic.getInetAddresses();
				while (addresses.hasMoreElements()) {
					InetAddress address = addresses.nextElement();
					if (address instanceof Inet4Address
							&& !address.isLoopbackAddress()
							&& !address.isLinkLocalAddress()) {
						return address.getHostAddress();
					}
				}
			}
		} catch (SocketException e) {
			LOG.debug(TurboLog.TAG + "[remote] 枚举网卡失败: {}", e.toString());
		}
		return "";
	}

	/**
	 * 确保存在可用令牌；没有就生成一份并落盘。
	 *
	 * <p>日志只在<b>生成 / 轮换</b>时打一次完整值，之后每次启动都不再打：
	 * {@code latest.log} 是最容易被整份贴出去的排障材料，凭据出现一次已足够，
	 * 每次启动都刷一遍等于持续扩大泄露面。</p>
	 *
	 * <p>生成前先重读磁盘：多开时两个客户端共享同一份配置，几乎同时首启会各自生成
	 * 一份并互相覆盖，症状是「同一个令牌，一个实例能连、另一个连不上」。以磁盘为准即可收敛。</p>
	 */
	private String ensureToken() {
		if (!TurboMCConfig.get().remoteToken().isEmpty()) {
			return TurboMCConfig.get().remoteToken();
		}
		// 多开并发：另一个实例可能已经写好了一份
		TurboMCConfig.load();
		String existing = TurboMCConfig.get().remoteToken();
		if (!existing.isEmpty()) {
			return existing;
		}
		String token = RemoteAuth.newToken();
		TurboMCConfig.get().setRemoteToken(token);
		logTokenCreated(token);
		return token;
	}

	/** 生成 / 轮换后把完整令牌写一次日志，附一句该说什么。 */
	private static void logTokenCreated(String token) {
		LOG.info(TurboLog.TAG + "[remote] 远程桥令牌：{}", RemoteAuth.format(token));
		LOG.info(TurboLog.TAG + "[remote] 此令牌用于远程桥认证，请勿连同日志一并分享；随时可在 F7 运行面板查看");
	}

	/** 启动失败：记原因并进入冷却，避免每 tick 重试把主线程卡在绑定等待上。 */
	private boolean failed(String reason) {
		lastError = reason;
		retryAfter = System.currentTimeMillis() + RETRY_MS;
		LOG.error(TurboLog.TAG + "[remote] 远程桥未启动：{}（{} 秒后重试）", reason, RETRY_MS / 1000);
		return false;
	}

	/** 停止监听并断开当前控制者。幂等。 */
	public void stop() {
		Server current = server;
		boolean hadController = controller != null;
		server = null;
		port = 0;
		controller = null;
		controllerOrigin = null;
		// 待认证连接随服务端一起关掉（server.stop 会断开所有连接，这里只是清引用）
		pending = null;
		// 关掉再开（或改了端口）应当立刻重试，不继承上一次失败的冷却
		retryAfter = 0L;
		lastError = "";
		// 断线前积压的按键/移动请求不能带到下一次连接
		executor.clear();
		// 停监听后继续取帧只是白白截图：没有连接可发
		StreamPublisher.get().stopStream();
		// controller 已置空，onClose 的「controller == conn」不再成立；这里必须显式收尾，
		// 否则引擎会永久停在 REMOTE（HUD 一直写「远程调试中」，F6 也改不回来）
		if (hadController) {
			onMainThread(() -> ScriptEngine.get().endRemoteSession());
		}
		if (current == null) {
			return;
		}
		try {
			current.stop(1000);
		} catch (Exception e) {
			LOG.warn(TurboLog.TAG + "[remote] 停止服务端时出错: {}", e.toString());
		}
		LOG.info(TurboLog.TAG + "[remote] 已停止监听");
	}

	/**
	 * 绑定一个端口并等待结果。
	 *
	 * <p>Java-WebSocket 的 {@code start()} 是异步的：绑定失败走 {@code onError} 而不是抛异常。
	 * 所以这里用 latch 等一小会儿，否则「端口被占」会被当成启动成功，
	 * 后续所有连接都石沉大海。</p>
	 */
	private boolean bind(String host, int candidate) {
		CountDownLatch latch = new CountDownLatch(1);
		AtomicBoolean ok = new AtomicBoolean(false);
		Server instance = new Server(new InetSocketAddress(host, candidate), latch, ok);
		try {
			instance.start();
			if (!latch.await(2, TimeUnit.SECONDS) || !ok.get()) {
				instance.stop(0);
				return false;
			}
		} catch (InterruptedException e) {
			// 不等了也不能把刚起来（或正在起来）的服务端丢下：否则线程与端口泄漏，
			// 之后每 5 秒都会在同一个端口再失败一次（B13）
			try {
				instance.stop(0);
			} catch (InterruptedException ignored) {
				// stop() 内部也会响应中断；这里本来就在中断路径上
			}
			Thread.currentThread().interrupt();
			return false;
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 端口 {} 绑定异常: {}", candidate, e.toString());
			return false;
		}
		server = instance;
		return true;
	}

	/**
	 * 应用新的令牌；若已有连接则断开它。
	 *
	 * <p>必须显式收尾：{@code controller} 置空后 {@code onClose} 里「controller == conn」
	 * 不再成立，不在这里调 {@code endRemoteSession()} 的话，引擎会永久停在 REMOTE，
	 * HUD 一直写「远程调试中」而浏览器那边已经断了。</p>
	 */
	private void applyToken(String token) {
		activeToken = token;
		WebSocket socket = controller;
		if (socket == null) {
			return;
		}
		LOG.info(TurboLog.TAG + "[remote] 令牌已变更，断开当前连接");
		controller = null;
		controllerOrigin = null;
		// 旧令牌的会话积压的按键/移动不能在新令牌的会话里执行
		executor.clear();
		StreamPublisher.get().stopStream();
		try {
			socket.send("{\"t\":\"" + RemoteProtocol.T_STOPPED + "\"}");
			socket.close(1008, "token rotated");
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 断开旧令牌连接失败: {}", e.toString());
		}
		onMainThread(() -> ScriptEngine.get().endRemoteSession());
	}

	/** 当前是否已有控制者。 */
	public boolean hasController() {
		return controller != null && controller.isOpen();
	}

	/**
	 * 每 tick 调用（**必须在主线程**）：有控制者时推一帧快照。
	 *
	 * <p>序列化放在主线程是刻意的：采集必须读客户端状态，若先投递到 I/O 线程再读，
	 * 会与 tick 并发。而 {@code send()} 本身是异步入队的，主线程调用不会阻塞网络。</p>
	 */
	public void tick(MinecraftClient client) {
		// 端口只在 start() 时读一次（bind 会阻塞），这里补一次变化检测：运行中改了端口，
		// 不重开监听的话 HUD 还显示旧端口、新端口永远不生效（B12）
		// 绑定地址同理：改了 0.0.0.0 却不重启，用户会以为「设了没反应」
		String configuredAddress = TurboMCConfig.get().remoteBindAddress();
		boolean portChanged = TurboMCConfig.get().remotePort() != wantedPort;
		boolean addressChanged = !configuredAddress.equals(wantedAddress == null ? "" : wantedAddress);
		if (running() && (portChanged || addressChanged)) {
			LOG.info(TurboLog.TAG + "[remote] 监听参数已变更，重启监听");
			stop();
			start();
		}
		// 每 tick 采一次握手要用的字段（主线程）。放在「没有连接就 return」之前：
		// 断线期间世界可能换了，下一次握手不能拿着断开时的旧值。
		cachedWorld = client == null || client.world == null
				? ""
				: client.world.getRegistryKey().getValue().toString();
		cachedInstance = instanceName();
		// 白名单同理：模组菜单里改完，下一次握手就用新的一份，不必重开监听
		allowedOrigins = TurboMCConfig.get().remoteAllowedOrigins();
		// 令牌同理；空值不回退到「放行」，见 RemoteAuth.matches 的约定
		String configuredToken = TurboMCConfig.get().remoteToken();
		if (configuredToken.isEmpty()) {
			// 字段被清空 = 要求换一个新的（配置界面的「重新生成」就是这个操作）。
			// 不当作「保持不变」：那会让用户以为换了令牌，实际旧令牌还在生效
			if (!activeToken.isEmpty()) {
				String token = RemoteAuth.newToken();
				TurboMCConfig.get().setRemoteToken(token);
				logTokenCreated(token);
				applyToken(token);
			}
		} else if (!configuredToken.equals(activeToken)) {
			// 令牌变了：已建立的连接仍在用旧令牌，必须断开。否则「换令牌」在
			// 已经被人接管的情况下毫无作用——那是这个功能唯一的意义所在
			applyToken(configuredToken);
		}
		revokeRemovedOrigin();
		// 连上却不发 hello 的连接要按时收掉，见 expirePending 的注释
		expirePending();
		// 配置改动的落盘节流（拖滑块时不该每帧写一次整文件）
		ControlService.get().tick();

		WebSocket socket = controller;
		if (socket == null || !socket.isOpen()) {
			return;
		}
		if (controlSession) {
			// 控制会话「不停 VM」不等于「不执行动作、不取画面」：
			// 浏览器发来的 call 要靠 executor.tick 才会跑（否则 60 s 超时），
			// 帧请求与推流靠 StreamPublisher.tick（否则永远等不到图）。
			pushEngineState(socket);
			executor.tick(client, this::reply);
			StreamPublisher.get().tick(client);
			// 快照仍要推：浏览器侧的 reporter 是同步读快照的，没有快照就恒返回空。
			// 频率降到 1/CONTROL_SNAPSHOT_EVERY_TICKS——控制面板不需要 20 Hz，
			// 但「读不到状态」不是省带宽，是功能缺失。
			if (++controlSnapTicks >= CONTROL_SNAPSHOT_EVERY_TICKS) {
				controlSnapTicks = 0;
				pushSnapshot(socket, client);
			}
			return;
		}
		// 先执行动作、再采快照：本 tick 的动作效果要能出现在同一帧快照里，
		// 否则浏览器侧会看到「动作已返回、坐标还没变」，读与写错开一帧
		executor.tick(client, this::reply);
		// 画面取帧放在动作执行之后：本 tick 的动作效果能出现在这一帧里
		StreamPublisher.get().tick(client);
		pushSnapshot(socket, client);
	}

	/**
	 * 推一帧快照；对端消费不过来时跳过。
	 *
	 * <p>先判再采：快照是全量序列化，队列已经积压时连采集都省。
	 * 丢帧不丢状态——下一帧仍带完整状态，这不是增量协议。</p>
	 */
	private void pushSnapshot(WebSocket socket, MinecraftClient client) {
		if (socket instanceof WebSocketImpl impl
				&& impl.outQueue.size() > RemoteProtocol.MAX_PENDING_SNAPSHOTS) {
			return;
		}
		try {
			// 复用缓冲：省掉每 tick 新建 StringWriter 与整串复制（见 snapshotBuffer 注释）
			snapshotBuffer.setLength(0);
			GSON.toJson(snapshotPublisher.capture(client), snapshotBuffer);
			socket.send(snapshotBuffer.toString());
		} catch (RuntimeException e) {
			// 快照异常不得影响游戏：记一次日志，下一 tick 继续
			LOG.warn(TurboLog.TAG + "[remote] 快照推送失败: {}", e.toString());
		}
	}

	/**
	 * 白名单里删掉某个来源后，把已经建立的连接一并断开。
	 *
	 * <p>只撤销、不补授权：新增来源不需要动既有连接（它已经过握手了），但删掉的意思是
	 * 「不再信任」——还留着一条活连接，等于白名单形同虚设。</p>
	 *
	 * <p>不要在这里把 {@code controller} 置空：{@code onClose} 靠「controller == conn」
	 * 判断该不该让内 VM 撤销让位（{@code endRemoteSession}），提前置空会让引擎永远停在
	 * REMOTE。{@code close()} 之后 {@code isOpen()} 即为假，所以不会每 tick 重复触发。</p>
	 */
	private void revokeRemovedOrigin() {
		WebSocket socket = controller;
		if (socket == null || !socket.isOpen()) {
			return;
		}
		if (RemoteProtocol.originAllowed(controllerOrigin, allowedOrigins)) {
			return;
		}
		String shown = controllerOrigin == null || controllerOrigin.isEmpty() ? "null" : controllerOrigin;
		LOG.warn(TurboLog.TAG + "[remote] 来源 {} 已不在白名单，断开当前连接", shown);
		try {
			socket.send("{\"t\":\"" + RemoteProtocol.T_EVICTED + "\"}");
			socket.close(1008, "origin revoked");
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 断开已撤销的来源时出错: {}", e.toString());
		}
	}

	/**
	 * 把游戏事件推给浏览器（§7.5）。
	 *
	 * <p>由 {@code ScriptEngine.fire*} 在各触发点调用——**同一处**同时喂给游戏内帽子与
	 * 远程会话，语义不会分叉。没有控制者时直接丢弃，不排队：事件是「此刻发生」，
	 * 重连后补发一批过期事件只会让脚本乱跑。</p>
	 */
	public void publishEvent(String name, JsonObject data) {
		WebSocket socket = controller;
		if (socket == null || !socket.isOpen()) {
			return;
		}
		JsonObject message = new JsonObject();
		message.addProperty("t", RemoteProtocol.T_EVENT);
		message.addProperty("name", name);
		message.add("data", data == null ? new JsonObject() : data);
		try {
			socket.send(GSON.toJson(message));
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[remote] 事件推送失败：{}", e.toString());
		}
	}

	/**
	 * 结束当前会话但保持监听。
	 *
	 * <p>用在退出世界时：脚本已经停了，会话没有继续的意义；但监听要留着，
	 * 因为玩家可能马上又进世界，扩展侧的重连会自己接上。</p>
	 */
	public void endSession() {
		WebSocket socket = controller;
		controller = null;
		controllerOrigin = null;
		// 会话结束后队列里的请求已无人认领，继续执行只会在新会话里按下旧按键
		executor.clear();
		StreamPublisher.get().stopStream();
		// 会话没了，内 VM 的让位也要撤：否则引擎永远停在 REMOTE，玩家按 F6 也没反应。
		// 控制会话没有让位，这里撤了就会把正在跑的引擎关掉——这正是它必须存在的原因。
		boolean control = controlSession;
		controlSession = false;
		controlSnapTicks = 0;
		lastEngineState = "";
		if (!control) {
			onMainThread(() -> ScriptEngine.get().endRemoteSession());
		}
		if (socket == null) {
			return;
		}
		try {
			if (socket.isOpen()) {
				socket.send("{\"t\":\"" + RemoteProtocol.T_STOPPED + "\"}");
				socket.close(1000, "session ended");
			}
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 结束会话失败: {}", e.toString());
		}
		LOG.info(TurboLog.TAG + "[remote] 会话已结束，继续监听 127.0.0.1:{}", port);
	}

	// 浏览器侧发来的一帧文本（快照请求 / 事件回报）
	private void onText(WebSocket conn, String text) {
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(text);
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 收到非 JSON 文本，已忽略");
			return;
		}
		if (!parsed.isJsonObject()) {
			return;
		}
		JsonObject message = parsed.getAsJsonObject();
		String type = optString(message, "t");

		// 认证之前只放行 hello 与 ping。STOP / CALL / POLL 若提前放行，一个拿着错误
		// 令牌的探测连接就能停掉用户正在跑的脚本——那等于令牌只防了「接管」没防「破坏」。
		if (RemoteProtocol.T_HELLO.equals(type)) {
			handleHello(conn, message);
			return;
		}
		if (RemoteProtocol.T_PING.equals(type)) {
			replyTo(conn, "{\"t\":\"" + RemoteProtocol.T_PONG + "\"}");
			return;
		}
		if (conn != controller) {
			LOG.debug(TurboLog.TAG + "[remote] 未认证连接发来 {}，已忽略", type);
			return;
		}

		switch (type) {
			case RemoteProtocol.T_STOP -> {
				// 浏览器点了红停止：线程在那边清了，游戏侧的动作（按住的键、寻路、待发聊天）
				// 只有这里能收。先回包再收手，扩展侧才不会等
				reply("{\"t\":\"" + RemoteProtocol.T_STOPPED + "\"}");
				// 红停止等于「全部撤回」：已入队但还没执行的按键/移动同样要丢掉
				executor.clear();
				onMainThread(() -> ScriptEngine.get().abortForRemote("浏览器停止全部"));
			}
			case RemoteProtocol.T_CALL -> {
				// 入队后立刻返回，真正执行在主线程的 tick 边界；结果走异步回包
				JsonElement argvElement = message.get("argv");
				JsonArray argv = argvElement != null && argvElement.isJsonArray()
						? argvElement.getAsJsonArray()
						: new JsonArray();
				executor.offer(optString(message, "id"), optString(message, "op"), argv);
			}
			case RemoteProtocol.T_POLL -> executor.offerPoll(optString(message, "id"), optString(message, "key"));
			case RemoteProtocol.T_FRAME -> {
				// 只置一个标志，真正取帧在主线程的 tick 里做：截图必须读 framebuffer，
				// 而上一帧是否已经提交完，只有 tick 边界能确定
				applyWidth(message);
				StreamPublisher.get().request();
			}
			case RemoteProtocol.T_STREAM -> {
				// 宽度对两条路径都生效：用户选一次，拍照与推流用同一个分辨率
				applyWidth(message);
				boolean on = message.has("on") && message.get("on").getAsBoolean();
				if (on) {
					StreamPublisher.get().startStream(intOr(message, "fps", 5));
				} else {
					StreamPublisher.get().stopStream();
				}
			}
			case RemoteProtocol.T_CANCEL -> {
				// 取消是浏览器侧不再等：轮询由它发起，它不再发就自然停了。
				// 这里只回确认，避免扩展侧一直挂着等回包。
				String id = optString(message, "id");
				JsonObject ret = new JsonObject();
				ret.addProperty("t", RemoteProtocol.T_RET);
				ret.addProperty("id", id);
				ret.addProperty("ok", true);
				ret.addProperty("done", true);
				reply(GSON.toJson(ret));
			}
			case RemoteProtocol.T_ENGINE -> {
				// 驱动会话里内 VM 已让位，启停它等于让两份 VM 抢同一份工程
				if (!controlSession) {
					replyMode(RemoteProtocol.T_ENGINE, optString(message, "id"));
					break;
				}
				onMainThread(() -> ControlService.get().handleEngine(message));
			}
			case RemoteProtocol.T_CONFIG -> {
				if (!controlSession) {
					replyMode(RemoteProtocol.T_CONFIG_STATE, optString(message, "id"));
					break;
				}
				onMainThread(() -> ControlService.get().handleConfig(message));
			}
			default -> LOG.debug(TurboLog.TAG + "[remote] 未知消息类型: {}", type);
		}
	}

	private void handleHello(WebSocket conn, JsonObject message) {
		// 暂停受理期直接关，不回 denied：任何回包都在向对方确认「这里有一个服务」
		if (blocked(conn)) {
			LOG.debug(TurboLog.TAG + "[remote] 来源 {} 处于暂停受理期，直接关闭", ipOf(conn));
			conn.close(1008, "blocked");
			return;
		}
		int version;
		try {
			version = message.has("v") ? message.get("v").getAsInt() : 0;
		} catch (RuntimeException e) {
			// 非数字的 v 当作 0：旧扩展可能压根没带这个字段
			version = 0;
		}
		if (version != RemoteProtocol.VERSION) {
			// 版本先于令牌检查：旧扩展一定同时缺 key，报「扩展过旧」才对得上真实原因，
			// 报「密钥错误」会把用户引向一个根本不存在的配置项
			deny(conn, RemoteProtocol.E_VERSION,
					"协议版本 " + version + "，本端需要 " + RemoteProtocol.VERSION);
			return;
		}
		if (!RemoteAuth.matches(optString(message, "key"), activeToken)) {
			deny(conn, RemoteProtocol.E_AUTH, "令牌不匹配或缺失");
			return;
		}
		activate(conn);
		// mode 缺省为 drive：旧扩展不带这个字段，行为必须与升级前完全一致
		boolean control = RemoteProtocol.MODE_CONTROL.equals(optString(message, "mode"));
		controlSession = control;
		// 新会话从零开始计：否则上一会话的余数会决定第一帧快照的时机
		controlSnapTicks = 0;
		lastEngineState = "";

		JsonObject welcome = new JsonObject();
		welcome.addProperty("t", RemoteProtocol.T_WELCOME);
		welcome.addProperty("v", RemoteProtocol.VERSION);
		welcome.addProperty("build", modVersion());
		// 两个名字都读主线程维护的缓存：本方法在 WebSocket I/O 线程上，
		// 直接读 client.world / 配置会与主线程打架（见字段注释）
		welcome.addProperty("instance", cachedInstance);
		welcome.addProperty("world", cachedWorld);
		welcome.addProperty("port", port);
		// 恒定 true：v2 起令牌是必需的，客户端据此决定是否显示密钥输入框
		welcome.addProperty("auth", true);
		welcome.addProperty("pid", ProcessHandle.current().pid());
		welcome.addProperty("tickRate", 20);
		welcome.addProperty("snapshotHz", RemoteProtocol.SNAPSHOT_HZ);
		// 期望的快照 schema 由服务端下发：扩展不再硬编码数字，
		// 以后服务端加字段只需抬这里（否则常量抄两份，必然漂移）
		welcome.addProperty("snapshotSchema", RemoteProtocol.SNAPSHOT_SCHEMA);
		welcome.addProperty("maxPerTick", RemoteProtocol.MAX_CALLS_PER_TICK);
		welcome.addProperty("queue", RemoteProtocol.QUEUE_CAPACITY);
		welcome.addProperty("mode", control ? RemoteProtocol.MODE_CONTROL : RemoteProtocol.MODE_DRIVE);
		welcome.add("opcodes", opcodes());
		welcome.add("hats", hats());
		welcome.add("snapshotKeys", snapshotKeys());
		replyTo(conn, GSON.toJson(welcome));
		LOG.info(TurboLog.TAG + "[remote] 握手完成（{}）", control ? "控制会话" : "驱动会话");
		// 会话建立即让位：本方法跑在 WebSocket I/O 线程上，收尾动作必须回主线程。
		// 控制会话不让位——它存在的意义就是「不下线也能改配置、控启停」。
		if (!control) {
			onMainThread(() -> ScriptEngine.get()
					.suspendForRemote(cachedInstance + " · " + displayHost + ":" + port));
		}
	}

	/**
	 * 拒绝握手并断开。
	 *
	 * <p>用 1008（policy violation）而不是 1000：浏览器控制台会把它显示成策略拒绝，
	 * 与「服务端正常关闭」区分得开，排查时不必猜是端口不通还是被拒。</p>
	 */
	private void deny(WebSocket conn, String code, String reason) {
		recordFailure(conn);
		JsonObject message = new JsonObject();
		message.addProperty("t", RemoteProtocol.T_DENIED);
		message.addProperty("code", code);
		try {
			conn.send(GSON.toJson(message));
			conn.close(1008, code);
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[remote] 拒绝连接时出错: {}", e.toString());
		}
		LOG.warn(TurboLog.TAG + "[remote] 拒绝连接（{}）：{} 来自 {}", code, reason, conn.getRemoteSocketAddress());
	}

	/**
	 * 发送一张画面（裸 JPEG）。
	 *
	 * <p>在编码线程上调用。**画面是可丢弃的低优先级流量**：出站队列已经有积压时直接丢掉
	 * 这一帧——积压意味着对端消费不过来，再排一帧只会把快照推到更后面，而快照是玩家
	 * 实际在用的数据。丢一帧画面没有任何后果，下一张图仍是完整的一幅。</p>
	 */
	public void sendBinary(byte[] data) {
		WebSocket socket = controller;
		if (data == null || data.length == 0) {
			return;
		}
		if (socket == null || !socket.isOpen()) {
			// 没有会话时静默丢弃：取帧可能比断线晚一步
			return;
		}
		if (socket instanceof WebSocketImpl impl && impl.outQueue.size() > MAX_PENDING_FRAMES) {
			LOG.debug(TurboLog.TAG + "[frame] 出站积压 {} 条，丢弃本帧", impl.outQueue.size());
			return;
		}
		try {
			socket.send(data);
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[frame] 发送失败：{}", e.toString());
		}
	}

	/**
	 * 把一条已认证的连接设为当前控制者，并踢掉旧的。
	 *
	 * <p>只在 {@code hello} 通过后调用。抢占用「先发 evicted 再关」而不是直接关：
	 * 旧标签页看到 evicted 才能提示「被其他地方接管」，否则它只会显示「连接断开」
	 * 并自动重连，形成两个标签页互踢的死循环。</p>
	 */
	private void activate(WebSocket conn) {
		WebSocket previous = controller;
		Object origin = conn.getAttachment();
		controller = conn;
		controllerOrigin = origin instanceof String value ? value : null;
		pending = null;
		clearFailures(conn);
		if (previous != null && previous != conn && previous.isOpen()) {
			try {
				previous.send("{\"t\":\"" + RemoteProtocol.T_EVICTED + "\"}");
				previous.close(1000, "evicted");
			} catch (RuntimeException e) {
				LOG.warn(TurboLog.TAG + "[remote] 踢掉旧连接失败: {}", e.toString());
			}
			LOG.info(TurboLog.TAG + "[remote] 新连接接管，旧连接已断开");
		}
	}

	// ---- 认证限速 ----

	/** 一条来源的失败记录。字段都在 {@code synchronized} 块内改。 */
	private static final class AuthFailure {
		int count;
		long blockedUntil;
		long lastSeen;
	}

	private static String ipOf(WebSocket conn) {
		java.net.SocketAddress address = conn.getRemoteSocketAddress();
		if (address instanceof InetSocketAddress inet && inet.getAddress() != null) {
			return inet.getAddress().getHostAddress();
		}
		return String.valueOf(address);
	}

	/** 该来源是否处于暂停受理期。 */
	private boolean blocked(WebSocket conn) {
		AuthFailure failure = authFailures.get(ipOf(conn));
		if (failure == null) {
			return false;
		}
		synchronized (failure) {
			return failure.blockedUntil > System.currentTimeMillis();
		}
	}

	private void recordFailure(WebSocket conn) {
		String ip = ipOf(conn);
		long now = System.currentTimeMillis();
		AuthFailure failure = authFailures.computeIfAbsent(ip, key -> new AuthFailure());
		synchronized (failure) {
			failure.count++;
			failure.lastSeen = now;
			if (failure.count >= MAX_AUTH_FAILURES && failure.blockedUntil <= now) {
				failure.blockedUntil = now + AUTH_BLOCK_MS;
				LOG.warn(TurboLog.TAG + "[remote] 来源 {} 连续 {} 次认证失败，暂停受理 {} 秒",
						ip, failure.count, AUTH_BLOCK_MS / 1000);
			}
		}
		// 公网扫描会给每个来源留一条记录：超过上限就清掉过期的，仍超就整表清空。
		// 整表清空的代价是攻击者能重置自己的计数，但那要先制造 128 个不同源地址
		if (authFailures.size() > 128) {
			authFailures.entrySet().removeIf(entry -> {
				synchronized (entry.getValue()) {
					return now - entry.getValue().lastSeen > AUTH_BLOCK_MS;
				}
			});
			if (authFailures.size() > 128) {
				authFailures.clear();
			}
		}
	}

	private void clearFailures(WebSocket conn) {
		authFailures.remove(ipOf(conn));
	}

	/**
	 * 关掉「连上但不发 hello」的连接。
	 *
	 * <p>由 {@link #tick} 每帧调一次：Java-WebSocket 没有「握手后定时器」这种钩子，
	 * 而这条超时又必须有，否则待认证槽位可以被无限期占住。</p>
	 */
	private void expirePending() {
		WebSocket conn = pending;
		if (conn == null) {
			return;
		}
		if (System.currentTimeMillis() - pendingSince <= HELLO_TIMEOUT_MS) {
			return;
		}
		pending = null;
		try {
			conn.close(1008, "hello timeout");
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[remote] 关闭超时待认证连接失败: {}", e.toString());
		}
		LOG.info(TurboLog.TAG + "[remote] 连接 {} 秒内未完成认证，已关闭", HELLO_TIMEOUT_MS / 1000);
	}

	/** 把手上的活丢回客户端主线程；已经在线程上就直接执行。 */
	private static void onMainThread(Runnable task) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null) {
			return;
		}
		if (client.isOnThread()) {
			task.run();
			return;
		}
		client.execute(task);
	}

	/** 版本 / opcode 自检用的清单：与扩展产物比对，不一致时两侧同时提示。 */
	private static JsonArray opcodes() {
		JsonArray array = new JsonArray();
		for (String opcode : Sb3Mapping.extensionOpcodes()) {
			array.add(opcode);
		}
		return array;
	}

	/**
	 * 事件到帽子的映射表（§7.5）。
	 *
	 * <p>放在服务端而不是扩展里：这张表是唯一会随需求漂移的知识，下发之后客户端
	 * 只需实现三种通用匹配器，改语义不必重新发布扩展产物。</p>
	 */
	private static JsonArray hats() {
		JsonArray array = new JsonArray();
		array.add(hat("damage", "turbomc_whenDamaged", null, null, false));
		array.add(hat("death", "turbomc_whenDeath", null, null, false));
		array.add(hat("screen_open", "turbomc_whenScreenOpen", "field:SCREEN", null, true));
		array.add(hat("key", "event_whenkeypressed", "field:KEY_OPTION", null, false));
		array.add(hat("chat", "turbomc_whenChat", "input:MATCH", "contains", false));
		return array;
	}

	/**
	 * 各快照的键清单，随握手下发。
	 *
	 * <p>「快照字段」是同步 reporter，客户端必须能立刻答出来；把清单放进握手，
	 * 就不用扩展里再抄一份。表由 {@link Snapshots#keyTable()} 从唯一清单生成——
	 * 以前在这里手写，本版新增 {@code scoreboard} 时漏了，远程下积木恒返回 {@code []}。</p>
	 */
	private static JsonObject snapshotKeys() {
		return Snapshots.keyTable();
	}

	private static JsonObject hat(String event, String opcode, String match, String kind, boolean alsoAny) {
		JsonObject entry = new JsonObject();
		entry.addProperty("ev", event);
		entry.addProperty("op", opcode);
		if (match != null) {
			entry.addProperty("match", match);
		}
		if (kind != null) {
			entry.addProperty("contains", true);
		}
		if (alsoAny) {
			entry.addProperty("alsoAny", true);
		}
		return entry;
	}

	private static String modVersion() {
		return FabricLoader.getInstance().getModContainer("turbomc")
				.map(container -> container.getMetadata().getVersion().getFriendlyString())
				.orElse("dev");
	}

	private String instanceName() {
		String configured = TurboMCConfig.get().remoteInstanceName();
		if (!configured.isEmpty()) {
			return configured;
		}
		// gameDir 的目录名：多开时通常是不同实例目录，足够区分
		return FabricLoader.getInstance().getGameDir().getFileName() == null
				? "minecraft"
				: FabricLoader.getInstance().getGameDir().getFileName().toString();
	}

	private static String currentWorld() {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.world == null) {
			return "";
		}
		return client.world.getRegistryKey().getValue().toString();
	}

	private void reply(String text) {
		replyTo(controller, text);
	}

	/**
	 * 供 {@link ControlService} 回包。
	 *
	 * <p>主线程调用；没有控制者时静默丢弃——控制会话可能在被操作的同时断开，
	 * 那时回包已经没有意义，也不该报错刷日志。</p>
	 */
	public void sendRaw(String text) {
		reply(text);
	}

	/**
	 * 只在状态变化时推一帧引擎状态。
	 *
	 * <p>每 tick 都推会让面板的按钮跟着刷新、输入框里的光标被打断；而状态本身一秒钟
	 * 也变不了几次。用整段 JSON 当指纹：字段少，比较成本可忽略。</p>
	 */
	private void pushEngineState(WebSocket socket) {
		JsonObject state = ControlService.engineState();
		String fingerprint = state.toString();
		if (fingerprint.equals(lastEngineState)) {
			return;
		}
		lastEngineState = fingerprint;
		JsonObject message = new JsonObject();
		message.addProperty("t", RemoteProtocol.T_ENGINE_STATE);
		message.add("state", state);
		try {
			socket.send(GSON.toJson(message));
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[remote] 引擎状态推送失败：{}", e.toString());
		}
	}

	/** 当前会话模式不支持该操作时的统一应答。 */
	private void replyMode(String type, String id) {
		JsonObject ret = new JsonObject();
		ret.addProperty("t", type);
		if (id != null && !id.isEmpty()) {
			ret.addProperty("id", id);
		}
		ret.addProperty("ok", false);
		ret.addProperty("code", RemoteProtocol.E_MODE);
		ret.addProperty("error", "该操作只在控制会话（mode=control）中可用");
		reply(GSON.toJson(ret));
	}

	/** 发往指定连接：认证阶段的应答不能走 {@code controller}（那时还没接管）。 */
	private void replyTo(WebSocket socket, String text) {
		if (socket == null || !socket.isOpen()) {
			return;
		}
		try {
			socket.send(text);
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[remote] 发送失败: {}", e.toString());
		}
	}

	private static String optString(JsonObject object, String key) {
		JsonElement element = object.get(key);
		return element == null || element.isJsonNull() ? "" : element.getAsString();
	}

	/** 读一个整数参数；缺失或类型不对时回退，不抛异常（协议来自非可信输入）。 */
	private static int intOr(JsonObject object, String key, int fallback) {
		JsonElement element = object.get(key);
		if (element == null || element.isJsonNull()) {
			return fallback;
		}
		try {
			return element.getAsInt();
		} catch (RuntimeException e) {
			return fallback;
		}
	}

	/** 应用消息里带的输出宽度；没带就保持上一次的值。 */
	private void applyWidth(JsonObject message) {
		if (message.has("width")) {
			StreamPublisher.get().setTargetWidth(intOr(message, "width", 960));
		}
	}

	/** 单连接的服务端；每次换端口都会新建一个实例。 */
	private final class Server extends WebSocketServer {
		private final CountDownLatch startLatch;
		private final AtomicBoolean startOk;

		private Server(InetSocketAddress address, CountDownLatch startLatch, AtomicBoolean startOk) {
			// 入站帧上限必须显式给：Draft_6455 默认 maxFrameSize = Integer.MAX_VALUE，
			// 等于不设限，任何能过白名单的本地进程发一个超大帧就能把堆顶爆。
			// 该上限只作用于解码（入站），不影响出站的全量快照。
			super(address, List.of(new Draft_6455(
					Collections.emptyList(), RemoteProtocol.MAX_INBOUND_FRAME_BYTES)));
			this.startLatch = startLatch;
			this.startOk = startOk;
			// 探活交给 Java-WebSocket 内置的 connection-lost 机制：服务端发 WS ping、浏览器
			// 自动回 pong，超时窗口见 HEARTBEAT_TIMEOUT_MS（3 秒）。浏览器无法主动发 ping
			// 帧，所以不走「客户端定时 ping」那条路；快照每 tick 都出数据，断线一目了然。
			setConnectionLostTimeout((int) (RemoteProtocol.HEARTBEAT_TIMEOUT_MS / 1000));
		}

		@Override
		public void onStart() {
			startOk.set(true);
			startLatch.countDown();
		}

		@Override
		public void onError(WebSocket conn, Exception ex) {
			// 启动阶段的错误要唤醒等待者，否则 start() 会一直等满超时
			startLatch.countDown();
			LOG.warn(TurboLog.TAG + "[remote] 服务端异常: {}", ex.toString());
		}

		@Override
		public ServerHandshakeBuilder onWebsocketHandshakeReceivedAsServer(
				WebSocket conn, Draft draft, ClientHandshake request) throws InvalidDataException {
			String origin = request.getFieldValue("origin");
			// 读主线程维护的快照而不是配置本体：模组菜单里改完，这里下一次握手就用新的
			if (!RemoteProtocol.originAllowed(origin, allowedOrigins)) {
				LOG.warn(TurboLog.TAG + "[remote] 拒绝握手：Origin 不在白名单（{}）", origin == null ? "null" : origin);
				throw new InvalidDataException(1008, "origin not allowed");
			}
			return super.onWebsocketHandshakeReceivedAsServer(conn, draft, request);
		}

		@Override
		public void onOpen(WebSocket conn, ClientHandshake handshake) {
			// 认证前不接管 controller（见 pending 字段注释）。Origin 顺手存进 attachment：
			// onMessage 阶段拿不到 ClientHandshake，而「来源被移除后断开」需要它
			conn.setAttachment(handshake == null ? null : handshake.getFieldValue("origin"));
			WebSocket stale = pending;
			pending = conn;
			pendingSince = System.currentTimeMillis();
			if (stale != null && stale != conn && stale.isOpen()) {
				// 同一时刻只留一条待认证连接：多余的那条一直不发 hello 会白占一个连接槽
				try {
					stale.close(1008, "superseded");
				} catch (RuntimeException e) {
					LOG.debug(TurboLog.TAG + "[remote] 关闭上一个待认证连接失败: {}", e.toString());
				}
			}
			LOG.info(TurboLog.TAG + "[remote] 已连接（待认证）：{}", conn.getRemoteSocketAddress());
		}

		@Override
		public void onClose(WebSocket conn, int code, String reason, boolean remote) {
			if (pending == conn) {
				pending = null;
			}
			if (controller == conn) {
				controller = null;
				controllerOrigin = null;
				// 断线前积压的请求不能带到下一次连接：与 stop / endSession / T_STOP 同口径。
				// 只清当前控制者——新连接接管时旧连接的 onClose 也会进来，那时 controller 已换人。
				// **整块都要跳过，包括下面的 controlSession 读取与清零**：否则抢占后旧连接的回调
				// 会把新会话刚声明的 control 抹成 drive，随后 endRemoteSession 直接把引擎关掉。
				executor.clear();
				// 没人接收时继续截图只是空转
				StreamPublisher.get().stopStream();
				// 断线同样要让位撤销：否则 HUD 一直写「远程调试中」，而浏览器已经走了。
				// 控制会话不同——它从未让位，撤销等于把引擎关掉。
				boolean control = controlSession;
				controlSession = false;
				controlSnapTicks = 0;
				lastEngineState = "";
				if (!control) {
					onMainThread(() -> ScriptEngine.get().endRemoteSession());
				}
			}
			LOG.info(TurboLog.TAG + "[remote] 连接关闭（code={}, reason={}）", code, reason);
		}

		@Override
		public void onMessage(WebSocket conn, String message) {
			onText(conn, message);
		}
	}
}
