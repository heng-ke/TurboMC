package xyz.turbomc.client.script.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Click;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.ScrollableWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.input.KeyInput;
import net.minecraft.client.input.MouseInput;
import net.minecraft.client.util.InputUtil;
import net.minecraft.util.math.MathHelper;
import xyz.turbomc.client.config.KeyNames;
import xyz.turbomc.client.mixin.SliderWidgetAccessor;
import xyz.turbomc.client.script.action.gui.ScreenWidgets;
import xyz.turbomc.client.script.action.gui.WidgetInfo;
import xyz.turbomc.client.script.runtime.ScriptContext;
import xyz.turbomc.client.script.runtime.ScratchCast;

import java.util.List;
import java.util.Locale;

/** 界面控件积木（枚举/读取/点击/结果）：读取失败返回空串/0/false（界面随时会关，不打断脚本线程），点击结果码经 record() 暴露给脚本。 */
public final class ScreenActions {
	/** 「上次界面操作结果」的初值：还没做过任何界面操作，不能报 ok。 */
	private static final String IDLE = "idle";
	private static volatile String lastResult = IDLE;

	private ScreenActions() {
	}

	public static void registerAll() {
		NativeRegistry.function("screen.widgets_json", ScreenActions::widgetsJson);
		NativeRegistry.function("screen.widget_field", ScreenActions::widgetField);
		NativeRegistry.function("screen.class", ScreenActions::screenClass);
		NativeRegistry.function("screen.widget_result", ScreenActions::widgetResult);
		NativeRegistry.action("action.click_widget", ScreenActions::clickWidget);
		NativeRegistry.action("action.click_widget_label", ScreenActions::clickWidgetLabel);
		NativeRegistry.action("action.click_gui_at", ScreenActions::clickGuiAt);
		NativeRegistry.action("action.set_widget_text", ScreenActions::setWidgetText);
		NativeRegistry.action("action.set_slider", ScreenActions::setSlider);
		NativeRegistry.action("action.set_scroll", ScreenActions::setScroll);
		NativeRegistry.action("action.gui_key", ScreenActions::guiKey);
	}

	/** 记录上次界面操作结果码：not_found / inactive / stale / no_screen，让失败可被脚本看见。 */
	public static void record(String result) {
		lastResult = result == null || result.isEmpty() ? IDLE : result;
	}

	/**
	 * 界面控件 JSON：{@code {class, scroll, max_scroll, count, widgets[]}}。
	 *
	 * <p>返回对象而不是数组，是为了把「界面级」的四个值一并带出来。{@code screen_json}
	 * 用的也是对象形态，两处一致。没有界面时给 {@code {}}——与 {@code screen_json} 同约定。</p>
	 */
	private static Object widgetsJson(ScriptContext ctx, Object[] args) {
		JsonObject gui = guiObject(handle(ctx));
		return gui == null ? "{}" : JsonText.stringify(gui);
	}

	/** 界面控件树；无界面返回 null；public 供远程快照复用，避免两套枚举索引不一致。 */
	public static JsonObject guiObject(MinecraftClient client) {
		if (client == null || client.currentScreen == null) {
			return null;
		}
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		ScrollableWidget scrollable = ScreenWidgets.scrollableOf(client);

		JsonObject root = new JsonObject();
		root.addProperty("class", screenClassName(client));
		root.addProperty("scroll", scrollable == null ? 0d : scrollable.getScrollY());
		root.addProperty("max_scroll", scrollable == null ? 0d : scrollable.getMaxScrollY());
		root.addProperty("count", nodes.size());
		// 结果码随界面一起进快照：浏览器侧读不到 Java 的静态字段，而「上次操作怎么了」
		// 恰恰是脚本判断要不要重试的唯一依据，必须能同步读到。
		root.addProperty("result", lastResult);
		JsonArray widgets = new JsonArray();
		for (ScreenWidgets.Node node : nodes) {
			widgets.add(widgetObject(node.info()));
		}
		root.add("widgets", widgets);
		return root;
	}

	/**
	 * 「控件 [INDEX] 的 [FIELD]」：单点读取，对应 {@code slot_field} 的位置。
	 *
	 * <p>JSON 块负责遍历与调试，这块负责脚本里的一次取值——每次解析 JSON 才能读一个字段
	 * 的写法没人愿意用。索引越界或没有界面时给该字段的默认值，与 {@code slot_field}
	 * 越界给空串/0 的约定一致。</p>
	 */
	private static Object widgetField(ScriptContext ctx, Object[] args) {
		String field = args.length > 1
				? ScratchCast.toString(args[1]).trim().toLowerCase(Locale.ROOT) : "type";
		ScreenWidgets.Node node = nodeAt(ctx, args);
		if (node == null) {
			return defaultFor(field);
		}
		WidgetInfo info = node.info();
		return switch (field) {
			case "label" -> info.label();
			case "text" -> info.text();
			case "kind" -> info.kind();
			case "x" -> (double) info.x();
			case "y" -> (double) info.y();
			case "width" -> (double) info.width();
			case "height" -> (double) info.height();
			case "depth" -> (double) info.depth();
			case "value" -> info.value();
			case "active" -> info.active();
			case "visible" -> info.visible();
			case "clickable" -> info.clickable();
			default -> info.type();
		};
	}

	/** 当前界面的简单类名；没有界面给空串。 */
	private static Object screenClass(ScriptContext ctx, Object[] args) {
		return screenClassName(handle(ctx));
	}

	/** 上次界面操作的结果；还没操作过给 {@code idle}。 */
	private static Object widgetResult(ScriptContext ctx, Object[] args) {
		return lastResult;
	}

	/**
	 * 点击第 INDEX 个控件。
	 *
	 * <p><b>为什么每次点击都重新枚举</b>：INDEX 只在枚举当帧内有效，界面一重排
	 * （搜索过滤、换页、窗口缩放）或列表一滚动，同一个序号就指向别的控件，而且不会报错。
	 * 重新枚举至少能保证「点的是此刻这个位置上的东西」；跨帧定位必须改用名称版。</p>
	 */
	private static void clickWidget(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		Screen screen = client == null ? null : client.currentScreen;
		if (screen == null) {
			record("no_screen");
			return;
		}
		int index = (int) Math.round(ScratchCast.toNumber(args.length > 0 ? args[0] : 0));
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		if (index < 0 || index >= nodes.size()) {
			record("not_found");
			return;
		}
		dispatch(screen, nodes.get(index), 0);
	}

	/**
	 * 点击第一个名字匹配的控件。
	 *
	 * <p>匹配规则见 {@link ScreenWidgets#matches}（去格式码、忽略大小写、包含）。
	 * 命中但被禁用的控件会报 {@code inactive} 而不是 {@code not_found}——
	 * 两者对作者的意义完全不同：前者是「存在但当时不可用」，后者是「根本没这个控件」。</p>
	 */
	private static void clickWidgetLabel(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		Screen screen = client == null ? null : client.currentScreen;
		if (screen == null) {
			record("no_screen");
			return;
		}
		String wanted = args.length > 0 ? ScratchCast.toString(args[0]) : "";
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		ScreenWidgets.Node disabled = null;
		for (ScreenWidgets.Node node : nodes) {
			if (!ScreenWidgets.matches(node.info().label(), wanted)) {
				continue;
			}
			if (!node.info().active() || !node.info().visible()) {
				if (disabled == null) {
					disabled = node;
				}
				continue;
			}
			dispatch(screen, node, 0);
			return;
		}
		record(disabled != null ? "inactive" : "not_found");
	}

	/** 在 GUI scaled 坐标点击一下，用于自绘面板的裸坐标点击路径；按窗口像素填会偏移。 */
	private static void clickGuiAt(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		Screen screen = client == null ? null : client.currentScreen;
		if (screen == null) {
			record("no_screen");
			return;
		}
		double x = ScratchCast.toNumber(args.length > 0 ? args[0] : 0);
		double y = ScratchCast.toNumber(args.length > 1 ? args[1] : 0);
		int button = buttonOf(args.length > 2 ? args[2] : "left");
		Click click = new Click(x, y, new MouseInput(button, 0));
		screen.mouseClicked(click, false);
		screen.mouseReleased(click);
		record("ok");
	}

	/** 成对派发「按下 + 松开」（顺序不能反，保证自定义面板与 SliderWidget/ScrollableWidget 正常收尾）；ok 只表示事件已派发并被消费，不代表服务端接受。 */
	private static void dispatch(Screen screen, ScreenWidgets.Node node, int button) {
		WidgetInfo info = node.info();
		if (!info.active() || !info.visible()) {
			record("inactive");
			return;
		}
		Click click = new Click(info.centerX(), info.centerY(), new MouseInput(button, 0));
		boolean consumed = screen.mouseClicked(click, false);
		screen.mouseReleased(click);
		if (!consumed && node.element() instanceof ClickableWidget widget && widget.active) {
			widget.onClick(click, false);
		}
		record("ok");
	}

	/** 按钮名 → 原版按钮号；拼错按左键处理（与「点击槽位」的容错口径一致）。 */
	private static int buttonOf(Object raw) {
		String name = ScratchCast.toString(raw).trim().toLowerCase(Locale.ROOT);
		return switch (name) {
			case "right" -> 1;
			case "middle" -> 2;
			default -> 0;
		};
	}

	/**
	 * 把第 INDEX 个控件的文字设为 TEXT，仅对输入框有效。
	 *
	 * <p><b>写完要回读比对</b>：输入框可能带 predicate 或 formatter（「只允许数字」
	 * 「自动补全资源名」），{@code setText} 会被静默改写或拒绝。不回读的话，
	 * 脚本只能看到「设置了但界面没变」，而这是最贵的一类故障。</p>
	 */
	private static void setWidgetText(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		if (client == null || client.currentScreen == null) {
			record("no_screen");
			return;
		}
		int index = (int) Math.round(ScratchCast.toNumber(args.length > 0 ? args[0] : 0));
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		if (index < 0 || index >= nodes.size()) {
			record("not_found");
			return;
		}
		if (!(nodes.get(index).element() instanceof TextFieldWidget field)) {
			record("not_supported");
			return;
		}
		if (!field.active) {
			record("inactive");
			return;
		}
		String text = args.length > 1 ? ScratchCast.toString(args[1]) : "";
		field.setText(text);
		field.setCursorToEnd(true);
		record(field.getText().equals(text) ? "ok" : "rejected");
	}

	/** 把第 INDEX 个滑块设为归一化值 0~1（不是显示值）；主路径走 setValue 并连带 applyValue/updateMessage，mixin 未织入时退回坐标点击。 */
	private static void setSlider(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		if (client == null || client.currentScreen == null) {
			record("no_screen");
			return;
		}
		int index = (int) Math.round(ScratchCast.toNumber(args.length > 0 ? args[0] : 0));
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		if (index < 0 || index >= nodes.size()) {
			record("not_found");
			return;
		}
		if (!(nodes.get(index).element() instanceof SliderWidget slider)) {
			record("not_supported");
			return;
		}
		if (!slider.active) {
			record("inactive");
			return;
		}
		double value = MathHelper.clamp(ScratchCast.toNumber(args.length > 1 ? args[1] : 0), 0d, 1d);
		if (slider instanceof SliderWidgetAccessor accessor) {
			accessor.turbomc$setValue(value);
		} else {
			// 兜底：反解点击坐标。量化到像素网格，但仍是原版完整路径。
			int clickX = slider.getX() + 4 + (int) Math.round(value * (slider.getWidth() - 8));
			Click click = new Click(clickX, slider.getY() + slider.getHeight() / 2,
					new MouseInput(0, 0));
			slider.onClick(click, false);
			// onClick 把 active 写进了 dragging，必须 release 收尾，否则后续鼠标一动值就跳
			client.currentScreen.mouseReleased(click);
		}
		record("ok");
	}

	/**
	 * 把界面里的滚动容器定位到 Y（绝对像素）。
	 *
	 * <p>用 {@code setScrollY} 而不是模拟滚轮：滚轮每次的位移量由各控件自己决定
	 * （{@code getDeltaYPerScroll}），跨界面不一致，脚本没法算出「滚几格到第 20 行」。</p>
	 */
	private static void setScroll(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		if (client == null || client.currentScreen == null) {
			record("no_screen");
			return;
		}
		ScrollableWidget scrollable = ScreenWidgets.scrollableOf(client);
		if (scrollable == null) {
			record("not_supported");
			return;
		}
		double y = MathHelper.clamp(ScratchCast.toNumber(args.length > 0 ? args[0] : 0),
				0d, scrollable.getMaxScrollY());
		scrollable.setScrollY(y);
		record("ok");
	}

	/** 向界面发一次按键（KeyInput 交给 Screen.keyPressed，与「按键」积木的 KeyBinding 通道不同）；ignored 表示界面未消费。 */
	private static void guiKey(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		if (client == null || client.currentScreen == null) {
			record("no_screen");
			return;
		}
		String raw = args.length > 0 ? ScratchCast.toString(args[0]) : "";
		InputUtil.Key physical = InputUtil.fromTranslationKey(KeyNames.toTranslationKey(raw));
		if (physical == InputUtil.UNKNOWN_KEY) {
			record("not_found");
			return;
		}
		KeyInput key = new KeyInput(physical.getCode(), 0, 0);
		boolean consumed = client.currentScreen.keyPressed(key);
		client.currentScreen.keyReleased(key);
		record(consumed ? "ok" : "ignored");
	}

	private static JsonObject widgetObject(WidgetInfo info) {
		JsonObject item = new JsonObject();
		item.addProperty("i", info.index());
		item.addProperty("kind", info.kind());
		item.addProperty("type", info.type());
		item.addProperty("label", info.label());
		item.addProperty("text", info.text());
		item.addProperty("x", info.x());
		item.addProperty("y", info.y());
		item.addProperty("w", info.width());
		item.addProperty("h", info.height());
		item.addProperty("value", info.value());
		item.addProperty("active", info.active());
		item.addProperty("visible", info.visible());
		item.addProperty("clickable", info.clickable());
		item.addProperty("depth", info.depth());
		return item;
	}

	/** 取第 INDEX 个节点；越界或没有界面返回 {@code null}。 */
	private static ScreenWidgets.Node nodeAt(ScriptContext ctx, Object[] args) {
		MinecraftClient client = handle(ctx);
		if (client == null) {
			return null;
		}
		List<ScreenWidgets.Node> nodes = ScreenWidgets.collect(client);
		int index = (int) Math.round(ScratchCast.toNumber(args.length > 0 ? args[0] : 0));
		if (index < 0 || index >= nodes.size()) {
			return null;
		}
		return nodes.get(index);
	}

	/**
	 * 字段缺省值。数值给 0、布尔给 false、文本给空串——与 {@code slot_field} 的越界行为
	 * 同一口径。注意 {@code active} 缺省为 false 是刻意的：读不到就当作「不可用」，
	 * 比默认 true 更安全（脚本据此跳过点击）。
	 */
	private static Object defaultFor(String field) {
		return switch (field) {
			case "x", "y", "width", "height", "depth", "value" -> 0d;
			case "active", "visible", "clickable" -> false;
			default -> "";
		};
	}

	/**
	 * 界面类名。取简单类名，不泄漏包名；匿名类简单名为空，向父类回溯，
	 * 全空时给 {@code unknown}（正常不会发生）。
	 */
	private static String screenClassName(MinecraftClient client) {
		if (client == null || client.currentScreen == null) {
			return "";
		}
		Class<?> type = client.currentScreen.getClass();
		while (type != null) {
			String simple = type.getSimpleName();
			if (!simple.isEmpty()) {
				return simple;
			}
			type = type.getSuperclass();
		}
		return "unknown";
	}

	private static MinecraftClient handle(ScriptContext ctx) {
		return (MinecraftClient) ctx.handle();
	}
}
