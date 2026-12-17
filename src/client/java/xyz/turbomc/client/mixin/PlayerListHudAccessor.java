package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.PlayerListHud;
import net.minecraft.text.Text;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读取 Tab 列表的 header/footer/visible 私有字段（不维护镜像状态；header/footer 为单个 Text，多行由调用方拆分）。 */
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
