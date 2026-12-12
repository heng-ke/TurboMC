package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 原版 HUD 的标题与动作栏读数。
 *
 * <p><b>为什么不反射</b>：这些字段全是 {@code private}，且 Fabric 生产环境只 remap 方法引用、
 * 不 remap 字符串常量——按名字反射在线上必然找不到。accessor mixin 走编译期解析 + 字节码 remap，
 * 字段一旦改名会在构建或启动阶段被 {@code defaultRequire: 1} 拦住，不会静默返回 null。
 * 与同包的 {@code SliderWidgetAccessor}、{@code MinecraftClientAccessor} 是同一套做法。</p>
 *
 * <p><b>为什么连 fade 时间也要</b>：原版判断「标题还在不在屏幕上」用的是
 * {@code title != null && titleRemainTicks > 0}，而剩余量从满值递减到 0 的全过程里，
 * {@code titleRemainTicks} 的含义要配合 {@code titleFadeInTicks / Stay / FadeOut}
 * 才能说清「现在处于淡入、停留还是淡出」。少了这几项，脚本无法区分
 * 「刚开始显示（可直接点）」与「正在淡出（马上消失）」。</p>
 *
 * <p>{@code overlayTinted} 决定动作栏那行字自身的颜色：原版据此把文字算成红色系
 * （{@code MathHelper.hsvToArgb}），用于「命令被拒绝」一类提示，而不是给文字加背景。
 * 它与文本内容无关，但决定玩家看到的观感，一并暴露。</p>
 */
@Mixin(InGameHud.class)
public interface InGameHudAccessor {
	/** 屏幕中央的大标题；未播放时为 null。 */
	@Accessor("title")
	Text turbomc$title();

	/** 副标题；未播放时为 null。 */
	@Accessor("subtitle")
	Text turbomc$subtitle();

	/** 标题剩余 tick；{@code > 0} 且 title 非 null 才会被绘制。 */
	@Accessor("titleRemainTicks")
	int turbomc$titleRemainTicks();

	/** 标题淡入 tick。 */
	@Accessor("titleFadeInTicks")
	int turbomc$titleFadeInTicks();

	/** 标题停留 tick。 */
	@Accessor("titleStayTicks")
	int turbomc$titleStayTicks();

	/** 标题淡出 tick。 */
	@Accessor("titleFadeOutTicks")
	int turbomc$titleFadeOutTicks();

	/** 动作栏（物品栏上方那一行）；未播放时为 null。 */
	@Accessor("overlayMessage")
	Text turbomc$overlayMessage();

	/** 动作栏剩余 tick；{@code > 0} 且 overlayMessage 非 null 才会被绘制。 */
	@Accessor("overlayRemaining")
	int turbomc$overlayRemaining();

	/** 动作栏是否为淡红背景（原版的「操作被拒绝」提示）。 */
	@Accessor("overlayTinted")
	boolean turbomc$overlayTinted();
}
