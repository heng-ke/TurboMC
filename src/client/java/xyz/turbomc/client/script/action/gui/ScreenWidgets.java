package xyz.turbomc.client.script.action.gui;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.Element;
import net.minecraft.client.gui.ParentElement;
import net.minecraft.client.gui.ScreenRect;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.CheckboxWidget;
import net.minecraft.client.gui.widget.ClickableWidget;
import net.minecraft.client.gui.widget.CyclingButtonWidget;
import net.minecraft.client.gui.widget.EntryListWidget;
import net.minecraft.client.gui.widget.ScrollableWidget;
import net.minecraft.client.gui.widget.SliderWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.gui.widget.TextWidget;
import net.minecraft.client.gui.widget.Widget;
import net.minecraft.text.Text;
import xyz.turbomc.client.config.TurboMCConfig;
import xyz.turbomc.client.mixin.SliderWidgetAccessor;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * 界面控件树的枚举：把 {@code Screen} 的 {@code children()} 递归摊平成一份节点表。
 *
 * <p><b>为什么能这么做</b>：1.21.11 的 {@code Screen} 实现 {@code ParentElement}，
 * {@code children()} 与几何读取全在 public API 上，不需要 access widener，也不需要反射。
 * {@code EntryListWidget} 也是 {@code ParentElement}，它的行会作为节点出现，
 * 行内按钮则通过 {@code Widget.forEachChild} 汇总成行的名字。</p>
 *
 * <p><b>为什么屏幕自身不算节点</b>：脚本要的是「第 0 个控件」，不是「第 0 个是屏幕本身」。
 * 把 Screen 计入会让所有索引偏移一位，而偏移这种错误在脚本里表现为「点了旁边的按钮」，
 * 极难排查。</p>
 *
 * <p><b>索引不跨帧</b>：见 {@link WidgetInfo} 的说明。这里刻意不做缓存——缓存会让
 * 「明明枚举过却点错」这种症状带上一个隐式状态来源，比不缓存更难查。</p>
 */
public final class ScreenWidgets {
	/** 单次枚举的节点上限。异常界面（深树、循环 children）不该把这一帧拖死。 */
	public static final int MAX_WIDGETS = 2048;
	/** 递归深度上限。控件树正常不超过 3 层；超过说明遇到了自引用或异常结构。 */
	public static final int MAX_DEPTH = 4;

	/**
	 * 枚举结果的一项：描述 + 原始元素。
	 *
	 * <p>元素引用只为批 2 的点击保留——按类别分发需要拿到 {@code EntryListWidget}
	 * 与行对象本身，光有几何不够。批 1 只读，用不到它。</p>
	 */
	public record Node(WidgetInfo info, Element element) {
	}

	private ScreenWidgets() {
	}

	/** 当前界面的节点表；没有界面时给空表（不是 null，调用方不必判空两次）。 */
	public static List<Node> collect(MinecraftClient client) {
		List<Node> out = new ArrayList<>();
		if (client == null || client.currentScreen == null) {
			return out;
		}
		for (Element child : client.currentScreen.children()) {
			walk(child, 0, false, out);
		}
		return out;
	}

	/**
	 * @param listRow 该节点是否为滚动列表的一行。行对象是 {@code EntryListWidget.Entry}
	 *                这个 <b>protected 内部类</b>，编译期不可见，所以只能由「父容器是
	 *                {@code EntryListWidget}」推出来，不能靠 {@code instanceof}。
	 */
	private static void walk(Element element, int depth, boolean listRow, List<Node> out) {
		if (element == null || out.size() >= MAX_WIDGETS) {
			return;
		}
		out.add(new Node(describe(element, out.size(), depth, listRow), element));
		// 深度到顶就停：既防异常结构，也避免把滚动列表的每一行内部再展开成几十个节点，
		// 那会让索引表长到没人愿意读。
		if (depth >= MAX_DEPTH) {
			return;
		}
		// 行内按钮不在 children() 树里：Entry 只实现 Element + Widget，行里的按钮通过
		// forEachChild 注册。不展开这一层，「上移/下移」这类按钮就点不到。
		// 自引用要挡掉——部分实现的 forEachChild 会把自己也 accept 一遍。
		if (listRow && element instanceof Widget widget) {
			widget.forEachChild(child -> {
				if (child != element) {
					walk(child, depth + 1, false, out);
				}
			});
		}
		if (element instanceof ParentElement parent) {
			boolean childrenAreRows = element instanceof EntryListWidget<?>;
			for (Element child : parent.children()) {
				walk(child, depth + 1, childrenAreRows, out);
			}
		}
	}

	private static WidgetInfo describe(Element element, int index, int depth, boolean listRow) {
		int[] box = geometry(element);
		// 非 ClickableWidget 没有 active/visible 概念，给 true 而不是 false：
		// false 会让「可选目标」的筛选把它们全排除掉。
		boolean active = true;
		boolean visible = true;
		if (element instanceof ClickableWidget widget) {
			active = widget.active;
			visible = widget.visible;
		}
		// 双 instanceof 而不是强转：mixin 未织入时（例如某些非客户端环境）不该抛 ClassCast，
		// 只让 value 退化成 0。真正的织入失败会在启动阶段由 defaultRequire 报出来。
		double value = 0d;
		if (element instanceof SliderWidget slider && slider instanceof SliderWidgetAccessor accessor) {
			value = accessor.turbomc$value();
		}
		return new WidgetInfo(
				index,
				listRow ? "list_entry" : "widget",
				listRow ? "list_entry" : typeOf(element),
				labelOf(element, listRow),
				textOf(element),
				box[0],
				box[1],
				box[2],
				box[3],
				value,
				active,
				visible,
				element.isClickable(),
				depth);
	}

	/**
	 * 几何：优先 {@code Widget} 的四件套；否则退回 {@code Element.getNavigationFocus()}。
	 *
	 * <p>两种来源都是 GUI scaled 坐标，可以直接交给 {@code Click} 构造，
	 * 不需要按窗口像素换算。</p>
	 */
	private static int[] geometry(Element element) {
		if (element instanceof Widget widget) {
			return new int[]{widget.getX(), widget.getY(), widget.getWidth(), widget.getHeight()};
		}
		ScreenRect rect = element.getNavigationFocus();
		if (rect != null) {
			return new int[]{rect.getLeft(), rect.getTop(), rect.width(), rect.height()};
		}
		return new int[]{0, 0, 0, 0};
	}

	/**
	 * 归一化类型。
	 *
	 * <p>判断顺序不能乱：{@code TextFieldWidget}、{@code SliderWidget} 都是
	 * {@code ClickableWidget} 的子类，先判父类会把它们全归成 other。同理
	 * {@code EntryListWidget} 要先于 {@code ClickableWidget}，而行要先于列表。</p>
	 *
	 * <p>未知类型回退到简单类名小写：它是不稳定 id（生产环境是 intermediary 名），
	 * 但比一律 other 有用——至少能看出「这里有个我没归类的控件」。空名回退 other。</p>
	 */
	public static String typeOf(Element element) {
		if (element instanceof TextFieldWidget) {
			return "text_field";
		}
		if (element instanceof SliderWidget) {
			return "slider";
		}
		if (element instanceof CheckboxWidget) {
			return "checkbox";
		}
		if (element instanceof CyclingButtonWidget<?>) {
			return "cycling_button";
		}
		if (element instanceof ButtonWidget) {
			return "button";
		}
		if (element instanceof EntryListWidget<?>) {
			return "list";
		}
		if (element instanceof TextWidget) {
			return "label";
		}
		if (element instanceof ClickableWidget) {
			return "other";
		}
		String simple = element.getClass().getSimpleName();
		return simple.isEmpty() ? "other" : simple.toLowerCase(Locale.ROOT);
	}

	/** 文本框内容；其余一律空串（不要拿 message 冒充内容）。 */
	private static String textOf(Element element) {
		if (element instanceof TextFieldWidget field) {
			String text = field.getText();
			return text == null ? "" : text;
		}
		return "";
	}

	/**
	 * 人能读的名字。
	 *
	 * <p>三级取值的第一级就在这里：控件取消息文本，文本框取内容（消息通常为空，
	 * 取内容才让人认得出这是「搜索框」），列表行汇总行内按钮的文本——
	 * 行对象自己不是 {@code ClickableWidget}，名字只存在于它注册的子控件里。</p>
	 *
	 * <p>第二级（反射扫 {@code Text}/{@code String} 字段）留给配置项 {@code guiReflectLabels}，
	 * 默认关闭：纯自绘行才需要它，而它可能取到无关字段。</p>
	 */
	public static String labelOf(Element element, boolean listRow) {
		String text = textOf(element);
		if (!text.isEmpty()) {
			return text;
		}
		// 行对象不是 ClickableWidget，名字只存在于它注册的子控件里，用 forEachChild 汇总。
		// 这样既不必引用 Entry 那个 protected 内部类，也能顺带拿到行内按钮（如「上移/下移」）。
		if (listRow && element instanceof Widget widget) {
			StringBuilder out = new StringBuilder();
			widget.forEachChild(child -> {
				Text message = child.getMessage();
				if (message == null) {
					return;
				}
				String line = message.getString();
				if (line.isEmpty()) {
					return;
				}
				if (!out.isEmpty()) {
					out.append(" | ");
				}
				out.append(line);
			});
			if (!out.isEmpty()) {
				return out.toString();
			}
			// 行内没有可读文本：纯自绘行把文字存在自己的字段里，只能按类型扫（默认关闭）。
			return TurboMCConfig.get().guiReflectLabels ? reflectedLabel(element) : "";
		}
		if (element instanceof ClickableWidget widget) {
			Text message = widget.getMessage();
			return message == null ? "" : message.getString();
		}
		return "";
	}

	/**
	 * 名称匹配：去格式码、去首尾空白、忽略大小写、包含。
	 *
	 * <p>用包含而不是相等，是因为控件文本常带状态后缀（「音量：50%」）。但这也意味着
	 * 「确定」会命中「确定并退出」——调用方按枚举顺序取第一个命中项，作者要更精确时
	 * 应改用序号。</p>
	 */
	public static boolean matches(String label, String wanted) {
		String needle = stripFormatting(wanted).trim();
		if (needle.isEmpty()) {
			return false;
		}
		return stripFormatting(label).trim().toLowerCase(Locale.ROOT)
				.contains(needle.toLowerCase(Locale.ROOT));
	}

	/** 已解析的标签字段缓存：按类缓存，避免每帧重扫字段表。 */
	private static final Map<Class<?>, Field> LABEL_FIELDS = new WeakHashMap<>();

	/**
	 * 反射读列表行的文本（配置项 {@code guiReflectLabels}，默认关闭）。
	 *
	 * <p><b>按类型扫，不按名字找</b>：Fabric 生产环境只 remap 方法引用、不 remap 字符串，
	 * 按字段名 {@code getDeclaredField("label")} 在线上必然失败；而
	 * {@code getDeclaredFields()} 拿到的对象虽然名字是 intermediary，<b>类型引用</b>
	 * 仍会被正确 remap——这条路径才是可用的。</p>
	 *
	 * <p>命中率不保证：行可能把文本拆成多段、或直接在 {@code render} 里拼字符串。
	 * 取不到就返回空串，「按名字选行」退化成「按序号选行」，不影响其它积木。</p>
	 */
	private static String reflectedLabel(Element element) {
		Field field = LABEL_FIELDS.computeIfAbsent(element.getClass(), ScreenWidgets::findLabelField);
		if (field == null) {
			return "";
		}
		try {
			Object value = field.get(element);
			if (value instanceof Text text) {
				return text.getString();
			}
			return value instanceof String string ? string : "";
		} catch (IllegalAccessException | RuntimeException e) {
			// 强封装或访问失败：放弃这一行，不给整块积木抛错
			return "";
		}
	}

	/**
	 * 找第一个 {@code Text} 或 {@code String} 类型的实例字段。
	 *
	 * <p>沿父类链往上找：行类常把文本放在父类里。静态字段要跳过（{@code static final}
	 * 的默认标签会命中所有实例，读出来是同一个值，比空串更误导）。</p>
	 */
	private static Field findLabelField(Class<?> type) {
		for (Class<?> current = type; current != null && current != Object.class;
				current = current.getSuperclass()) {
			for (Field field : current.getDeclaredFields()) {
				if (Modifier.isStatic(field.getModifiers())) {
					continue;
				}
				Class<?> kind = field.getType();
				if (kind != Text.class && kind != String.class) {
					continue;
				}
				try {
					field.setAccessible(true);
					return field;
				} catch (RuntimeException e) {
					// 该字段不可读，整体放弃：继续找下一个只会读到更无关的字段
					return null;
				}
			}
		}
		return null;
	}

	/** 去掉 {@code §x} 格式码：文本里带颜色时，直接比会永远匹配不上。 */
	public static String stripFormatting(String raw) {
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder(raw.length());
		for (int i = 0; i < raw.length(); i++) {
			char c = raw.charAt(i);
			if (c == '\u00a7') {
				i++;
				continue;
			}
			out.append(c);
		}
		return out.toString();
	}

	/**
	 * 界面里第一个滚动容器（深度优先）。
	 *
	 * <p>{@code Screen} 本身不是 {@code ScrollableWidget}，滚动能力挂在它的子控件上，
	 * 所以必须往下找。给「界面滚动到 [Y]」与 JSON 里的 {@code scroll} 字段共用。</p>
	 */
	public static ScrollableWidget scrollableOf(MinecraftClient client) {
		if (client == null || client.currentScreen == null) {
			return null;
		}
		for (Element child : client.currentScreen.children()) {
			ScrollableWidget found = findScrollable(child);
			if (found != null) {
				return found;
			}
		}
		return null;
	}

	private static ScrollableWidget findScrollable(Element element) {
		if (element instanceof ScrollableWidget scrollable) {
			return scrollable;
		}
		if (element instanceof ParentElement parent) {
			for (Element child : parent.children()) {
				ScrollableWidget found = findScrollable(child);
				if (found != null) {
					return found;
				}
			}
		}
		return null;
	}
}
