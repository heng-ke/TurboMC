package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.BossBarHud;
import net.minecraft.client.gui.hud.ClientBossBar;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;
import java.util.UUID;

/** 读取 Boss 栏列表：bossBars 为包级私有，原样返回 map 以保持渲染顺序（「第 i 条」要与屏幕第 i 行一致）。 */
@Mixin(BossBarHud.class)
public interface BossBarHudAccessor {
	/** UUID → 客户端 Boss 栏；迭代顺序 = 屏幕自上而下的绘制顺序。 */
	@Accessor("bossBars")
	Map<UUID, ClientBossBar> turbomc$bossBars();
}
