package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.InGameHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 原版 HUD 标题/动作栏读数：用 accessor mixin 而非反射（生产环境只 remap 方法引用），并暴露 fade 时间与 overlayTinted 以区分淡入/停留/淡出与文字颜色。 */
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
