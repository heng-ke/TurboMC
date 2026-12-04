package xyz.turbomc.client.script.action;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 后台挖掘「锁定目标」的边界判断。
 *
 * <p>这些判断写错时不会抛异常：多留一 tick 是隔墙挖空气，少留一 tick 是秒挖时频繁换块卡顿。
 * 真机上很难区分，所以在纯 JVM 层把窗口钉死。</p>
 */
class HeldAttackTargetTest {

	@Test
	@DisplayName("保留锁定：方块还在、距离内、未超时")
	void keepsLockWhileValid() {
		assertTrue(HeldAttackDriver.keepLock(true, 4.0, 0));
		assertTrue(HeldAttackDriver.keepLock(true, HeldAttackDriver.MAX_LOCK_DISTANCE_SQ, 0));
		assertTrue(HeldAttackDriver.keepLock(true, 4.0, HeldAttackDriver.MAX_STALE_TICKS - 1));
	}

	@Test
	@DisplayName("放弃锁定：连续打空达到 40 tick")
	void dropsLockAtStaleLimit() {
		assertFalse(HeldAttackDriver.keepLock(true, 4.0, HeldAttackDriver.MAX_STALE_TICKS));
		assertFalse(HeldAttackDriver.keepLock(true, 4.0, HeldAttackDriver.MAX_STALE_TICKS + 1));
	}

	@Test
	@DisplayName("放弃锁定：锁定方块已经变成空气")
	void dropsLockWhenBlockGone() {
		assertFalse(HeldAttackDriver.keepLock(false, 1.0, 0));
	}

	@Test
	@DisplayName("放弃锁定：超过 6 格，不再隔空推进")
	void dropsLockBeyondReach() {
		assertFalse(HeldAttackDriver.keepLock(true, HeldAttackDriver.MAX_LOCK_DISTANCE_SQ + 0.01, 0));
		assertFalse(HeldAttackDriver.keepLock(true, 100.0, 0));
	}
}
