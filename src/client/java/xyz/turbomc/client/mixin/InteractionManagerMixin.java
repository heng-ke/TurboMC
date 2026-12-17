package xyz.turbomc.client.mixin;

import net.minecraft.client.MinecraftClient;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import xyz.turbomc.client.script.action.ScriptKeys;

/** 后台挖掘时，仅在「脚本按住攻击键 + 无界面 + 光标未锁定」下跳过原版的取消挖掘进度，其余情况交还原版。 */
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
