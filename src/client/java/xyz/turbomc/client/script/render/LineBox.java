package xyz.turbomc.client.script.render;

import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.util.math.MatrixStack;

/**
 * 画线框的共用实现。
 *
 * <p>寻路轨迹（{@link PathRenderer}）与方块框选（{@link FrameOverlay}）都要画盒子的棱线，
 * 而这段代码的正确性依赖 MC 的顶点格式细节：{@code RenderLayers.lines()} 要的是
 * {@code POSITION_COLOR_NORMAL_LINE_WIDTH} 四项，少写 {@code lineWidth} 会让
 * {@code BufferBuilder} 在写下一个顶点时抛 Missing elements，并把半成品顶点留在共用缓冲里，
 * 连原版画准星线框的代码一起带崩。这类「一改就得两处都改」的知识不该存在两份。</p>
 */
final class LineBox {
	/**
	 * 线宽。
	 *
	 * <p>{@code 2.0f} 是渲染观感的固定参数，不随配置变化——抽出来只是为了两处一致，
	 * 不是要做成可调项。</p>
	 */
	static final float LINE_WIDTH = 2.0f;

	private LineBox() {
	}

	/** 画一条棱；顶点格式必须写全 POSITION_COLOR_NORMAL_LINE_WIDTH 四项。 */
	static void edge(VertexConsumer vertices, MatrixStack.Entry entry,
			double ax, double ay, double az, double bx, double by, double bz, int color) {
		vertices.vertex(entry, (float) ax, (float) ay, (float) az)
				.color(color).normal(entry, 0f, 1f, 0f).lineWidth(LINE_WIDTH);
		vertices.vertex(entry, (float) bx, (float) by, (float) bz)
				.color(color).normal(entry, 0f, 1f, 0f).lineWidth(LINE_WIDTH);
	}
}
