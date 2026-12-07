package xyz.turbomc.client.script.remote;

import java.util.List;

/**
 * 远程桥的协议常量与 Origin 校验。
 *
 * <p>协议细节见 {@code docs/ARCHITECTURE.md} §7.2。这里只放不依赖运行时状态的纯常量与
 * 纯函数，便于单独测试：{@link #originAllowed} 是唯一有分支逻辑的部分。</p>
 */
public final class RemoteProtocol {
	/**
	 * 协议版本。字段或语义不兼容时递增。
	 *
	 * <p>2：{@code hello} 必须带 {@code key}，无令牌一律拒绝。这是<b>语义不兼容</b>的改动
	 * ——旧扩展不带 {@code key}，连回环也会被拒，所以服务端要能回 {@code version} 错误，
	 * 否则用户只会看到「密钥填错了」，而真正的原因是扩展产物没更新。</p>
	 */
	public static final int VERSION = 2;

	/** 自动分配端口的起点。 */
	public static final int BASE_PORT = 35671;
	/** 自动分配时最多向后试几个端口。 */
	public static final int MAX_PORT_TRIES = 32;

	/** 快照频率：每 tick 一帧，与游戏 20 tps 对齐，同时充当浏览器侧的时钟。 */
	public static final int SNAPSHOT_HZ = 20;
	/**
	 * 快照字段版本。**加/改字段必须 +1**，扩展侧会拿它比对。
	 *
	 * <p>比的是「客户端与扩展是否同一代」：字段只增不减，所以旧客户端缺字段时不会报错，
	 * 只会让积木恒为假/为空——那种症状与「积木坏了」无法区分。有了版本号，
	 * 面板上直接写「客户端旧」，不用再靠猜。</p>
	 *
	 * <p>7：新增顶层 {@code gui}（界面控件树）。控件读数在浏览器侧是同步求值，
	 * 只能来自快照——见 {@code SnapshotPublisher} 的类注释。</p>
	 *
	 * <p>8：新增顶层 {@code scoreboard}（侧边记分板标题与行文本）。</p>
	 */
	public static final int SNAPSHOT_SCHEMA = 8;
	/** 单 tick 最多执行多少个远程请求。 */
	public static final int MAX_CALLS_PER_TICK = 64;
	/** 请求队列容量；满了丢最旧的并回错误。 */
	public static final int QUEUE_CAPACITY = 1024;

	/**
	 * 单个入站帧的最大字节数。
	 *
	 * <p>Java-WebSocket 1.6.0 的 {@code Draft_6455} 默认 {@code maxFrameSize} 是
	 * {@code Integer.MAX_VALUE}，等于不设限：任何能过 Origin 白名单的本地进程发一个超大帧
	 * 就能把堆顶爆。协议里最大的入站帧是带长文本的调用，1 MB 已有两个数量级余量。</p>
	 *
	 * <p>注意该上限只作用于<b>入站</b>（解码路径 {@code translateSingleFrame*}），
	 * 全量快照的出站帧不受影响。</p>
	 */
	public static final int MAX_INBOUND_FRAME_BYTES = 1 << 20;

	/**
	 * 出站队列积压多少帧就丢掉当帧快照。
	 *
	 * <p>64 帧约等于 3 秒的积压：到这个量级说明对端已经消费不过来（断点、标签页被节流、
	 * 长时间 GC），继续排队只会把字节堆在主进程堆里。快照是全量的，丢一帧不丢状态。</p>
	 */
	public static final int MAX_PENDING_SNAPSHOTS = 64;

	/** 心跳超时；超过这个时间没有任何消息即视为断线。 */
	public static final long HEARTBEAT_TIMEOUT_MS = 3000L;

	// ---- 消息类型（{@code t} 字段的取值） ----

	public static final String T_HELLO = "hello";
	public static final String T_WELCOME = "welcome";
	public static final String T_CALL = "call";
	public static final String T_RET = "ret";
	public static final String T_POLL = "poll";
	public static final String T_CANCEL = "cancel";
	public static final String T_STOP = "stop";
	public static final String T_STOPPED = "stopped";
	/**
	 * 请求一张画面快照。
	 *
	 * <p>请求走文本、应答走<b>二进制裸 JPEG</b>（无帧头）：只有这一种二进制消息，
	 * 浏览器靠 {@code MessageEvent.data} 的类型就能区分，宽高由图片本身携带。</p>
	 */
	public static final String T_FRAME = "frame";

	/**
	 * 连续推流的开关与帧率。
	 *
	 * <p>与 {@link #T_FRAME} 分开：`frame` 是「要一张」，`stream` 是「一直发」。
	 * 前者不受帧率节流，后者按 {@code fps} 补帧。</p>
	 */
	public static final String T_STREAM = "stream";

	/**
	 * 连续推流的帧率上限。
	 *
	 * <p>不是「能跑多快」，而是「960×540 @ q0.6 每帧 45–80 KB，再高就没有网络能承受」。
	 * 5 fps 约 1.8–3.2 Mbps，10 fps 约 3.6–6.4 Mbps；隧道场景下 10 已经吃紧。</p>
	 */
	public static final int MAX_STREAM_FPS = 10;
	public static final String T_SNAP = "snap";
	public static final String T_EVENT = "event";
	public static final String T_PING = "ping";
	public static final String T_PONG = "pong";
	public static final String T_EVICTED = "evicted";

	/**
	 * 握手被拒（认证或版本不符）。
	 *
	 * <p>与 {@link #T_EVICTED} 分开：evicted 是「另一处接管了，你可能想切回去」，
	 * denied 是「你根本没被授权」。混成一个消息时，前端只能显示一句含糊的「连接失败」。</p>
	 */
	public static final String T_DENIED = "denied";

	// ---- 控制会话（v2 内新增，向后兼容：旧扩展不发 mode 即按 drive 处理） ----

	/**
	 * {@code hello.mode} 的取值。
	 *
	 * <p>{@code drive}：浏览器侧是主 VM，内 VM 让位——现有的调试形态。</p>
	 * <p>{@code control}：只改配置、控制启停，内 VM 继续跑。无头部署靠它，因为面板是
	 * 唯一能操作的地方，而「连上就停引擎」会让改个配置等于停脚本。</p>
	 */
	public static final String MODE_DRIVE = "drive";
	public static final String MODE_CONTROL = "control";

	/**
	 * 引擎控制：{@code {"t":"engine","op":"start|stop|reload|status","id":"..."}}。
	 *
	 * <p>刻意不复用 {@link #T_STOP}：那个是「停止全部」（清远程线程、收按键与寻路），
	 * 与停启引擎不是同一件事，混用会让前端分不清「脚本停了」和「引擎关了」。</p>
	 */
	public static final String T_ENGINE = "engine";
	/** 引擎状态回推：{@code {"t":"engine_state","status":"RUNNING","pack":"...","scripts":12}}。 */
	public static final String T_ENGINE_STATE = "engine_state";
	/** 配置读写：{@code {"t":"config","op":"get|set","name":"...","value":...}}。 */
	public static final String T_CONFIG = "config";
	/** 配置回执 / 全量快照。 */
	public static final String T_CONFIG_STATE = "config_state";

	// ---- 错误码（{@code code} 字段的取值） ----

	public static final String E_UNMAPPED = "unmapped";
	public static final String E_RATE = "rate";
	public static final String E_NOTFOUND = "notfound";
	public static final String E_INTERNAL = "internal";
	/** 令牌缺失或错误。前端应提示「检查密钥」。 */
	public static final String E_AUTH = "auth";
	/** 协议版本不符。前端应提示「扩展过旧，请更新」。 */
	public static final String E_VERSION = "version";
	/** 当前会话模式不支持该操作（例如 drive 会话里启停引擎）。 */
	public static final String E_MODE = "mode";
	/** 字段不在白名单内。 */
	public static final String E_FIELD = "field";
	/** 值类型或范围不合法。 */
	public static final String E_VALUE = "value";

	private RemoteProtocol() {
	}

	/**
	 * Origin 是否在白名单内。
	 *
	 * <p>规则只有两种形态，刻意保持简单：</p>
	 * <ul>
	 *   <li><b>精确匹配</b>：{@code https://turbowarp.org}、{@code tw-editor://.}、{@code null}。</li>
	 *   <li><b>端口通配</b>：以 {@code :*} 结尾，去掉 {@code *} 后按前缀匹配，
	 *       例如 {@code http://localhost:*} 放行 {@code http://localhost:8080}。</li>
	 * </ul>
	 *
	 * <p>{@code Origin} 缺失时按字面量 {@code "null"} 处理——这是 {@code file://} 页面和
	 * TurboWarp Desktop 的实际情况（实测见 ARCHITECTURE.md §7.9），
	 * 白名单里必须显式写出 {@code "null"} 才会放行，不是"缺失即放行"。</p>
	 *
	 * <p><b>默认值里刻意没有 {@code "null"}</b>：它只对应「下载到本地、用浏览器直接打开」的
	 * HTML，正是最容易被顺手点开的那一类。TurboWarp Desktop 走 {@code tw-editor://.}，
	 * 自建站走 {@code http(s)://域名}，都不需要它。要从本地文件打开时，
	 * 在模组菜单的「允许的来源」里自己加一行。</p>
	 */
	public static boolean originAllowed(String origin, List<String> patterns) {
		if (patterns == null || patterns.isEmpty()) {
			return false;
		}
		String value = origin == null ? "null" : origin;
		for (String pattern : patterns) {
			if (pattern == null || pattern.isBlank()) {
				continue;
			}
			String rule = pattern.trim();
			if (rule.endsWith(":*")) {
				// "http://localhost:*" → 前缀 "http://localhost:"；
				// 保留冒号是刻意的：这样 http://localhost.example.com 不会被误放行。
				// scheme/host 按 RFC 大小写不敏感，匹配口径必须与下面的精确分支一致，
				// 否则写 HTTP://localhost:* 不放行、写 HTTP://localhost:3000 却放行
				String prefix = rule.substring(0, rule.length() - 1);
				if (value.regionMatches(true, 0, prefix, 0, prefix.length())) {
					return true;
				}
				continue;
			}
			if (rule.equalsIgnoreCase(value)) {
				return true;
			}
		}
		return false;
	}
}
