package xyz.turbomc.client.script.remote;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gl.Framebuffer;
import net.minecraft.client.texture.NativeImage;
import net.minecraft.client.util.ScreenshotRecorder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import xyz.turbomc.TurboLog;

/**
 * 远程画面的取帧与编码：把当前帧压成 JPEG，交给 {@link RemoteBridge} 发出去。
 *
 * <p>职责边界：只管「取一帧 → 编码 → 交出去」，不碰协议、不管谁在等这张图。
 * 连续推流只是给 {@link #request()} 加一个定时器，取帧与编码这一段不需要改。</p>
 *
 * <p><b>为什么在 tick 里取帧，而不是挂渲染事件</b>：{@code takeScreenshot} 读的是
 * framebuffer，必须等这一帧的绘制命令真正提交。渲染事件（{@code END_MAIN} 等）发生在
 * 绘制过程中，此时主帧的 render pass 归属不确定，拷出来的可能是空内容或半帧。
 * tick 开始时上一帧已经完整提交，读到的是一整幅已完成的画面——代价是延迟一帧（约 50 ms），
 * 对「看一眼现在什么样」没有影响。这条决定了本项目不需要引入任何渲染事件依赖。</p>
 *
 * <p><b>线程</b>：{@link #request()} 在 WebSocket I/O 线程上；{@link #tick} 在主线程；
 * 取帧回调在渲染线程（GPU 完成拷贝后）；编码在独立的单线程池里。</p>
 */
public final class StreamPublisher {
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/frame");
	private static final StreamPublisher INSTANCE = new StreamPublisher();

	/** JPEG 质量（0–100）。0.6 → 60：文字略糊但仍可辨，单帧约 12–25 KB。 */
	private static final int JPEG_QUALITY = 60;

	/**
	 * 输出宽度的可设范围。
	 *
	 * <p>上限 1920：1080p 窗口下这就是原尺寸，单帧 150–300 KB，已经是「无损」级别；
	 * 再往上（4K 原图）单帧过 300 KB，编码也要 20 ms 以上，不值得。</p>
	 *
	 * <p>下限 320：再小就分不清方块和界面文字了。</p>
	 */
	static final int MIN_OUTPUT_WIDTH = 320;
	static final int MAX_OUTPUT_WIDTH = 1920;
	/** 允许的最大降采样因子。再大的话 4K 窗口会掉到 480 以下，没有意义。 */
	private static final int MAX_DIVISOR = 4;

	/** 待取帧标志。连点多次只取一帧：画面只有「最新」有意义。 */
	private final AtomicBoolean pending = new AtomicBoolean();

	/**
	 * 连续推流的开关与目标帧率。
	 *
	 * <p>由 {@code stream} 消息设置（WebSocket I/O 线程），由 tick 读取（主线程），
	 * 所以是 {@code volatile}——不需要锁，最坏情况是多取或少取一帧。</p>
	 */
	private volatile boolean streaming;
	private volatile int targetFps = 5;
	/** 期望的输出宽度。单帧与推流共用：用户在面板上选一次，两条路径都按它取帧。 */
	private volatile int targetWidth = 960;
	/** 上一次取帧的时刻（{@link System#currentTimeMillis()}），用于帧率节流。 */
	private long lastCaptureAt;

	/**
	 * 编码线程。
	 *
	 * <p>队列长度 1 + {@code DiscardOldestPolicy}：编码跟不上时丢掉积压的那一帧，
	 * 永远不排长队——排队的帧等到发送时已经是过期画面。这就是「单槽」，
	 * 不需要额外的丢弃状态机。</p>
	 */
	private final ThreadPoolExecutor encoder = new ThreadPoolExecutor(
			1, 1, 0L, TimeUnit.MILLISECONDS,
			new ArrayBlockingQueue<>(1),
			runnable -> {
				Thread thread = new Thread(runnable, "turbomc-frame-encoder");
				thread.setDaemon(true);
				return thread;
			},
			new ThreadPoolExecutor.DiscardOldestPolicy());

	private StreamPublisher() {
	}

	public static StreamPublisher get() {
		return INSTANCE;
	}

	/** 请求一帧。可从任意线程调用；多次请求合并成一次。 */
	public void request() {
		pending.set(true);
	}

	/**
	 * 开始连续推流。
	 *
	 * @param fps 目标帧率，钳到 1–{@link RemoteProtocol#MAX_STREAM_FPS}
	 */
	public void startStream(int fps) {
		targetFps = Math.max(1, Math.min(RemoteProtocol.MAX_STREAM_FPS, fps));
		// 立刻取第一帧：否则点完要等一个间隔才看到画面，像是没生效
		lastCaptureAt = 0L;
		streaming = true;
	}

	/** 停止推流。已经在编码中的那一帧仍会发出，无害。 */
	public void stopStream() {
		streaming = false;
	}

	public boolean streaming() {
		return streaming;
	}

	public int targetFps() {
		return targetFps;
	}

	/** 设置输出宽度（钳到 320–1920）。单帧与推流共用。 */
	public void setTargetWidth(int width) {
		targetWidth = Math.max(MIN_OUTPUT_WIDTH, Math.min(MAX_OUTPUT_WIDTH, width));
	}

	public int targetWidth() {
		return targetWidth;
	}

	/**
	 * 每 tick 调用（**必须在主线程**）：有请求就取一帧。
	 *
	 * <p>取帧本身是异步的（{@link ScreenshotRecorder#takeScreenshot} 内部走
	 * {@code copyTextureToBuffer} + 回调），所以这里只负责发起，结果在回调里处理。</p>
	 *
	 * <p>单帧请求与连续推流共用这条路径：请求优先（不受帧率节流），推流按间隔补帧。
	 * 这样「拍照」在推流中也能立即响应，不需要第二套代码。</p>
	 */
	public void tick(MinecraftClient client) {
		boolean requested = pending.compareAndSet(true, false);
		boolean due = false;
		if (streaming) {
			long now = System.currentTimeMillis();
			long interval = Math.max(1L, 1000L / Math.max(1, targetFps));
			if (now - lastCaptureAt >= interval) {
				due = true;
				lastCaptureAt = now;
			}
		}
		if (!requested && !due) {
			return;
		}
		if (client == null) {
			return;
		}
		Framebuffer framebuffer = client.getFramebuffer();
		if (framebuffer == null) {
			LOG.debug(TurboLog.TAG + "[frame] 没有 framebuffer，跳过");
			return;
		}
		int width = framebuffer.textureWidth;
		int height = framebuffer.textureHeight;
		if (width <= 0 || height <= 0) {
			return;
		}
		int downscale = chooseDownscale(width, height, targetWidth);
		try {
			ScreenshotRecorder.takeScreenshot(framebuffer, downscale, this::onCaptured);
		} catch (RuntimeException e) {
			// 窗口最小化时 framebuffer 可能已被释放：
			// "Tried to capture screenshot of an incomplete framebuffer"
			LOG.warn(TurboLog.TAG + "[frame] 取帧失败：{}", e.toString());
		}
	}

	/**
	 * 选降采样因子：让输出宽度**不超过**目标值的那个最大档。
	 *
	 * <p>降采样只能按整数因子（1/2/4），所以实际输出不会精确等于目标：用户选 960，
	 * 1080p 窗口正好得到 960；用户选 480 得到 480；选 1920 时 1080p 只能给到 960
	 * （÷1 是 1920 会超过，但 1920 本身就等于原宽，见下）。</p>
	 *
	 * <p>为什么要求「不超过」而不是「最接近」：超过目标意味着单帧体积超出用户在
	 * 面板上看到的预期，而低于目标只是清晰度略降，后者更容易接受。</p>
	 */
	static int chooseDownscale(int width, int height, int targetWidth) {
		int target = Math.max(MIN_OUTPUT_WIDTH, Math.min(MAX_OUTPUT_WIDTH, targetWidth));
		// 窗口本身不超过目标：不缩，这是最清晰也最省事的情况
		if (width <= target) {
			return 1;
		}
		for (int divisor = 2; divisor <= MAX_DIVISOR; divisor <<= 1) {
			if (width % divisor == 0 && height % divisor == 0
					&& width / divisor <= target) {
				return divisor;
			}
		}
		// 目标极小（如 320）而窗口很大（如 1920 ÷4 = 480 > 320）：给能整除的最大因子，
		// 此时输出会高于目标，但没有更小的档位可选
		for (int divisor = MAX_DIVISOR; divisor >= 2; divisor >>= 1) {
			if (width % divisor == 0 && height % divisor == 0) {
				return divisor;
			}
		}
		return 1;
	}

	/** 取帧回调：在渲染线程上，地址已填充完成。 */
	private void onCaptured(NativeImage image) {
		if (image == null) {
			return;
		}
		int width = image.getWidth();
		int height = image.getHeight();
		int[] pixels;
		try {
			// 先把像素拷出来再 close：NativeImage 是 native 内存，不关就每帧漏一块
			pixels = image.copyPixelsArgb();
		} catch (RuntimeException e) {
			LOG.warn(TurboLog.TAG + "[frame] 读取像素失败：{}", e.toString());
			return;
		} finally {
			image.close();
		}
		try {
			encoder.execute(() -> encodeAndSend(width, height, pixels));
		} catch (RuntimeException e) {
			LOG.debug(TurboLog.TAG + "[frame] 编码任务被拒绝：{}", e.toString());
		}
	}

	/** 编码线程：ARGB 像素 → JPEG → 交出去。 */
	private void encodeAndSend(int width, int height, int[] pixels) {
		try {
			// 必须用 TYPE_INT_RGB：JPEG 编码器不接受带 alpha 的图像，
			// 传 ARGB 时 ImageIO.write 会【返回 false 且不抛异常】，得到 0 字节流。
			// setRGB 写进 TYPE_INT_RGB 会忽略高位 alpha，正好是需要的。
			BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
			image.setRGB(0, 0, width, height, pixels, 0, width);

			byte[] jpeg = encodeJpeg(image);
			if (jpeg != null) {
				RemoteBridge.get().sendBinary(jpeg);
			}
		} catch (Throwable t) {
			// 编码失败不得影响游戏：这条线程没有别的东西在跑，但也不能静默
			LOG.warn(TurboLog.TAG + "[frame] 编码失败：{}", t.toString());
		}
	}

	/**
	 * 编码为 JPEG。
	 *
	 * <p>不能用 {@code ImageIO.write(image, "jpg", out)}：那个入口没有质量参数，
	 * 只会用默认的 0.75，且对不支持的色彩模型**返回 false 而不抛异常**。
	 * 这里显式取 writer 并设 {@link ImageWriteParam#setCompressionQuality}。</p>
	 *
	 * @return JPEG 字节；没有可用编码器时返回 {@code null}
	 */
	static byte[] encodeJpeg(BufferedImage image) throws IOException {
		Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpg");
		if (!writers.hasNext()) {
			LOG.warn(TurboLog.TAG + "[frame] 没有可用的 JPEG 编码器");
			return null;
		}
		ImageWriter writer = writers.next();
		try (ByteArrayOutputStream out = new ByteArrayOutputStream(24 * 1024);
				ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(JPEG_QUALITY / 100f);
			writer.setOutput(stream);
			writer.write(null, new IIOImage(image, null, null), param);
			stream.flush();
			return out.toByteArray();
		} finally {
			// 必须 dispose：writer 持有本地资源，不释放会随帧数累积
			writer.dispose();
		}
	}
}
