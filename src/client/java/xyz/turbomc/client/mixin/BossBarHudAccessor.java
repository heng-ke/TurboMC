package xyz.turbomc.client.mixin;

import net.minecraft.client.gui.hud.BossBarHud;
import net.minecraft.client.gui.hud.ClientBossBar;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Map;
import java.util.UUID;

/**
 * Boss 栏列表读数。
 *
 * <p>{@code MinecraftClient.inGameHud.getBossBarHud()} 是公开的，但 {@code bossBars} 字段是
 * <b>包级私有</b>——能拿到 {@link BossBarHud} 实例却拿不到里面的栏。服务端可同时下发多条，
 * 客户端照单全画（{@code BossBarHud.render} 只遍历整张表，没有条数上限），
 * 所以「哪一条」必须能枚举。</p>
 *
 * <p><b>顺序即渲染顺序</b>：原版按 map 的迭代顺序自上而下绘制，脚本里的「第 i 条」
 * 要与屏幕上第 i 行对得上，就不能在读取时重新排序。这里原样返回 map，由调用方保证不乱序。</p>
 */
@Mixin(BossBarHud.class)
public interface BossBarHudAccessor {
	/** UUID → 客户端 Boss 栏；迭代顺序 = 屏幕自上而下的绘制顺序。 */
	@Accessor("bossBars")
	Map<UUID, ClientBossBar> turbomc$bossBars();
}
