package xyz.turbomc.client.script.render;

import net.minecraft.client.render.VertexConsumer;
import net.minecraft.client.util.math.MatrixStack;

/** 线框共用实现：渲染层 lines() 需 POSITION_COLOR_NORMAL_LINE_WIDTH 四项，线宽由调用方给（着色器按屏幕空间展开，逐次可调）。 */
final class LineBox {
	/**
	 * 寻路线宽（屏幕像素）。
	 *
	 * <p>轨迹是一条连续折线，加粗会盖住脚下的地形细节，因此固定 2 像素，
	 * 不跟随画框积木的粗细参数。</p>
	 */
	static final float PATH_LINE_WIDTH = 2.0f;

	private LineBox() {
	}

	/** 画一条棱；顶点格式必须写全 POSITION_COLOR_NORMAL_LINE_WIDTH 四项。 */
	static void edge(VertexConsumer vertices, MatrixStack.Entry entry,
			double ax, double ay, double az, double bx, double by, double bz, int color, float width) {
		vertices.vertex(entry, (float) ax, (float) ay, (float) az)
				.color(color).normal(entry, 0f, 1f, 0f).lineWidth(width);
		vertices.vertex(entry, (float) bx, (float) by, (float) bz)
				.color(color).normal(entry, 0f, 1f, 0f).lineWidth(width);
	}
}
