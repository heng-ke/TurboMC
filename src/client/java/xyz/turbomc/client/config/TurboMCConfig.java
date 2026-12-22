package xyz.turbomc.client.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.annotations.SerializedName;
import net.fabricmc.loader.api.FabricLoader;
import xyz.turbomc.TurboMC;
import xyz.turbomc.client.script.ai.AiService;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import xyz.turbomc.TurboLog;

/**
 * 客户端配置数据与持久化。
 *
 * <p>该类刻意不引用 Cloth Config / Mod Menu 的任何类型，保证在未安装这两个模组时
 * 依然可以被加载，从而让自动化核心功能在零前置依赖的情况下运行。</p>
 */
public final class TurboMCConfig {
	private static final Gson GSON = new GsonBuilder()
			.setPrettyPrinting()
			.disableHtmlEscaping()
			.create();

	private static final Path PATH = FabricLoader.getInstance()
			.getConfigDir()
			.resolve("turbomc.json");

	/** 默认黑名单：聊天/命令/截图/全屏/暂停/进度/社交（按下会抢焦点或触发游戏外行为）。必须保留在 instance 之前，否则静态初始化顺序会读到 null。 */
	public static final List<String> DEFAULT_BLOCKED_KEYS =
			List.of("t", "slash", "f2", "f11", "escape", "l", "p");

	private static TurboMCConfig instance = new TurboMCConfig();

	// 常规
	public boolean masterEnabled = true;

	/** HUD 左上角相对屏幕「可放置区域」的水平百分比，0–100。 */
	public double hudOffsetX;

	/** 垂直百分比，语义同 {@link #hudOffsetX}。 */
	public double hudOffsetY;

	// 脚本引擎
	/**
	 * 脚本引擎总开关，由 F6 翻转。
	 *
	 * <p><b>这是持久值，不是会话值</b>：为 {@code true} 时，进入世界的第一帧
	 * {@code ScriptEngine.tick()} 就会 {@code start()} + {@code greenFlag()}，与玩家是否
	 * 按过 F6 无关。是否在退出世界时复位见 {@link #disableEngineOnExit}。</p>
	 */
	public boolean scriptEngineEnabled = false;

	/** 退出世界时自动关闭脚本引擎；null 按「开」处理（包装类型避免旧配置被 Gson 静默置 false）。 */
	public Boolean disableEngineOnExit = true;

	/**
	 * VM 每 tick 的脚本时间预算（毫秒）。
	 *
	 * <p>scratch-vm 按 {@code 0.75 × 该值} 分配执行时间，默认 4 ms 约等于 20 tps
	 * 的 50 ms 预算的 7%。调大跑得更快但会挤占渲染时间。</p>
	 */
	public int scratchVmBudgetMs = 4;
	/**
	 * HUD 列表监视器最多显示几项。
	 *
	 * <p>整张列表刷在屏幕上会挡住画面，超出部分只显示总数。</p>
	 */
	public int monitorListItems = 5;

	/**
	 * 热重载：{@code imports/} 里的 sb3 一有变化就自动同步，启用中的包再自动重启。
	 *
	 * <p>把「导出 → 放进 imports → 点导入 → 按 F6」压成一次 Ctrl+S。
	 * 默认开；关掉后仍走手动「导入」。{@code null} 按开处理，与默认值一致。</p>
	 */
	public Boolean autoReload = true;

	/** 热重载的检查间隔（毫秒）。越界由 {@link #reloadIntervalMsValue()} 钳到 500–30000。 */
	public int reloadIntervalMs = 2000;

	/**
	 * 平时（不连远程时）窗口失焦也不暂停单人世界，默认开。
	 *
	 * <p>防止切到浏览器或编辑器时单人世界被冻住。只在「失焦 + 因失焦弹出的暂停界面」这一组合下
	 * 自动关掉菜单，玩家自己按 ESC 的暂停不受影响；远程会话期间无论这项开不开都会临时压住失焦暂停
	 * （见 {@code TurboMCClient}）。</p>
	 */
	public Boolean keepRunningWhenUnfocused = true;

	/**
	 * HUD 上同时显示几句「说 / 思考」气泡（1～6）。空值按 3 处理。
	 *
	 * <p>气泡是叠在画面上的，条数越多挡得越多。超出这个数的气泡不逐个画，
	 * 但也不会静默消失——HUD 会补一行「…还有 N 条」（见 {@code ScriptHudElement}），
	 * 否则四五个角色同时说话时，玩家会以为某个角色根本没说话。</p>
	 */
	public Integer hudMaxBubbles = 3;

	/**
	 * 气泡显示条数的有效值。
	 *
	 * <p>名字不带 {@code max} 前缀是为了和字段 {@link #hudMaxBubbles} 区分开：
	 * 这里返回的是钳制后的值，直接给渲染用。</p>
	 */
	public int hudBubbleLimit() {
		Integer value = hudMaxBubbles;
		return value == null ? 3 : Math.max(1, Math.min(6, value));
	}

	/**
	 * 每句「说 / 思考」气泡停留多久（毫秒，1～15 秒）。空值按 5000 处理。
	 *
	 * <p>需要看住的提示（坐标、状态播报）常常超过 5 秒，而短循环脚本又嫌它占画面，
	 * 因此做成可配；默认 5 秒。</p>
	 */
	public Integer hudBubbleHoldMs = 5000;

	/** 气泡停留时长的有效值：钳到 1～15 秒，避免配成 0 时一句话都看不见。 */
	public int hudBubbleHoldMsValue() {
		Integer value = hudBubbleHoldMs;
		return value == null ? 5000 : Math.max(1000, Math.min(15_000, value));
	}

	/**
	 * 同屏最多保留多少个画框（16～512）。空值按 128 处理。
	 *
	 * <p>128 是「绘制开销可忽略」的经验值（1536 条线段）。脚本遍历大片矿点时容易触顶，
	 * 触顶后最早的框被挤掉；上限可配，画得多的作者不必改源码。</p>
	 */
	public Integer frameMaxBoxes = 128;

	/** 画框上限的有效值：钳到 16～512，避免配成 0 时一个框都画不出。 */
	public int frameLimit() {
		Integer value = frameMaxBoxes;
		return value == null ? 128 : Math.max(16, Math.min(512, value));
	}

	/** 画框线宽（屏幕像素 1–10，空值按 2）：MC 1.21.11 线框着色器按 LineWidth 在屏幕空间展开，与相机距离无关；积木「粗细」按次覆盖。 */
	public Integer frameLineWidth = 2;

	/** 画框线宽的有效值：钳到 1～10 像素；超过 8 像素后相邻棱会开始互相压盖。 */
	public int frameWidth() {
		Integer value = frameLineWidth;
		return value == null ? 2 : Math.max(1, Math.min(10, value));
	}

	/** 热重载开关的有效值（空值按开）。 */
	public boolean shouldAutoReload() {
		return autoReload == null || autoReload;
	}

	/** 聊天最小间隔的有效值（tick），钳到 1–20；面板与发送侧共用这一份钳制。 */
	public int chatIntervalTicksValue() {
		Integer value = chatIntervalTicks;
		return value == null ? 3 : Math.max(1, Math.min(20, value));
	}

	/** 单条聊天最多切几段，钳到 1–16；面板与发送侧共用这一份钳制。 */
	public int chatMaxSegmentsValue() {
		Integer value = chatMaxSegments;
		return value == null ? 8 : Math.max(1, Math.min(16, value));
	}

	/** 失焦不暂停开关的有效值（空值按开，与默认值一致）。 */
	public boolean shouldKeepRunningWhenUnfocused() {
		return keepRunningWhenUnfocused == null || keepRunningWhenUnfocused;
	}

	/** 热重载间隔的有效值：钳到 0.5–30 秒，避免配成 0 时每 tick 扫目录。 */
	public int reloadIntervalMsValue() {
		return Math.max(500, Math.min(30_000, reloadIntervalMs));
	}

	// 远程开发桥（dev 段）

	/** 是否监听远程桥。默认关。 */
	public boolean remoteEnabled() {
		return dev != null && Boolean.TRUE.equals(dev.enabled);
	}

	/**
	 * 端口：{@code 0} 表示自动；其余钳到 1–65535。
	 *
	 * <p>越界值不静默改成 0——那会让「我填了 70000」变成"自动分配"，
	 * 用户从 HUD 看到一个陌生端口会以为配置没生效。</p>
	 */
	public int remotePort() {
		Integer value = dev == null ? null : dev.port;
		if (value == null || value == 0) {
			return 0;
		}
		return Math.max(1, Math.min(65535, value));
	}

	/** 实例名；空则返回空串，由调用方回退到 gameDir 目录名。 */
	public String remoteInstanceName() {
		String value = dev == null ? null : dev.instanceName;
		return value == null ? "" : value.trim();
	}

	/**
	 * 监听地址原文；空或非法由调用方回退到回环。
	 *
	 * <p>校验刻意不放在这里：合法字面量的判断在 {@code RemoteAuth}，配置类保持「零依赖、
	 * 可脱离运行时加载」的定位（见类注释）。</p>
	 */
	public String remoteBindAddress() {
		String value = dev == null ? null : dev.bindAddress;
		return value == null ? "" : value.trim();
	}

	/** 连接令牌；空表示尚未生成。生成策略在 {@code RemoteBridge}，配置只负责存。 */
	public String remoteToken() {
		String value = dev == null ? null : dev.token;
		return value == null ? "" : value.trim();
	}

	/**
	 * 写入令牌并立即落盘。
	 *
	 * <p>必须立刻写：令牌在下次启动时若不在文件里，会被当成「尚未生成」再生成一份，
	 * 用户的扩展侧就会莫名其妙地认证失败。</p>
	 */
	public void setRemoteToken(String token) {
		if (dev == null) {
			dev = new Dev();
		}
		dev.token = token == null ? "" : token.trim();
		save();
	}

	/** 生效的 Origin 白名单（必须返回快照）：握手在 WebSocket I/O 线程遍历，避免与主线程改动并发修改。 */
	public List<String> remoteAllowedOrigins() {
		List<String> configured = dev == null ? null : dev.allowedOrigins;
		if (configured == null || configured.isEmpty()) {
			return DEFAULT_DEV_ORIGINS;
		}
		// 手改 json 写成 [null] 会让 List.copyOf 每 tick 抛 NPE：先滤掉空项
		return configured.stream()
				.filter(origin -> origin != null && !origin.isBlank())
				.map(String::trim)
				.toList();
	}

	/**
	 * 连续发送聊天的间隔（tick，20 tick = 1 秒）。
	 *
	 * <p>超长回复会被切成多段逐条发出，段与段之间就是这个间隔。默认 3 tick ≈ 150 ms
	 * （约 6.7 条/秒）。**不要轻易改成 1**：原版 1.19+ 的 {@code ChatSpamTracker}
	 * 每秒上限是 20 条，每 tick 一条正好贴着红线，服务端会判定刷屏并断开。</p>
	 */
	public Integer chatIntervalTicks = 3;

	/**
	 * 单次「在聊天栏说」最多切成几段。
	 *
	 * <p>每段上限 256 字符 / 768 字节，8 段约等于 2000 字。超出部分不再发送，
	 * 末段以省略号结尾。调大只会让一次输出持续更久，触发反刷屏插件的风险也随之上升。</p>
	 */
	public Integer chatMaxSegments = 8;

	/** 把服务端 system 消息（代理服包装的玩家聊天）也当作聊天来源，默认开；关掉后这类服务器上「当聊天包含」不触发。 */
	public boolean chatFromServerMessages = true;

	/** 服务端消息通道上，关键词为空/复合表达式时是否也触发，默认开；代价是插件广告、进出消息也会拉起脚本。 */
	public boolean chatServerAnyMatch = true;
	/**
	 * 死亡后自动重生（不需要写脚本）。
	 *
	 * <p>只发一次重生请求，不做「复活后自动回到死亡点」之类的额外动作——
	 * 那需要传送，属于脚本该做的事。</p>
	 */
	public boolean autoRespawn = false;
	/** 列表行标签是否允许按 Text/String 字段类型反射兜底，默认关（可能取到无关字段，仅让「按名字选行」更便利）。 */
	public boolean guiReflectLabels = false;
	/**
	 * 等待时长是否按「秒」显示（关掉则显示 tick）。
	 *
	 * <p>用包装类型而不是 {@code boolean}：旧配置文件里没有这个字段时 Gson 会留 {@code null}，
	 * 而 {@code showWaitInSeconds()} 把 {@code null} 当作「开」——保持默认显示秒。
	 * 用原始类型则会静默变成 {@code false}，老用户升级后显示方式莫名其妙地变了。</p>
	 */
	public Boolean waitInSeconds = true;

	/** 「走向」执行时是否把路线画到世界里。 */
	public boolean showPath = true;

	/** 是否在 HUD 显示寻路状态（目标、剩余距离、节点进度、规划耗时）。 */
	public boolean showPathHud = true;

	/**
	 * 是否在 HUD 显示动作调用统计（上一 tick 的动作数、峰值及其来源）。
	 *
	 * <p>默认关闭：这一行是诊断用的，不是常驻信息，默认开着会让 HUD 在每次跑脚本时多一行。
	 * 用原始类型而不是包装类型——旧配置文件里没有这个字段时 Gson 留 {@code false}，
	 * 正好等于「不显示」，老用户升级后 HUD 外观不变。</p>
	 */
	public boolean showActionStats = false;

	/**
	 * 「走向」的精度与搜索参数。
	 *
	 * <p>字段全用包装类型：缺字段与「配成 0」必须能区分。读取走下面的系列 getter
	 * （缺字段回退默认值并钳制）。</p>
	 */
	public Pathing pathing = new Pathing();

	/**
	 * 脚本禁止按下的键。为空列表表示不拦截任何键（不建议）。
	 */
	public List<String> blockedKeys = new ArrayList<>(DEFAULT_BLOCKED_KEYS);

	/**
	 * 脚本允许按下的键。**空表示不限制**（除黑名单外全部放行）。
	 */
	public List<String> allowedKeys;

	/** 按键黑白名单的归一化缓存（transient 派生数据）：每次按键都会查询，配置改动后必须调 {@link #invalidateKeyCaches()}。 */
	private transient volatile Set<String> cachedBlockedKeys;
	private transient volatile Set<String> cachedAllowedKeys;

	/**
	 * 大模型对话配置。段内字段用包装类型，读取走 {@link #aiSettings()} 等 getter。
	 */
	public Ai ai = new Ai();

	/**
	 * 配置段 {@code dev}：远程开发桥（见 {@code script/remote}）。
	 *
	 * <p>默认关闭。开发环境与正式实例都不监听，普通玩家完全不受影响。</p>
	 */
	public Dev dev = new Dev();

	/** 无人值守自愈策略：只处理「出事之后没人按 F6」（脚本停止全部、工程读不出、运行期异常），不负责启动。 */
	public Unattended unattended = new Unattended();

	/** 代理规则段 {@code proxy}：按账号指定 SOCKS5 出口（见 {@code client.proxy}）。 */
	public Proxy proxy = new Proxy();

	/**
	 * 配置段 {@code ai}。
	 *
	 * <p>字段全用包装类型：缺失与 0 必须能区分——{@code temperature = 0} 是合法值
	 * （完全确定性输出），用原始类型会把「没配过」和「配成 0」混成一件事。</p>
	 */
	public static final class Ai {
		/** 不含 {@code /chat/completions}；填全了也认。 */
		public String baseUrl = "";
		/** 明文存放，本地 Ollama 之类可以留空。 */
		public String apiKey = "";
		public String model = "";
		public Double temperature = 0.7;
		public Integer maxTokens = 300;
		public Integer timeoutMs = 30000;
		public Integer historyTurns = 8;
		public Integer maxConcurrent = 2;

		// HUD 展示（只影响界面，不参与请求）

		/** 成功 / 失败结论在 HUD 上停留几秒。等待中的状态不受影响，一直显示到有结论。 */
		public Integer hudHoldSeconds = 5;
		/** HUD 上同时显示几个会话；多会话时按会话名排序取前几个。 */
		public Integer hudMaxRows = 2;
		/** HUD 上回复预览的字数上限；完整内容在运行面板里看。 */
		public Integer hudReplyChars = 24;
	}

	/**
	 * 配置段 {@code proxy}：客户端级代理规则（写入本文件，不再单独维护 proxy.json）。
	 *
	 * <p>字段用包装类型：旧配置缺字段时能区分「没配过」与「配成 false」。
	 * 规则串格式为 {@code direct} 或 {@code socks5://[用户名:密码@]主机:端口}；
	 * 账号名与启动时登录的会话账号名一致（区分大小写）。</p>
	 */
	public static final class Proxy {
		/** 是否启用代理；缺字段按 true 处理。 */
		public Boolean enabled = true;
		/** 默认规则：未命中 {@link #byAccount} 的账号使用。{@code default} 是 Java 关键字，用注解映射字段名。 */
		@SerializedName("default")
		public String defaultRule = "direct";
		/** 账号名 → 规则串。 */
		public Map<String, String> byAccount = new LinkedHashMap<>();

		public boolean isEnabled() {
			return enabled == null || enabled;
		}
	}

	/**
	 * 配置段 {@code dev}。
	 *
	 * <p>字段用包装类型：缺字段时能分辨「没配过」与「配成默认值」，并在 getter 里回退。</p>
	 */
	public static final class Dev {
		/** 是否监听远程桥。默认关：正式实例不该开一个本机端口。 */
		public Boolean enabled = false;
		/** 端口；{@code 0} 表示从 35671 起顺序找空闲，非 0 表示固定端口（被占则报错不监听）。 */
		public Integer port = 0;
		/** 实例名，多开窗口时用于区分；空表示取 gameDir 的目录名。 */
		public String instanceName = "";
		/**
		 * 监听地址。默认回环，只有本机能连。
		 *
		 * <p>填 {@code 0.0.0.0} 或本机内网 IP 可以让局域网内的其它机器接入——此时
		 * 令牌是唯一的准入控制（<b>Origin 不是认证</b>，非浏览器客户端可任意伪造）。
		 * 只接受 IP 字面量与 {@code localhost}：解析域名要发 DNS 查询，而绑定跑在主线程上。</p>
		 */
		public String bindAddress = "127.0.0.1";
		/**
		 * 连接令牌。空表示尚未生成，首次监听成功时自动生成并落盘。
		 *
		 * <p>明文存放与 {@code ai.apiKey} 同口径：两者都只在本机可读的配置文件里，
		 * 加密存储在没有系统级密钥保护的前提下只是换个地方放钥匙。</p>
		 */
		public String token = "";
		/** Origin 白名单；空表示用 {@link TurboMCConfig#DEFAULT_DEV_ORIGINS}。 */
		public List<String> allowedOrigins = new ArrayList<>();
		/**
		 * 无头判定方式：{@code auto}（默认，真去检测）/ {@code always} / {@code never}。
		 *
		 * <p>{@code always} 给「判不出来」的启动器兜底；{@code never} 给误判的人关掉。
		 * 判据见 {@code HeadlessDetect}——GL 上下文与版本、窗口尺寸，不是按类名猜。</p>
		 */
		public String headlessDetect = "auto";
		/**
		 * 检测到无头时是否自动开远程桥（只在本进程内生效，不写 {@link #enabled}）。
		 *
		 * <p>面板是唯一能改配置的地方，而面板又要求远程桥已开——这一步只能由代码替用户做。
		 * 不写盘是刻意的：写了就把「这次跑在无头下」变成「以后永远开端口」。</p>
		 */
		public Boolean autoEnableOnHeadless = true;
	}

	/**
	 * 配置段 {@code unattended}：无人值守的自愈策略（无头部署用）。
	 *
	 * <p>字段用包装类型，缺字段时回退到「关」与默认配额，与其它段的处理一致。</p>
	 */
	public static final class Unattended {
		/** 是否启用自愈。默认关：有键盘时按一次 F6 比自动重启更可控。 */
		public Boolean enabled = false;
		/**
		 * 显式指定要运行的包（文件名或去扩展名的显示名）。
		 *
		 * <p>空表示沿用 {@code packages/index.json} 里的 {@code active}。多机分发时各机跑
		 * 不同脚本，就不能依赖「上一次在界面里选中了哪个」。</p>
		 */
		public String pack = "";
		/**
		 * 脚本自己调「停止全部」后的处理：{@code stop}（默认，停住等人工）或 {@code restart}。
		 *
		 * <p>默认 {@code stop}：脚本主动停多半是意图结束，自动重启会变成「启动即停」的死循环。</p>
		 */
		public String onHalt = "stop";
		/** 连续重启上限；超过即放弃并留日志，避免启动即崩的忙等。 */
		public Integer maxRestarts = 3;
		/** 重启退避（毫秒）。 */
		public Integer backoffMs = 5000;
	}

	/** 远程桥默认 Origin：TurboWarp 官方站/桌面版与本机开发服务器；刻意不含 {@code "null"}（file:// 页面）。 */
	public static final List<String> DEFAULT_DEV_ORIGINS = List.of(
			"https://turbowarp.org",
			"http://localhost:*",
			"http://127.0.0.1:*",
			"tw-editor://."
	);

	private TurboMCConfig() {
	}

	public static TurboMCConfig get() {
		return instance;
	}

	/** 是否已经读过盘；{@link #ensureLoaded()} 用它保证启动早期只加载一次。 */
	private static volatile boolean loaded;

	/**
	 * 首次使用前保证配置已从盘里加载。
	 *
	 * <p>代理选路在 {@code RunArgs.Network} 构造时就要读规则，早于客户端入口的 {@code TurboMCConfig.load()}，
	 * 因此由 {@code ProxyManager} 先调用这里。之后入口再调用 {@link #load()} 仍会重新读盘（保持原语义）。</p>
	 */
	public static void ensureLoaded() {
		if (loaded) {
			return;
		}
		synchronized (TurboMCConfig.class) {
			if (!loaded) {
				load();
			}
		}
	}

	/**
	 * 等待时长是否按秒显示；配置里缺该字段时按「是」处理。
	 */
	public boolean showWaitInSeconds() {
		return waitInSeconds == null || waitInSeconds;
	}

	/**
	 * 退出世界时是否自动关闭脚本引擎；配置里缺该字段时按「是」处理。
	 */
	public boolean shouldDisableEngineOnExit() {
		return disableEngineOnExit == null || disableEngineOnExit;
	}

	/** 无头判定方式，只认 {@code auto} / {@code always} / {@code never}，其余按 auto。 */
	public String headlessDetectMode() {
		String value = dev == null || dev.headlessDetect == null
				? ""
				: dev.headlessDetect.trim().toLowerCase(java.util.Locale.ROOT);
		if ("always".equals(value) || "never".equals(value)) {
			return value;
		}
		return "auto";
	}

	/** 检测到无头时是否自动开远程桥；缺字段按「是」。 */
	public boolean shouldAutoEnableOnHeadless() {
		return dev == null || dev.autoEnableOnHeadless == null || dev.autoEnableOnHeadless;
	}

	/** 无人值守自愈是否启用；缺该段或字段时按「关」处理。 */
	public boolean unattendedEnabled() {
		return unattended != null && Boolean.TRUE.equals(unattended.enabled);
	}

	/** 显式指定的包名（文件名或显示名）；空表示沿用 {@code active}。 */
	public String unattendedPack() {
		return unattended == null || unattended.pack == null ? "" : unattended.pack.trim();
	}

	/** 脚本调「停止全部」后是否自动重启；只有显式写 {@code restart} 才算，其余按停住处理。 */
	public boolean unattendedRestartOnHalt() {
		return unattended != null && unattended.onHalt != null
				&& "restart".equalsIgnoreCase(unattended.onHalt.trim());
	}

	/** 连续重启上限：钳到 1–20。0 或负数会让自愈等于关闭，不如直接关总开关。 */
	public int unattendedMaxRestarts() {
		Integer value = unattended == null ? null : unattended.maxRestarts;
		if (value == null) {
			return 3;
		}
		return Math.max(1, Math.min(20, value));
	}

	/** 重启退避（毫秒）：钳到 500–300000，避免配置成 0 时变成每 tick 重启。 */
	public int unattendedBackoffMs() {
		Integer value = unattended == null ? null : unattended.backoffMs;
		if (value == null) {
			return 5_000;
		}
		return Math.max(500, Math.min(300_000, value));
	}

	/** HUD 水平位置百分比（0–100）。 */
	public double hudPercentX() {
		return clamp(hudOffsetX, 0.0, 100.0);
	}

	/** HUD 垂直位置百分比（0–100）。 */
	public double hudPercentY() {
		return clamp(hudOffsetY, 0.0, 100.0);
	}


	/**
	 * 归一化后的黑名单集合。
	 *
	 * <p>结果按配置缓存：每动作查询一次，重建 Set 的代价会随脚本频率线性放大。</p>
	 */
	public Set<String> blockedKeySet() {
		Set<String> cached = cachedBlockedKeys;
		if (cached == null) {
			cached = canonicalSet(blockedKeys);
			cachedBlockedKeys = cached;
		}
		return cached;
	}

	/**
	 * 归一化后的白名单集合；空集表示不限制。
	 */
	public Set<String> allowedKeySet() {
		Set<String> cached = cachedAllowedKeys;
		if (cached == null) {
			cached = canonicalSet(allowedKeys);
			cachedAllowedKeys = cached;
		}
		return cached;
	}

	/**
	 * 让黑白名单缓存失效。
	 *
	 * <p>必须在所有写入口调用：加载归一化、模组菜单保存、代码侧赋值。漏一处就会让
	 * {@link #blockedKeySet()} 一直返回旧名单，症状是「设置里改了，游戏里不生效」。</p>
	 */
	public void invalidateKeyCaches() {
		cachedBlockedKeys = null;
		cachedAllowedKeys = null;
	}

	private static Set<String> canonicalSet(List<String> raw) {
		if (raw == null || raw.isEmpty()) {
			return Set.of();
		}
		Set<String> result = new HashSet<>();
		for (String item : raw) {
			String canonical = KeyNames.canonical(item);
			if (!canonical.isEmpty()) {
				result.add(canonical);
			}
		}
		return result;
	}

	/** maxTokens 的默认值与有效范围。输入框与运行时共用这一份，避免「显示 99999、实际 8192」。 */
	public static final int DEFAULT_MAX_TOKENS = 300;
	public static final int MIN_MAX_TOKENS = 1;
	public static final int MAX_MAX_TOKENS = 8192;

	/**
	 * 把 maxTokens 钳到有效范围。
	 *
	 * <p>输入框保存与运行时归一化都必须走这里：只在运行时钳制，界面上就会留下一个
	 * 永远不会生效的数字，玩家无从知道真实上限。</p>
	 */
	public static int clampMaxTokens(int value) {
		return Math.max(MIN_MAX_TOKENS, Math.min(MAX_MAX_TOKENS, value));
	}

	public static final int MIN_TIMEOUT_MS = 1000;
	public static final int MAX_TIMEOUT_MS = 300000;

	/**
	 * 把请求超时钳到 1–300 秒。
	 *
	 * <p>界面保存与运行时归一化都走这里：只钳一边会让界面显示的值与实际生效值不一致。</p>
	 */
	public static int clampTimeout(int ms) {
		return Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, ms));
	}

	/** 生效的 VM 每 tick 预算（毫秒）：手改 json 写成 500 会让每帧卡半秒。 */
	public int vmBudgetMs() {
		return Math.max(1, Math.min(16, scratchVmBudgetMs));
	}

	/** 生效的 HUD 列表行数：界面滑块钳 1–20，手改 json 也要有上限。 */
	public int monitorListItems() {
		return Math.max(1, Math.min(20, monitorListItems));
	}

	/**
	 * 归一化后的大模型配置。
	 *
	 * <p>段内字段仍用包装类型：缺失与「配成 0」必须能区分。</p>
	 */
	public AiService.Settings aiSettings() {
		Ai section = ai;
		return new AiService.Settings(
				trim(section.baseUrl),
				trim(section.apiKey),
				trim(section.model),
				section.temperature == null ? 0.7 : Math.max(0.0, Math.min(2.0, section.temperature)),
				section.maxTokens == null ? DEFAULT_MAX_TOKENS : clampMaxTokens(section.maxTokens),
				section.timeoutMs == null ? 30000 : clampTimeout(section.timeoutMs),
				section.historyTurns == null ? 8 : Math.max(0, Math.min(50, section.historyTurns)),
				section.maxConcurrent == null ? 2 : Math.max(1, Math.min(16, section.maxConcurrent)));
	}

	/** HUD 结论停留时长（毫秒）。 */
	public int aiHudHoldMs() {
		Integer value = ai.hudHoldSeconds;
		return (value == null ? 5 : Math.max(1, Math.min(20, value))) * 1000;
	}

	/** HUD 上同时显示几个会话。 */
	public int aiHudMaxRows() {
		Integer value = ai.hudMaxRows;
		return value == null ? 2 : Math.max(1, Math.min(5, value));
	}

	/** HUD 上回复预览的字数上限。 */
	public int aiHudReplyChars() {
		Integer value = ai.hudReplyChars;
		return value == null ? 24 : Math.max(8, Math.min(64, value));
	}

	/** 「走向」的精度、搜索强度与放弃策略；字段用包装类型以区分缺字段与配成 0。 */
	public static final class Pathing {
		/** 水平到达半径（格，默认 0.3）：距终点格中心小于它即到达；与 nodeReach、accuracy 是一组参数。 */
		public Double arriveHorizontal = 0.3;

		/**
		 * 垂直到达容差（格）。
		 *
		 * <p>0.6 容得下半砖的 0.5，容不下整整一格；给到 1.0 会把「站在台阶下方
		 * 同一格」判成已到达。</p>
		 */
		public Double arriveVertical = 0.6;

		/** 节点推进阈值（格，默认 0.35，上限 0.6 防切角）；与 standTurnDeg 存在转弯半径耦合，不要单独调大。 */
		public Double nodeReach = 0.35;

		/** A* 到达容差（曼哈顿格数，0–2，默认 0）：只决定搜索在哪里停，不减少搜索量；2 会停在目标两格外。 */
		public Integer accuracy = 0;

		/**
		 * 站定转向阈值（度）：朝向偏差大于它就先站定转身，否则边走边转。
		 *
		 * <p>站定把速度降为 0，转弯半径随之为 0，绕圈在几何上就不成立。
		 * 调得过大会缩小「站定」的适用范围，把 {@link #nodeReach} 那段的绕圈区间放回来。</p>
		 */
		public Double standTurnDeg = 30.0;

		/** A\* 搜索强度档位，映射到每格节点预算；默认「重量」= 复杂地形一次算通。 */
		public PathEffort effort = PathEffort.HEAVY;

		/**
		 * 最远目标距离（格）。
		 *
		 * <p>会话超时按这个距离缩放（见 {@code PathMath.sessionTicks}），改大不会
		 * 让远距离目标被判超时早退。但超过约 67 格起会被覆盖半径上限削成半截路，
		 * 转为「走一段算一段」的分段接近，实际耗时与卡顿都会上升。</p>
		 */
		public Integer maxDistance = 128;
	}

	/** 水平到达半径（格），钳制到 0.30–1.20。 */
	public double pathArriveHorizontal() {
		Double value = pathing.arriveHorizontal;
		return value == null ? 0.3 : clamp(value, 0.30, 1.20);
	}

	/** 垂直到达容差（格），钳制到 0.50–0.90。 */
	public double pathArriveVertical() {
		Double value = pathing.arriveVertical;
		return value == null ? 0.6 : clamp(value, 0.50, 0.90);
	}

	/**
	 * 节点推进阈值（格），钳制到 0.35–0.60。
	 *
	 * <p>上限 0.60 是刻意的：再大就会提前切角，贴着拐角内壁走。</p>
	 */
	public double pathNodeReach() {
		Double value = pathing.nodeReach;
		return value == null ? 0.35 : clamp(value, 0.35, 0.60);
	}

	/** A\* 到达容差（格），钳制到 0–2。 */
	public int pathAccuracy() {
		Integer value = pathing.accuracy;
		return value == null ? 0 : Math.max(0, Math.min(2, value));
	}

	/** 站定转向阈值（度），钳制到 20–60。 */
	public double pathStandTurnDeg() {
		Double value = pathing.standTurnDeg;
		return value == null ? 30.0 : clamp(value, 20.0, 60.0);
	}

	/** 搜索强度档位；缺字段按 {@link PathEffort#HEAVY}。 */
	public PathEffort pathEffort() {
		PathEffort value = pathing.effort;
		return value == null ? PathEffort.HEAVY : value;
	}

	/** 每格节点预算，由 {@link #pathEffort()} 映射。 */
	public int pathBudgetPerBlock() {
		return pathEffort().budgetPerBlock();
	}

	/** 最远目标距离（格），钳制到 32–192。 */
	public int pathMaxDistance() {
		Integer value = pathing.maxDistance;
		return value == null ? 128 : Math.max(32, Math.min(192, value));
	}

	private static double clamp(double value, double min, double max) {
		return value < min ? min : Math.min(value, max);
	}

	private static String trim(String value) {
		return value == null ? "" : value.trim();
	}

	public static void load() {
		if (!Files.exists(PATH)) {
			TurboMC.LOGGER.info(TurboLog.TAG + "未找到配置文件，写入默认配置: {}", PATH);
			save();
			loaded = true;
			return;
		}

		try (Reader reader = Files.newBufferedReader(PATH, StandardCharsets.UTF_8)) {
			TurboMCConfig loadedConfig = GSON.fromJson(reader, TurboMCConfig.class);
			if (loadedConfig != null) {
				loadedConfig.normalizeSections();
				instance = loadedConfig;
			}
			TurboMC.LOGGER.info(TurboLog.TAG + "配置已加载: {}", PATH);
		} catch (Exception e) {
			TurboMC.LOGGER.error(TurboLog.TAG + "配置读取失败: {}", PATH, e);
			recoverCorrupt();
		} finally {
			loaded = true;
		}
	}

	/**
	 * 配置损坏时的自救：把原文件改名留证，再写一份可用的默认配置回去。
	 *
	 * <p>不这么做的话，损坏文件会被下次 {@link #save()} 整份覆盖——现场证据没了，而用户
	 * 只会看到「改过的设置过一会儿就变回去」。改名失败（被杀软或另一个实例占用）时
	 * <b>不写盘</b>：宁可让这次继续失败，也不能把唯一的现场抹掉。</p>
	 */
	private static void recoverCorrupt() {
		Path backup = PATH.resolveSibling(
				PATH.getFileName() + ".corrupt-" + System.currentTimeMillis());
		boolean preserved;
		try {
			Files.move(PATH, backup, StandardCopyOption.REPLACE_EXISTING);
			preserved = true;
			TurboMC.LOGGER.warn(TurboLog.TAG + "已把损坏的配置移到 {}，回退默认值", backup.getFileName());
		} catch (IOException moveFailed) {
			preserved = false;
			TurboMC.LOGGER.warn(TurboLog.TAG + "损坏配置备份失败，本次不覆盖原文件: {}", moveFailed.toString());
		}
		instance = new TurboMCConfig();
		instance.normalizeSections();
		if (preserved) {
			// 只在证据已保全时才写干净的回去，避免下次启动再走一遍这条路径
			save();
		}
	}

	/** 加载后补齐缺失的配置段（Gson 用 Unsafe 建实例，字段初始化器不执行）；段内字段仍可为 null，由 getter 兜底。 */
	private void normalizeSections() {
		if (ai == null) {
			ai = new Ai();
		}
		if (dev == null) {
			dev = new Dev();
		}
		if (pathing == null) {
			pathing = new Pathing();
		}
		if (unattended == null) {
			// 旧配置文件没有这一段：Gson 会留 null，而 getter 里直接读了字段
			unattended = new Unattended();
		}
		if (proxy == null) {
			proxy = new Proxy();
		}
		if (proxy.enabled == null) {
			proxy.enabled = true;
		}
		if (proxy.defaultRule == null) {
			proxy.defaultRule = "direct";
		}
		if (proxy.byAccount == null) {
			proxy.byAccount = new LinkedHashMap<>();
		}
		if (blockedKeys == null) {
			blockedKeys = new ArrayList<>(DEFAULT_BLOCKED_KEYS);
		}
		// 加载路径也会改名单（Gson 直接写字段），派生缓存必须一起失效
		invalidateKeyCaches();
	}

	public static void save() {
		// 兜底：菜单保存先赋字段、再走这里；不失效的话下一动作仍读旧名单
		instance.invalidateKeyCaches();
		Path temp = null;
		try {
			Path parent = PATH.getParent();
			Files.createDirectories(parent);
			// 非有限温度（手改 json 或历史配置留下的）会让 Gson 直接抛 IllegalArgumentException，
			// 表现为「点保存就炸」；写盘前先收敛成默认值
			if (instance.ai != null && instance.ai.temperature != null
					&& !Double.isFinite(instance.ai.temperature)) {
				instance.ai.temperature = 0.7;
			}
			// 先写临时文件再原子替换：直接写目标文件时被强杀 / 崩溃会留下半截 JSON，
			// 而 load() 对半截 JSON 只能回退默认值。与 PackStore.copyInto / writeIndex 同一套写法。
			temp = Files.createTempFile(parent, ".turbomc-config", ".tmp");
			try (Writer writer = Files.newBufferedWriter(temp, StandardCharsets.UTF_8)) {
				GSON.toJson(instance, writer);
			}
			try {
				Files.move(temp, PATH,
						StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (IOException atomicUnsupported) {
				// 部分网络盘 / 非 NTFS 不支持原子移动，退回普通覆盖
				Files.move(temp, PATH, StandardCopyOption.REPLACE_EXISTING);
			}
			temp = null; // 已成功移动，不需要清理
		} catch (IOException e) {
			TurboMC.LOGGER.error(TurboLog.TAG + "配置写入失败: {}", PATH, e);
		} catch (IllegalArgumentException e) {
			TurboMC.LOGGER.error(TurboLog.TAG + "配置序列化失败（含非法数值）: {}", PATH, e);
		} finally {
			if (temp != null) {
				try {
					Files.deleteIfExists(temp);
				} catch (IOException ignored) {
					// 临时文件清理失败不影响结论
				}
			}
		}
	}
}
