package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.PlayerListHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Tab 列表的页眉 / 页脚 / 可见标志。
 *
 * <p>三个都是 {@code private}，而公开方法只有 setter（{@code setHeader} / {@code setFooter} /
 * {@code setVisible}，供服务端包与按键驱动）。读不到就只剩「自己维护镜像状态」一条路，
 * 那是必然漂移的做法，所以这里统一用 accessor 取真值。</p>
 *
 * <p><b>{@code visible} 不能靠「有没有按住 Tab」推断</b>：原版把这个状态缓存在字段里，
 * 按键与服务端包都会写它，只看按键会漏掉「服务端已让它常显」这一类。</p>
 *
 * <p>{@code header} / {@code footer} 是<b>单个 Text</b>，多行内容靠换行符分段——
 * 拆行交给调用方，这里只给原值，避免在两处各写一份拆行规则。</p>
 */
@Mixin(PlayerListHud.class)
public interface PlayerListHudAccessor {
	/** Tab 列表页眉；服务端没设时为 null。 */
	@Accessor("header")
	Text turbomc$header();

	/** Tab 列表页脚；服务端没设时为 null。 */
	@Accessor("footer")
	Text turbomc$footer();

	/** 列表此刻是否在屏幕上（按住 Tab 或服务端开启常显）。 */
	@Accessor("visible")
	boolean turbomc$visible();
}
