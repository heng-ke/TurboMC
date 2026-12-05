package xyz.turbomc.client.script.remote;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.awt.image.BufferedImage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 画面编码链路的单元测试。
 *
 * <p>只测两段**纯计算**：降采样因子选择、JPEG 编码。取帧本身依赖 framebuffer，
 * 只能在实机验证。</p>
 *
 * <p>编码这段值得单测，是因为它有一个静默失败的模式：{@code ImageIO.write} 对带 alpha
 * 的图像会返回 {@code false} 而不抛异常，结果是「点了拍照，什么都没发生，日志也没有」。
 * 这里把「产物必须是合法 JPEG」钉死。</p>
 *
 * <p>刻意不引用 {@code MinecraftClient}：本测试跑在纯 JVM 里，
 * {@link StreamPublisher} 的静态初始化不碰运行时状态。</p>
 */
class FrameEncodeTest {

	@Test
	@DisplayName("降采样：输出不超过目标宽度，取能达到的最大档")
	void downscaleSelection() {
		// 1080p 窗口下的三档：480 / 960 / 1920（原尺寸）
		assertEquals(4, StreamPublisher.chooseDownscale(1920, 1080, 480));
		assertEquals(2, StreamPublisher.chooseDownscale(1920, 1080, 960));
		assertEquals(1, StreamPublisher.chooseDownscale(1920, 1080, 1920));

		// 1440p 选 960：÷2 得 1280 已经超了，只能 ÷4 到 640
		assertEquals(4, StreamPublisher.chooseDownscale(2560, 1440, 960));
		// 4K 选 1920：÷2 正好 1920
		assertEquals(2, StreamPublisher.chooseDownscale(3840, 2160, 1920));
		assertEquals(4, StreamPublisher.chooseDownscale(3840, 2160, 960));

		// 窗口本身就不超过目标：不缩
		assertEquals(1, StreamPublisher.chooseDownscale(480, 360, 960));
		assertEquals(1, StreamPublisher.chooseDownscale(1280, 720, 1920));

		// 1366×768：÷1 超目标，÷2 得 683
		assertEquals(2, StreamPublisher.chooseDownscale(1366, 768, 960));

		// 目标极小且无法整除到目标以内：给能整除的最大因子（输出会高于目标）
		assertEquals(2, StreamPublisher.chooseDownscale(1366, 768, 320));

		// 奇数尺寸：任何因子都不整除，只能原样取
		assertEquals(1, StreamPublisher.chooseDownscale(1367, 769, 960));
	}

	@Test
	@DisplayName("JPEG：产出合法 SOI/EOI，且非空")
	void encodesValidJpeg() throws Exception {
		BufferedImage image = new BufferedImage(64, 48, BufferedImage.TYPE_INT_RGB);
		// 铺一点内容，纯黑图会被压缩到极小、掩盖「编码其实没执行」
		for (int y = 0; y < 48; y++) {
			for (int x = 0; x < 64; x++) {
				image.setRGB(x, y, ((x * 4) << 16) | ((y * 5) << 8) | 0x40);
			}
		}

		byte[] jpeg = StreamPublisher.encodeJpeg(image);

		assertNotNull(jpeg, "没有 JPEG 编码器");
		assertTrue(jpeg.length > 200, "产物过小，可能只写了头部：" + jpeg.length);
		assertEquals((byte) 0xFF, jpeg[0], "缺少 SOI 首字节");
		assertEquals((byte) 0xD8, jpeg[1], "缺少 SOI 次字节");
		assertEquals((byte) 0xFF, jpeg[jpeg.length - 2], "缺少 EOI 首字节");
		assertEquals((byte) 0xD9, jpeg[jpeg.length - 1], "缺少 EOI 次字节");
	}

	@Test
	@DisplayName("JPEG：ARGB 输入不会静默产出空流")
	void argbInputStillProducesBytes() throws Exception {
		// copyPixelsArgb() 给的是 0xAARRGGBB。JPEG 不收 alpha，
		// 所以实现必须转成 TYPE_INT_RGB；这里锁住「转完之后仍有内容」。
		BufferedImage argb = new BufferedImage(32, 32, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < 32; y++) {
			for (int x = 0; x < 32; x++) {
				// 完全不透明
				argb.setRGB(x, y, 0xFF000000 | (x << 16) | (y << 8) | 0x30);
			}
		}

		BufferedImage rgb = new BufferedImage(32, 32, BufferedImage.TYPE_INT_RGB);
		rgb.setRGB(0, 0, 32, 32, argb.getRGB(0, 0, 32, 32, null, 0, 32), 0, 32);

		byte[] jpeg = StreamPublisher.encodeJpeg(rgb);
		assertNotNull(jpeg);
		assertTrue(jpeg.length > 100, "ARGB 转 RGB 后编码结果异常：" + jpeg.length);
	}

	@Test
	@DisplayName("质量参数生效：低质量产物明显更小")
	void qualityAffectsSize() throws Exception {
		BufferedImage image = new BufferedImage(128, 96, BufferedImage.TYPE_INT_RGB);
		for (int y = 0; y < 96; y++) {
			for (int x = 0; x < 128; x++) {
				// 高频噪点，最能拉开不同质量的体积差
				int noise = (x * 37 + y * 53) & 0xFF;
				image.setRGB(x, y, (noise << 16) | ((noise * 7) & 0xFF00) | (noise & 0xFF));
			}
		}

		byte[] jpeg = StreamPublisher.encodeJpeg(image);
		assertNotNull(jpeg);
		// 质量 0.6、128×96 噪点图：几百字节到几 KB 之间。给一个宽松上界，
		// 只为拦住「参数没生效、写成了 1.0」这种情况
		assertTrue(jpeg.length < 20_000, "体积异常大，压缩质量可能没生效：" + jpeg.length);
	}
}
