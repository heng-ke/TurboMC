package xyz.turbomc.client.mixin;

import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * 读写 {@code MinecraftClient.paused}。
 *
 * <p>这个字段是 {@code private volatile}，没有 setter，但它决定单人集成服务器是否整 tick 空转：
 * {@code IntegratedServer.tick} 第一句就是
 * {@code this.paused = MinecraftClient.getInstance().isPaused() || 玩家列表为空}，
 * 为真时直接 {@code return}，方块破坏、实体、作物全部停摆。</p>
 *
 * <p>客户端的 {@code paused} 只在 {@code render()} 里按 {@code currentScreen.shouldPause()}
 * 重算。所以「按 ESC 打开菜单 → 切出窗口」会让它停在 true：{@code guardFocusPause} 虽然关掉了
 * 暂停界面，但失焦后渲染可能不再跑，没人把它算回 false。表现就是后台脚本的发包全部落空
 * （挖矿不破、"走向"原地不动），回到窗口才恢复。</p>
 */
@Mixin(MinecraftClient.class)
public interface MinecraftClientAccessor {
	@Accessor("paused")
	void turbomc$setPaused(boolean paused);
}
