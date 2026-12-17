package xyz.turbomc.client.script.action.gui;

/** 界面节点只读描述：index 仅在当次枚举内有效（重排/滚动后失效），坐标与几何均为 GUI scaled；type 为 button/text_field/slider/checkbox/cycling_button/list/list_entry/label/other。 */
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
