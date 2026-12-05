package xyz.turbomc.client.script.action.gui;

/**
 * 界面里一个可寻址节点的只读描述。
 *
 * <p><b>索引只在"枚举当帧"内有效</b>：界面重排（搜索过滤、换页、窗口缩放触发的
 * {@code refreshWidgetPositions}）或列表滚动后，同一个 {@code index} 会指向别的节点，
 * 而且不会报错。所以跨帧定位必须改用名称匹配，不能缓存索引。</p>
 *
 * <p>几何一律是 <b>GUI scaled 坐标</b>（与 {@code Widget.getX()} 同一坐标系），
 * 不是窗口像素。脚本照截图分辨率填坐标是错的——这条在文档里必须写清。</p>
 *
 * @param index     枚举序号，从 0 开始，仅在当次枚举内有效
 * @param kind      {@code widget}（普通控件）或 {@code list_entry}（滚动列表的一行）
 * @param type      归一化类型：button / text_field / slider / checkbox / cycling_button /
 *                  list / list_entry / label / other
 * @param label     人能读的名字：控件取消息文本，文本框取内容，列表行汇总行内按钮文本
 * @param text      文本框内容；非文本框一律空串
 * @param value     滑块的归一化值 0~1（非滑块为 0），经 mixin accessor 读取
 * @param active    是否可用（原版 {@code active=false} 的按钮点了不会有反应）
 * @param visible   是否绘制
 * @param clickable 是否接受点击（{@code Element.isClickable()}）
 * @param depth     在控件树里的层级，屏幕直接子节点为 0
 */
public record WidgetInfo(
		int index,
		String kind,
		String type,
		String label,
		String text,
		int x,
		int y,
		int width,
		int height,
		double value,
		boolean active,
		boolean visible,
		boolean clickable,
		int depth) {

	/** 中心点 X：按序号或按坐标点击时都从中心命中，避开控件边缘的描边。 */
	public int centerX() {
		return x + width / 2;
	}

	/** 中心点 Y。 */
	public int centerY() {
		return y + height / 2;
	}
}
