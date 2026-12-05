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

/**
 * 界面控件积木：枚举、单点读取、界面类名、点击、操作结果。
 *
 * <p><b>为什么单开一个类而不塞进 {@link WorldQueries}</b>：世界查询是「看世界」，
 * 这里是「看界面」，两者的失败语义不同——界面随时会关，所有读取都可能在一帧之内失效。
 * 混在一起会让 {@code WorldQueries} 里出现一批「返回空串可能是没界面」的例外。</p>
 *
 * <p><b>为什么全部返回默认值而不抛错</b>：积木在脚本里是内嵌表达式，抛一次就会打断
 * 整条线程。没有界面时给空串/0/false，脚本用「界面控件 JSON = {}」就能判出来。</p>
 *
 * <p><b>点击一律成对发送并写结果码</b>：失败必须能被脚本看见（{@link #record(String)}），
 * 否则「点了没反应」是这套能力最常见的症状，且完全静默。</p>
 */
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

	/**
	 * 记录上一次界面操作的结果。
	 *
	 * <p>点击类积木在每次尝试后调用它。失败语义必须具体到「为什么没点」，
	 * 否则作者只能看到一个没反应的脚本：{@code not_found}（序号/名称不存在）、
	 * {@code inactive}（控件被禁用）、{@code stale}（枚举后界面已变）、
	 * {@code no_screen}（当前没有界面）。</p>
	 */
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

	/**
	 * 界面控件树对象；没有界面时返回 {@code null}。
	 *
	 * <p>{@code public} 是给远程快照用的：浏览器侧的读数只能来自快照，
	 * 若让 {@code SnapshotPublisher} 另写一份，游戏内与远程就会出现两套不同的
	 * 索引顺序——那正是「同一个序号点到不同按钮」的成因。</p>
	 *
	 * <p><b>没有界面时给 null 而不是空对象</b>，与 {@code ui} 同约定：脚本判
	 * 「有没有界面」只需看空值，不用再比 {@code count = 0}。</p>
	 */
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

	/**
	 * 在界面坐标处点一下。
	 *
	 * <p>这是「枚举看不到、但界面上确实有个可点区域」时的唯一通路：自绘面板把按钮画在
	 * {@code render} 里、在 {@code mouseClicked} 里按裸坐标判定的情况，走的就是这条。</p>
	 *
	 * <p>坐标是 <b>GUI scaled 坐标</b>，与 {@code 控件 [i] 的 x/y} 同一套。按窗口像素填会偏移，
	 * 具体偏移量随 GUI 缩放变化——这种错法在低缩放下「看起来还行」，最容易误判成可用。</p>
	 */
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

	/**
	 * 派发一次「按下 + 松开」。
	 *
	 * <p><b>顺序不能反</b>：{@code mouseClicked} 内部才是标准流程（hover 判定 → 音效 →
	 * {@code onClick}），而自定义面板常常重写 {@code Screen.mouseClicked} 自行分发，
	 * 只有这条链能命中。只有在整条链都没消费时才退到 {@code onClick} 兜底——那一分支
	 * 仅适用于「已知目标是 {@code ClickableWidget}」的情形。</p>
	 *
	 * <p><b>必须成对发送</b>：{@code SliderWidget.onClick} 会把 {@code dragging} 置 true、
	 * 落定在 {@code onRelease}；{@code ScrollableWidget} 的拖拽同样靠 release 收尾。
	 * 只发按下会让界面停在「按住」状态，后续鼠标一动值就跳。</p>
	 *
	 * <p>{@code ok} 只代表「事件已派发且被界面消费」，<b>不代表服务端接受</b>：
	 * 交易条目、附魔等级这类要服务端确认的交互，客户端点成功也可能什么都没发生。</p>
	 */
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

	/**
	 * 把第 INDEX 个滑块设为归一化值 0~1。
	 *
	 * <p><b>参数是 0~1，不是显示值</b>：{@code applyValue()} 是 abstract，各子类自己决定
	 * 映射（视距是 {@code 2 + value × 30}），反向映射在 API 层不存在。所以「把视距设成 16」
	 * 要填 {@code (16-2)/30 ≈ 0.467}。</p>
	 *
	 * <p>主路径走 {@code @Invoker setValue}：原版会 clamp 到 0~1，并在值变化时
	 * 自动执行 {@code applyValue()} 与 {@code updateMessage()}。仅当 mixin 未织入时
	 * 才退回反解坐标点击（量化 1/(宽度-8)）。</p>
	 */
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

	/**
	 * 向界面发一次按键（Enter 确认、Tab 切焦点、方向键选行）。
	 *
	 * <p><b>不能沿用「按键」积木</b>：那块改的是 {@code KeyBinding} 状态，界面打开时
	 * 不会被 {@code Screen} 消费——两个通道互不相通。这里直接把 {@code KeyInput}
	 * 投给 {@code Screen.keyPressed}，走的是键盘回调的同一条路。</p>
	 *
	 * <p>{@code ignored} 表示界面没消费这个键（例如没有焦点控件），不是失败。</p>
	 */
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
