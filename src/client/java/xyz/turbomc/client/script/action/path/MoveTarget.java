package xyz.turbomc.client.script.action.path;

import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.util.math.BlockPos;

/** 「走向」目标坐标：三轴全由积木参数给出，宿主不做推断；pos 为目标站立格（脚底所在格）。 */
public record MoveTarget(BlockPos pos) {
	// 到达容差见 TurboMCConfig#pathArriveHorizontal() / #pathArriveVertical()（默认 0.3 / 0.6）

	/** 玩家到目标（格中心）的水平距离。 */
	public double horizontalDistanceTo(ClientPlayerEntity player) {
		return PathMath.horizontal(player.getX(), player.getZ(), pos.getX() + 0.5, pos.getZ() + 0.5);
	}
}
