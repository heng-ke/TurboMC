package xyz.turbomc.client.script.action;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;

/** 后台挖掘驱动：失焦/限帧时绕过输入层直接驱动交互管理器，每 tick 自取准星目标（打空时短暂保留锁定）；前台不接管，只清残留攻击冷却。 */
public final class HeldAttackDriver {
	/** 射线连续打空后，还允许继续推进锁定方块的 tick 数（2 秒）。 */
	static final int MAX_STALE_TICKS = 40;

	/** 锁定目标与眼睛的最大距离平方：6 格。原版交互距离 4.5～5，留一格余量。 */
	static final double MAX_LOCK_DISTANCE_SQ = 36.0;

	private static BlockPos lockedPos;
	private static Direction lockedSide;
	private static int staleTicks;

	private HeldAttackDriver() {
	}

	/**
	 * 每 tick 调用一次。
	 *
	 * <p>调用点在 {@code ScriptEngine.tick()}，与原版 tick 同频（50ms）。前台走原版：只清
	 * 冷却与残留锁定，不发包；只有失焦分支才真正驱动交互管理器。</p>
	 */
	public static void tick(MinecraftClient client) {
		if (client == null || client.player == null || client.world == null
				|| client.interactionManager == null || client.options == null) {
			reset();
			return;
		}
		// 脚本没按住攻击键，或正在吃东西：都不该由这里推进
		if (!ScriptKeys.isForced(client.options.attackKey) || client.player.isUsingItem()) {
			reset();
			return;
		}
		// 界面打开：不代劳（玩家可能在背包里换工具），也清掉锁定，避免关闭后隔空续挖旧块
		if (client.currentScreen != null) {
			reset();
			return;
		}
		if (client.mouse.isCursorLocked()) {
			// 前台：原版 handleBlockBreaking 在跑，目标由它自己管
			if (client.attackCooldown > 0) {
				client.attackCooldown = 0;
			}
			reset();
			return;
		}

		// 后台：主动算射线，不依赖渲染帧
		BlockPos hitPos = null;
		Direction hitSide = null;
		Entity camera = client.getCameraEntity() == null ? client.player : client.getCameraEntity();
		HitResult hit = client.player.getCrosshairTarget(1.0f, camera);
		if (hit != null && hit.getType() == HitResult.Type.BLOCK && hit instanceof BlockHitResult blockHit) {
			BlockPos candidate = blockHit.getBlockPos();
			if (!client.world.getBlockState(candidate).isAir()) {
				hitPos = candidate;
				hitSide = blockHit.getSide();
			}
		}
		if (hitPos != null) {
			lockedPos = hitPos;
			lockedSide = hitSide;
			staleTicks = 0;
		} else if (lockedPos != null) {
			boolean stillThere = !client.world.getBlockState(lockedPos).isAir();
			if (keepLock(stillThere, distanceSqToCenter(client, lockedPos), staleTicks)) {
				staleTicks++;
			} else {
				reset();
			}
		}
		if (lockedPos == null) {
			cancelBreaking(client);
			return;
		}

		// 与原版 handleBlockBreaking 同一套调用：目标切换由交互管理器内部处理
		if (!client.interactionManager.isBreakingBlock()) {
			client.interactionManager.attackBlock(lockedPos, lockedSide);
		} else if (client.interactionManager.updateBlockBreakingProgress(lockedPos, lockedSide)) {
			// 原版在推进成功时还会补两样视觉反馈，漏掉就是「方块无声消失」：
			// 裂纹粒子（spawnBlockBreakingParticle）与挥手动画（swingHand）。
			client.world.spawnBlockBreakingParticle(lockedPos, lockedSide);
			client.player.swingHand(Hand.MAIN_HAND);
		}
	}

	/** 清空锁定目标。引擎停止、松开攻击键、切工程时调用。 */
	public static void reset() {
		lockedPos = null;
		lockedSide = null;
		staleTicks = 0;
	}

	/** 射线打空时是否保留锁定目标（仍在、距离不超限、连续打空未超时）；纯基本类型入参以便单测。 */
	static boolean keepLock(boolean blockStillThere, double distanceSq, int stale) {
		return blockStillThere && distanceSq <= MAX_LOCK_DISTANCE_SQ && stale < MAX_STALE_TICKS;
	}

	private static double distanceSqToCenter(MinecraftClient client, BlockPos pos) {
		Vec3d eye = client.player.getEyePos();
		double dx = eye.x - (pos.getX() + 0.5);
		double dy = eye.y - (pos.getY() + 0.5);
		double dz = eye.z - (pos.getZ() + 0.5);
		return dx * dx + dy * dy + dz * dz;
	}

	private static void cancelBreaking(MinecraftClient client) {
		if (client.interactionManager != null && client.interactionManager.isBreakingBlock()) {
			client.interactionManager.cancelBlockBreaking();
		}
	}
}
