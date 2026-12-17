package xyz.turbomc.client.script.action.motion;

import net.minecraft.util.math.MathHelper;

/** 朝向每 tick 步进：比例收敛 + 限幅 + 死区（贴目标时防噪声微摆）。 */
public final class TurnMath {
	/** 死区：剩余角度小于它就不再转，避免噪声导致的微摆。 */
	public static final float DEAD_ZONE = 1.5f;

	// 渲染帧级参数（实现见 ViewSmoother）
	// 原版 getYaw(float) 不插值，20 Hz 写一次就是台阶；改为逐帧写并按帧间隔算步长。单位：度/秒。

	/** 帧级角速度上限（度/秒）：12°/tick × 20 tick/s。 */
	public static final float MAX_YAW_SPEED = 240f;
	/** 帧级俯仰速度上限（度/秒）。 */
	public static final float MAX_PITCH_SPEED = 300f;
	/** 帧级收敛系数：走路稳一点。 */
	public static final float GAIN_WALK = 10f;
	/** 帧级收敛系数：显式转向快一点。 */
	public static final float GAIN_TURN = 14f;


	private TurnMath() {
	}

	/** 目标角度与当前角度之差，yaw 需要按最短路径折回 [-180, 180]。 */
	public static float yawDiff(float current, float want) {
		return MathHelper.wrapDegrees(want - current);
	}

	/** 渲染帧级步进：一阶指数收敛（1-exp(-k·dt)）并按秒限速，使收敛与帧率无关；不越过目标，参数非法或在死区内返回 0。 */
	public static float frameStep(float diff, float dt, float gain, float maxSpeed) {
		if (!Float.isFinite(diff) || !Float.isFinite(dt) || !Float.isFinite(gain)
				|| !Float.isFinite(maxSpeed) || dt <= 0f || gain <= 0f || maxSpeed <= 0f) {
			return 0f;
		}
		float magnitude = Math.abs(diff);
		if (magnitude <= DEAD_ZONE) {
			return 0f;
		}
		float wanted = magnitude * (1f - (float) Math.exp(-gain * dt));
		float limit = maxSpeed * dt;
		if (wanted > limit) {
			wanted = limit;
		}
		if (wanted > magnitude) {
			wanted = magnitude;
		}
		return diff > 0f ? wanted : -wanted;
	}
}
