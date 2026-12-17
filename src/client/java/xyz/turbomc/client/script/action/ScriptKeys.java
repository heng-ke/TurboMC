package xyz.turbomc.client.script.action;

import net.minecraft.client.option.KeyBinding;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/** 脚本按键状态：强制按下与到期自动松开由 KeyBindingMixin 读取端接管；限时键由 tick() 松开，一直按住的键必须由 releaseEveryKey() 在停止/切包时释放。 */
public final class ScriptKeys {
	/** 只记剩余 tick：{@code -1} 表示一直按住。 */
	private record Hold(int ticksLeft) {
	}

	private static final Map<KeyBinding, Hold> HELD = new LinkedHashMap<>();

	private ScriptKeys() {
	}

	/** 按住某个键（ticks < 0 不自动松开）：幂等，重复按下只延长到期时间；不做引用计数，多脚本共享时一次松开即抬键。 */
	public static void hold(KeyBinding key, int ticks) {
		if (key == null) {
			return;
		}
		Hold current = HELD.get(key);
		int ticksLeft;
		if (ticks < 0) {
			ticksLeft = -1;
		} else if (current == null) {
			ticksLeft = ticks;
		} else if (current.ticksLeft() < 0) {
			// 已经有一个「一直按住」：点按不能把它降级成限时，否则长按会被提前松开
			ticksLeft = -1;
		} else {
			ticksLeft = Math.max(current.ticksLeft(), ticks);
		}
		HELD.put(key, new Hold(ticksLeft));
		key.setPressed(true);
	}

	/**
	 * 松开某个键。
	 *
	 * <p>因为 {@link #hold} 已幂等，这里直接整条移除，不再做「减少一次引用」。</p>
	 */
	public static void release(KeyBinding key) {
		dropOne(key);
	}

	/**
	 * 供 mixin 查询：该键是否被脚本接管。
	 */
	public static boolean isForced(KeyBinding key) {
		return HELD.containsKey(key);
	}

	/**
	 * 松开所有脚本按键。引擎停止时调用。
	 */
	public static void releaseEveryKey() {
		for (KeyBinding key : HELD.keySet()) {
			key.setPressed(false);
		}
		HELD.clear();
	}

	/**
	 * 每 tick 递减限时按键，归零的自动松开。
	 */
	public static void tick() {
		Iterator<Map.Entry<KeyBinding, Hold>> iterator = HELD.entrySet().iterator();
		while (iterator.hasNext()) {
			Map.Entry<KeyBinding, Hold> entry = iterator.next();
			Hold hold = entry.getValue();
			if (hold.ticksLeft() < 0) {
				continue;
			}
			int left = hold.ticksLeft() - 1;
			if (left > 0) {
				entry.setValue(new Hold(left));
				continue;
			}
			entry.getKey().setPressed(false);
			iterator.remove();
		}
	}

	private static void dropOne(KeyBinding key) {
		if (key == null || HELD.remove(key) == null) {
			return;
		}
		key.setPressed(false);
	}
}