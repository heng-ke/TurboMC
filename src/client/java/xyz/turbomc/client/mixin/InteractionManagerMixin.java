package xyz.turbomc.client.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xyz.turbomc.client.script.action.ScriptKeys;

/**
 * 后台挖掘时阻止原版每 tick 取消挖掘进度。
 *
 * <p>原版 {@code handleInputEvents} 末尾每 tick 调一次
 * {@code handleBlockBreaking(screen == null && !justAttacked && attackKey.isPressed() && mouse.isCursorLocked())}；
 * 失焦或界面打开时光标不锁定，入参恒为 false，于是走 {@code cancelBlockBreaking()}。
 * 我们的后台驱动是在 tick 末尾重新 {@code attackBlock}，下一 tick 又被取消——进度永远停在 0，
 * 方块一发都破不了，表现就是「后台完全不挖」。</p>
 *
 * <p>这里只在「脚本按住攻击键 + 无界面 + 光标未锁定」时跳过取消，其余情况（界面打开、
 * 玩家自己按、前台正常挖掘）一律放行，交给原版处理。</p>
 */
@Mixin(ClientPlayerInteractionManager.class)
public abstract class InteractionManagerMixin {
	@Inject(method = "cancelBlockBreaking", at = @At("HEAD"), cancellable = true)
	private void turbomc$keepBackgroundBreaking(CallbackInfo ci) {
		MinecraftClient client = MinecraftClient.getInstance();
		if (client == null || client.options == null || client.mouse == null) {
			return;
		}
		if (!ScriptKeys.isForced(client.options.attackKey)) {
			return;
		}
		// 界面打开时照常取消：玩家可能在背包里换工具，后台驱动本身也不代劳
		if (client.currentScreen != null) {
			return;
		}
		// 前台由原版 handleBlockBreaking 正常推进，不干预
		if (client.mouse.isCursorLocked()) {
			return;
		}
		ci.cancel();
	}
}
