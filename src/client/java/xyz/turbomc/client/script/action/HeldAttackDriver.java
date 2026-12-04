package xyz.turbomc.client.script.action;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 脚本按住攻击键时的后台挖掘驱动：失焦、限帧、渲染停帧时替原版把挖掘推下去。
 *
 * <p>原版的持续挖掘在 {@code handleInputEvents} 末尾要求三条同时成立：没有界面打开、
 * 攻击键按住、{@code mouse.isCursorLocked()}。第三条在窗口失焦时无解——
 * {@code Mouse.lockCursor()} 第一句就是 {@code if (!isWindowFocused()) return}。
 * 所以后台只能绕过输入层，直接驱动 {@link net.minecraft.client.network.ClientPlayerInteractionManager}。</p>
 *
 * <p><b>目标从哪来</b>：不再读 {@code MinecraftClient.crosshairTarget}——那个值只在
 * {@code GameRenderer.renderWorld} 里更新，后台限帧时可能一秒才刷新一次。
 * 这里每 tick 主动调用 {@code player.getCrosshairTarget(1.0f, camera)}，与本 tick 的视角同步。</p>
 *
 * <p><b>锁定目标</b>：射线打空（视角短暂偏过、渲染抖动、方块刚破）时，若上一块仍在、
 * 距离不超过 6 格、且连续打空不到 {@link #MAX_STALE_TICKS} tick，就继续推进它。
 * 40 tick（2 秒）是止损上限，防止玩家早已转头、脚本还在原地挖空气。</p>
 *
 * <p><b>前台不接管</b>：光标已锁定时原版路径在跑，这里只清掉「关闭界面后遗留的
 * {@code attackCooldown}」——GUI 期间它每 tick 被压到 10000，而脚本「一直按住」绕开了
 * 松手清零那条路径。重复推进会让挖掘速度翻倍，因此前台只清冷却、不碰目标。</p>
 */
public final class HeldAttackDriver {
	/** 射线连续打空后，还允许继续推进锁定方块的 tick 数（2 秒）。 */
	static final int MAX_STALE_TICKS = 40;

	/** 锁定目标与眼睛的最大距离平方：6 格。原版交互距离 4.5～5，留一格余量。 */
	static final double MAX_LOCK_DISTANCE_SQ = 36.0;

	private static BlockPos lockedPos;
	private static Direction lockedSide;
	private static int staleTicks;

	/**
	 * 状态日志：只在分支切换时打一条。
	 *
	 * <p>「按下 ESC → 切窗口 → 暂停界面被自动关掉 → 脚本不挖」这类现象在代码上无法复现
	 * （按条件应该进后台分支），只能靠这条日志判断断点：是没进后台、还是进了但射线没命中。</p>
	 */
	private static final Logger LOG = LoggerFactory.getLogger("turbomc/script");
	private static String lastState;

	private HeldAttackDriver() {
	}

	private static void state(String next) {
		if (!next.equals(lastState)) {
			lastState = next;
			LOG.info("[held-attack] {}", next);
		}
	}

	/**
	 * 每 tick 调用一次。
	 *
	 * <p>调用点在 {@code ScriptEngine.tick()}，与原版 tick 同频（50ms）。前台走原版时
	 * 这里是空转，只有失焦分支才真正发包。</p>
	 */
	public static void tick(MinecraftClient client) {
		if (client == null || client.player == null || client.world == null
				|| client.interactionManager == null || client.options == null) {
			state("skip:no-client");
			reset();
			return;
		}
		// 脚本没按住攻击键，或正在吃东西：都不该由这里推进
		if (!ScriptKeys.isForced(client.options.attackKey) || client.player.isUsingItem()) {
			state("idle:not-held");
			reset();
			return;
		}
		// 界面打开：不代劳（玩家可能在背包里换工具），也清掉锁定，避免关闭后隔空续挖旧块
		if (client.currentScreen != null) {
			state("idle:screen=" + client.currentScreen.getClass().getSimpleName());
			reset();
			return;
		}
		if (client.mouse.isCursorLocked()) {
			// 前台：原版 handleBlockBreaking 在跑，目标由它自己管
			state("foreground");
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
			state("background:hit");
			lockedPos = hitPos;
			lockedSide = hitSide;
			staleTicks = 0;
		} else if (lockedPos != null) {
			boolean stillThere = !client.world.getBlockState(lockedPos).isAir();
			if (keepLock(stillThere, distanceSqToCenter(client, lockedPos), staleTicks)) {
				state("background:stale");
				staleTicks++;
			} else {
				reset();
			}
		}
		if (lockedPos == null) {
			state("background:no-target");
			cancelBreaking(client);
			return;
		}

		// 与原版 handleBlockBreaking 同一套调用：目标切换由交互管理器内部处理
		if (!client.interactionManager.isBreakingBlock()) {
			client.interactionManager.attackBlock(lockedPos, lockedSide);
		} else {
			client.interactionManager.updateBlockBreakingProgress(lockedPos, lockedSide);
		}
	}

	/** 清空锁定目标。引擎停止、松开攻击键、切工程时调用。 */
	public static void reset() {
		lockedPos = null;
		lockedSide = null;
		staleTicks = 0;
	}

	/**
	 * 射线打空时是否保留锁定目标。
	 *
	 * <p>抽成纯基本类型入参是为了能在普通 JVM 单测里覆盖——目标是否越界、是否超时
	 * 这类判断一旦写错，表现是「隔墙挖空气」，很难在游戏里定位。</p>
	 *
	 * @param blockStillThere 锁定方块是否还在世界里（不是空气）
	 * @param distanceSq 眼睛到方块中心的距离平方
	 * @param stale 已经连续打空的 tick 数
	 */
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
