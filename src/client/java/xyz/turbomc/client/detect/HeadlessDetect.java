package xyz.turbomc.client.detect;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.util.Window;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.TurboLog;

/**
 * 判断当前是不是无头环境（HeadlessMC 之类没有真实窗口的客户端）。
 *
 * <p><b>为什么需要判定</b>：无头部署下没有 F6、没有 ModMenu，配置面只剩浏览器面板；
 * 而面板要连得上，前提是 {@code dev.enabled} 已经为真。这一步是自举的，
 * 只能由代码替用户做一次。</p>
 *
 * <p><b>判据的顺序</b>：显式配置 → GL 上下文与版本 → 窗口尺寸。三条都是「有没有真的画面」，
 * 而不是「像不像 HeadlessMC」——HeadlessMC 的做法是把 LWJGL 全部替换成 stub，
 * 于是 {@code glfwGetCurrentContext()} 返回 0、{@code glfwGetVersionString()} 返回空，
 * 这两个信号与具体启动器无关，比按类名猜包名可靠。</p>
 *
 * <p><b>必须由渲染线程调用一次并缓存</b>：GL 上下文是线程相关的，在别的线程问会得到 0，
 * 把正常客户端误判成无头。{@link #detect()} 第一次调用发生在
 * {@code TurboMCClient.onClientTick}，那时窗口已建好、线程也正确。</p>
 *
 * <p><b>误判的代价</b>：本进程内多监听一个远程桥（默认回环、强制令牌、日志写明地址端口）。
 * 不写盘，所以不会把「这次跑在无头下」变成「以后永远开端口」。</p>
 */
public final class HeadlessDetect {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/headless");
	/** 检测结果缓存；{@code null} 表示还没测过。 */
	private static Boolean cached;
	/** 「判定为无头」的日志只打一次：本方法每 tick 都可能被调用。 */
	private static boolean loggedHeadless;
	/** 上次判定时的 {@code headlessDetect} 模式；与当前值不同则缓存失效。 */
	private static String cachedMode;
	/**
	 * 用户在这次进程里显式关过远程桥。
	 *
	 * <p>没有这个标志时，面板点「关闭 dev」会在下一个 tick 被自动开启覆盖回去，
	 * 形成「关了又开」的拉锯。抑制只在本进程生效，重启后重新判定。</p>
	 */
	private static volatile boolean suppressed;

	private HeadlessDetect() {
	}

	/**
	 * 是否处于无头环境。
	 *
	 * <p>受 {@code dev.headlessDetect} 控制：{@code always} 直接为真（给判不出来的启动器用），
	 * {@code never} 直接为假（判错了也能关掉），{@code auto} 才真正检测。</p>
	 */
	public static boolean headless() {
		String mode = TurboMCConfig.get().headlessDetectMode();
		if ("never".equals(mode)) {
			return false;
		}
		if ("always".equals(mode)) {
			logHeadlessOnce(mode);
			return true;
		}
		// 记住上次判定用的 mode：改配置后不必等进程重启。
		// 只缓存 detect() 结果、不缓存 mode 时，把 never 改成 auto 之后
		// cached=false 会一直在，桥永远不自动开启。
		if (cached == null || !mode.equals(cachedMode)) {
			cachedMode = mode;
			cached = detect();
		}
		if (cached) {
			logHeadlessOnce(mode);
		}
		return cached;
	}

	/**
	 * 判定为无头时留一条日志。
	 *
	 * <p>无头部署没有窗口，也没有 ModMenu：事后判断「这次到底是无头还是误判」
	 * 只能靠这一行。此前整套逻辑全程静默，唯一相关的日志是 {@code autoDev()} 里那条
	 * 「自动开启远程桥」——而 {@code dev.enabled} 已经是真值时它根本不会执行。</p>
	 */
	private static void logHeadlessOnce(String mode) {
		if (loggedHeadless) {
			return;
		}
		loggedHeadless = true;
		LOG.info(TurboLog.TAG + "[headless] 判定为无头环境（mode={}）：没有可用图形栈，配置面走远程面板", mode);
	}

	/** 清掉缓存；改配置后想立刻重新判定时调用（mode 变化也会自动失效）。 */
	public static void reset() {
		cached = null;
		cachedMode = null;
	}

	/** 用户显式关掉了远程桥：本次进程内不再自动开。 */
	public static void suppressAuto() {
		suppressed = true;
	}

	/** 用户显式打开了远程桥：解除抑制。 */
	public static void resumeAuto() {
		suppressed = false;
	}

	public static boolean autoSuppressed() {
		return suppressed;
	}

	private static boolean detect() {
		// GL 上下文：正常客户端在渲染线程上恒非 0；被 stub 掉的 LWJGL 一律返回 0
		try {
			if (GLFW.glfwGetCurrentContext() == 0L) {
				return true;
			}
			String version = GLFW.glfwGetVersionString();
			if (version == null || version.isBlank()) {
				return true;
			}
		} catch (Throwable e) {
			// 连 GLFW 都调不动，等同于没有图形栈
			return true;
		}

		// 窗口尺寸：有的启动器会伪造一个非 0 的句柄，但帧缓冲宽高仍是 0
		try {
			MinecraftClient client = MinecraftClient.getInstance();
			if (client != null) {
				Window window = client.getWindow();
				if (window != null && (window.getHandle() == 0L
						|| window.getFramebufferWidth() <= 0
						|| window.getFramebufferHeight() <= 0)) {
					return true;
				}
			}
		} catch (Throwable e) {
			return true;
		}
		return false;
	}
}
