package xyz.turbomc.client.mixin;

import net.minecraft.client.MinecraftClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** 读写 MinecraftClient.paused：失焦时渲染可能停跑，没人把 paused 重算回 false，会导致单人集成服务器整 tick 空转。 */
@Mixin(MinecraftClient.class)
public interface MinecraftClientAccessor {
	@Accessor("paused")
	void turbomc$setPaused(boolean paused);
}
