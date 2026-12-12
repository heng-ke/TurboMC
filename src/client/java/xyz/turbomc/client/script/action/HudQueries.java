package xyz.turbomc.client.script.action;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.hud.BossBarHud;
import net.minecraft.client.gui.hud.ClientBossBar;
import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.client.gui.hud.PlayerListHud;
import net.minecraft.entity.boss.BossBar;
import net.minecraft.text.Text;
import xyz.turbomc.client.mixin.BossBarHudAccessor;
import xyz.turbomc.client.mixin.InGameHudAccessor;
import xyz.turbomc.client.mixin.PlayerListHudAccessor;
import xyz.turbomc.client.script.runtime.ScriptContext;
import xyz.turbomc.client.script.runtime.ScratchCast;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 原版 HUD 文字读取：标题 / 副标题 / 动作栏 / Boss 栏 / Tab 页眉页脚。
 *
 * <p>与 {@link WorldQueries} 的分工：那边读「世界与界面状态」，这里读「叠在画面上的那层字」。
 * 两者失败语义不同——世界随时在，HUD 上的字是**播完就没**的，所以这里每个分块都自带
 * 「此刻是否真的在屏幕上」的判定，而不只是「数据存不存在」。</p>
 *
 * <p><b>可见性三层，缺一不可</b>：</p>
 * <ol>
 *   <li>{@code client.options.hudHidden}（F1）：为真时原版 {@code InGameHud.render} 直接跳过
 *       标题、动作栏、Boss 栏、Tab、侧边记分板与聊天；</li>
 *   <li>分块自身条件：标题 {@code title != null && titleRemainTicks > 0}、动作栏
 *       {@code overlayMessage != null && overlayRemaining > 0}；</li>
 *   <li>Tab 列表另有 {@code PlayerListHud.visible}（按住 Tab 或服务端常显）。</li>
 * </ol>
 *
 * <p><b>单点积木给「屏幕上的字」，不是「内存里的字」</b>：不可见时文本返回空串。
 * 这与 {@code 控件 [i] 的 [可用]} 缺省 false 是同一条取舍——宁可让脚本读到空、
 * 由它判「没显示」，也不要读到一串屏幕上根本没有的文字然后据此点错。
 * 需要原始值时读 {@code HUD 快照}，那里是数据原貌加 {@code visible} 标记。</p>
 *
 * <p><b>不覆盖什么</b>：客户端模组自绘的 HUD 没有统一数据源，读不到；资源包私有区字符
 * 拼出的「字符画」能拿到码点但拿不到语义。这两类需要别的机制（拦截文本绘制或 OCR）。</p>
 */
public final class HudQueries {
	/** 标题/动作栏的 tick 换算：原版 20 tick = 1 秒。 */
	private static final double TICKS_PER_SECOND = 20.0;

	private HudQueries() {
	}

	public static void registerAll() {
		NativeRegistry.function("hud.json", HudQueries::hudJson);
		NativeRegistry.function("hud.field", HudQueries::hudField);
		NativeRegistry.function("hud.bossbar_count", HudQueries::bossbarCount);
		NativeRegistry.function("hud.bossbar_field", HudQueries::bossbarField);
		NativeRegistry.function("hud.match", HudQueries::match);
	}

	/**
	 * HUD 快照：{@code {visible, title, actionbar, bossbars, tab}}。
	 *
	 * <p>顶层 {@code visible} 是 F1 的全局开关；各分块另有自己的 {@code visible}，
	 * 所以「整块在不在屏幕上」不需要脚本自己乘两个条件。</p>
	 */
	public static JsonObject hudSnapshot(MinecraftClient client) {
		JsonObject out = new JsonObject();
		boolean visible = visible(client);
		out.addProperty("visible", visible);

		InGameHud hud = client == null ? null : client.inGameHud;
		InGameHudAccessor access = (InGameHudAccessor) hud;

		// ---- 标题 / 副标题 ----
		Text title = access == null ? null : access.turbomc$title();
		Text subtitle = access == null ? null : access.turbomc$subtitle();
		int titleTicks = access == null ? 0 : access.turbomc$titleRemainTicks();
		boolean titleShown = visible && title != null && titleTicks > 0;
		JsonObject titleObject = new JsonObject();
		titleObject.addProperty("text", titleShown ? plain(title) : "");
		titleObject.addProperty("subtitle", titleShown ? plain(subtitle) : "");
		titleObject.addProperty("ticks", titleShown ? titleTicks : 0);
		titleObject.addProperty("fade_in", access == null ? 0 : access.turbomc$titleFadeInTicks());
		titleObject.addProperty("stay", access == null ? 0 : access.turbomc$titleStayTicks());
		titleObject.addProperty("fade_out", access == null ? 0 : access.turbomc$titleFadeOutTicks());
		titleObject.addProperty("visible", titleShown);
		out.add("title", titleObject);

		// ---- 动作栏 ----
		Text overlay = access == null ? null : access.turbomc$overlayMessage();
		int overlayTicks = access == null ? 0 : access.turbomc$overlayRemaining();
		boolean actionbarShown = visible && overlay != null && overlayTicks > 0;
		JsonObject actionbarObject = new JsonObject();
		actionbarObject.addProperty("text", actionbarShown ? plain(overlay) : "");
		actionbarObject.addProperty("ticks", actionbarShown ? overlayTicks : 0);
		actionbarObject.addProperty("tinted", access != null && access.turbomc$overlayTinted());
		actionbarObject.addProperty("visible", actionbarShown);
		out.add("actionbar", actionbarObject);

		// ---- Boss 栏：多条，顺序即屏幕自上而下 ----
		JsonArray bars = new JsonArray();
		if (visible) {
			for (ClientBossBar bar : bossBars(hud)) {
				JsonObject item = new JsonObject();
				item.addProperty("name", plain(bar.getName()));
				item.addProperty("percent", (double) bar.getPercent());
				item.addProperty("color", lower(bar.getColor()));
				item.addProperty("style", lower(bar.getStyle()));
				bars.add(item);
			}
		}
		out.add("bossbars", bars);

		// ---- Tab 页眉页脚：原版是单个 Text，多行靠换行符分段 ----
		PlayerListHudAccessor list = hud == null ? null : (PlayerListHudAccessor) hud.getPlayerListHud();
		boolean tabShown = visible && list != null && list.turbomc$visible();
		JsonObject tabObject = new JsonObject();
		tabObject.addProperty("visible", tabShown);
		tabObject.add("header", lines(tabShown, list == null ? null : list.turbomc$header()));
		tabObject.add("footer", lines(tabShown, list == null ? null : list.turbomc$footer()));
		out.add("tab", tabObject);

		return out;
	}

	/**
	 * {@code HUD [部分] 的 [字段]}：单点读取，对应 {@code 控件 [i] 的 [字段]} 的位置。
	 *
	 * <p>部分：{@code overall} / {@code title} / {@code subtitle} / {@code actionbar} /
	 * {@code header} / {@code footer}；字段：{@code text} / {@code seconds} / {@code visible}。
	 * 组合无意义或越界时给该字段的默认值（文本空串、数值 0、布尔 false）。</p>
	 */
	private static Object hudField(ScriptContext ctx, Object[] args) {
		JsonObject hud = cached(ctx);
		String part = lower(args.length > 0 ? ScratchCast.toString(args[0]) : "title");
		String field = lower(args.length > 1 ? ScratchCast.toString(args[1]) : "text");
		// 「整体」只回答可见性：整块 HUD 没有文本可读
		if ("overall".equals(part)) {
			return "visible".equals(field) ? hud.get("visible").getAsBoolean() : defaultFor(field);
		}
		JsonObject block = switch (part) {
			case "title", "subtitle" -> hud.getAsJsonObject("title");
			case "actionbar" -> hud.getAsJsonObject("actionbar");
			case "tab_header", "header", "tab_footer", "footer" -> hud.getAsJsonObject("tab");
			default -> null;
		};
		if (block == null) {
			return defaultFor(field);
		}
		// 页眉页脚是数组：文本字段给「按行拼接」的整串（含换行符），与屏幕上看到的段落一致
		if ("header".equals(part) || "tab_header".equals(part)) {
			return tabText(block, field, "header");
		}
		if ("footer".equals(part) || "tab_footer".equals(part)) {
			return tabText(block, field, "footer");
		}
		return switch (field) {
			case "text" -> "subtitle".equals(part)
					? block.get("subtitle").getAsString()
					: block.get("text").getAsString();
			// 副标题与标题同生共死，剩余时间就是标题的剩余时间
			case "seconds" -> Math.round(block.get("ticks").getAsInt() / TICKS_PER_SECOND * 10.0) / 10.0;
			case "visible" -> block.get("visible").getAsBoolean();
			default -> defaultFor(field);
		};
	}

	/** Boss 栏数量；不可见时为 0（屏幕上没有栏）。 */
	private static Object bossbarCount(ScriptContext ctx, Object[] args) {
		return cached(ctx).getAsJsonArray("bossbars").size();
	}

	/**
	 * {@code Boss 栏 [i] 的 [字段]}：1 基，与「记分板第 N 行」一致。
	 *
	 * <p>字段：{@code name} / {@code percent} / {@code color} / {@code style}。
	 * 颜色与样式给受主识别的字符串（{@code pink}、{@code notched_6}），
	 * 不给枚举序号——序号会随原版枚举顺序变化而漂移。</p>
	 */
	private static Object bossbarField(ScriptContext ctx, Object[] args) {
		JsonArray bars = cached(ctx).getAsJsonArray("bossbars");
		int index = args.length > 0 ? (int) Math.floor(ScratchCast.toNumber(args[0])) : 1;
		if (index < 1 || index > bars.size()) {
			return defaultFor(lower(args.length > 1 ? ScratchCast.toString(args[1]) : "name"));
		}
		JsonObject bar = bars.get(index - 1).getAsJsonObject();
		String field = lower(args.length > 1 ? ScratchCast.toString(args[1]) : "name");
		JsonElement value = bar.get(field);
		if (value == null) {
			return defaultFor(field);
		}
		return switch (field) {
			case "percent" -> value.getAsDouble();
			default -> value.getAsString();
		};
	}

	/**
	 * 跨全部 HUD 文本搜关键词，返回首个命中处（标题 → 副标题 → 动作栏 → 页眉 → 页脚 → Boss 栏名）。
	 *
	 * <p>给「看到屏幕上有『剩余 3 秒』就动手」这类写法：它不需要知道那句话出现在哪个分块。
	 * 未命中给空串，与 {@code 记分板含 [关键词] 的行} 同一口径。</p>
	 */
	private static Object match(ScriptContext ctx, Object[] args) {
		String keyword = args.length > 0 ? ScratchCast.toString(args[0]) : "";
		if (keyword.isEmpty()) {
			return "";
		}
		JsonObject hud = cached(ctx);
		for (String text : searchable(hud)) {
			if (text.contains(keyword)) {
				return text;
			}
		}
		return "";
	}

	/** 按屏幕阅读顺序列出全部可见文本。 */
	private static List<String> searchable(JsonObject hud) {
		JsonObject title = hud.getAsJsonObject("title");
		JsonObject actionbar = hud.getAsJsonObject("actionbar");
		JsonObject tab = hud.getAsJsonObject("tab");
		List<String> out = new ArrayList<>();
		addIfPresent(out, title.get("text").getAsString());
		addIfPresent(out, title.get("subtitle").getAsString());
		addIfPresent(out, actionbar.get("text").getAsString());
		addArray(out, tab.getAsJsonArray("header"));
		addArray(out, tab.getAsJsonArray("footer"));
		for (JsonElement item : hud.getAsJsonArray("bossbars")) {
			addIfPresent(out, item.getAsJsonObject().get("name").getAsString());
		}
		return out;
	}

	private static void addIfPresent(List<String> out, String text) {
		if (text != null && !text.isEmpty()) {
			out.add(text);
		}
	}

	private static void addArray(List<String> out, JsonArray array) {
		for (JsonElement item : array) {
			addIfPresent(out, item.getAsString());
		}
	}

	/** Tab 页眉/页脚的单点取值：文本给按行拼接的整串，其余字段给默认值。 */
	private static Object tabText(JsonObject tab, String field, String key) {
		if ("visible".equals(field)) {
			return tab.get("visible").getAsBoolean();
		}
		if (!"text".equals(field)) {
			return defaultFor(field);
		}
		JsonArray lines = tab.getAsJsonArray(key);
		if (lines.isEmpty()) {
			return "";
		}
		StringBuilder out = new StringBuilder();
		for (JsonElement line : lines) {
			if (out.length() > 0) {
				out.append('\n');
			}
			out.append(line.getAsString());
		}
		return out.toString();
	}

	/** 同 tick 内只采一次：与 {@code 记分板快照} 的 {@code ctx.cached} 同一套做法。 */
	private static JsonObject cached(ScriptContext ctx) {
		return (JsonObject) ctx.cached("hud", () -> hudSnapshot((MinecraftClient) ctx.handle()));
	}

	/** 「HUD 快照」积木：把同一份缓存对象序列化成 JSON 文本。 */
	private static Object hudJson(ScriptContext ctx, Object[] args) {
		return JsonText.stringify(cached(ctx));
	}

	/** Boss 栏列表；顺序即渲染顺序，不做任何重排。 */
	private static List<ClientBossBar> bossBars(InGameHud hud) {
		if (hud == null) {
			return List.of();
		}
		BossBarHud bossBarHud = hud.getBossBarHud();
		if (bossBarHud == null) {
			return List.of();
		}
		Map<UUID, ClientBossBar> bars = ((BossBarHudAccessor) bossBarHud).turbomc$bossBars();
		return bars == null || bars.isEmpty() ? List.of() : List.copyOf(bars.values());
	}

	/** 全局可见性：F1 隐藏 HUD 时原版一个 HUD 元素都不画。 */
	private static boolean visible(MinecraftClient client) {
		return client != null && client.world != null && !client.options.hudHidden;
	}

	/** Text → 纯文本（剥 {@code §} 格式码）。 */
	private static String plain(Text text) {
		return text == null ? "" : WorldQueries.stripFormatting(text.getString());
	}

	/** 把页眉页脚拆成行数组；不可见或没有内容时给空数组。 */
	private static JsonArray lines(boolean shown, Text text) {
		JsonArray out = new JsonArray();
		if (!shown || text == null) {
			return out;
		}
		String plain = WorldQueries.stripFormatting(text.getString());
		if (plain.isEmpty()) {
			return out;
		}
		for (String line : plain.split("\n", -1)) {
			out.add(line);
		}
		return out;
	}

	private static String lower(BossBar.Color color) {
		return color == null ? "" : color.name().toLowerCase(Locale.ROOT);
	}

	private static String lower(BossBar.Style style) {
		return style == null ? "" : style.name().toLowerCase(Locale.ROOT);
	}

	private static String lower(String raw) {
		return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
	}

	/** 字段缺省值：与 {@code 控件 [i] 的 [字段]} 越界行为同一口径。 */
	private static Object defaultFor(String field) {
		return switch (field) {
			case "seconds", "percent" -> 0d;
			case "visible" -> false;
			default -> "";
		};
	}
}
