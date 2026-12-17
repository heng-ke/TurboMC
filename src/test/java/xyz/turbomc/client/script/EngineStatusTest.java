package xyz.turbomc.client.script;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ScriptEngine.Status 状态语义：引擎关闭时过期状态须纠正为已关闭（NO_WORLD 不永久残留）；停止全部后按一次 F6 即重开。 */
class EngineStatusTest {

	@Test
	@DisplayName("引擎关闭时，过期的现场状态要纠正为已关闭")
	void staleStates() {
		assertTrue(ScriptEngine.Status.NO_WORLD.staleWhenEngineOff(),
				"标题界面留下的「还没有进入世界」是 DEF-01 的直接成因");
		assertTrue(ScriptEngine.Status.OFF_WORLD_EXIT.staleWhenEngineOff(),
				"上一局退出留下的状态，人回到世界后同样过期");
	}

	@Test
	@DisplayName("故障态与正常态不能被「已关闭」覆盖")
	void keptStates() {
		assertFalse(ScriptEngine.Status.LOAD_FAILED.staleWhenEngineOff(),
				"覆盖成「已关闭」等于抹掉唯一的诊断信息");
		assertFalse(ScriptEngine.Status.RUNTIME_ERROR.staleWhenEngineOff());
		assertFalse(ScriptEngine.Status.NO_PACK.staleWhenEngineOff(),
				"没有启用脚本包是仍然成立的现状");
		assertFalse(ScriptEngine.Status.OFF.staleWhenEngineOff());
		assertFalse(ScriptEngine.Status.RUNNING.staleWhenEngineOff(),
				"运行中由 stop() 收尾，不走这条分支");
		assertFalse(ScriptEngine.Status.HALTED.staleWhenEngineOff(),
				"停止全部同样走 stop()，且要保持可读的提示");
	}
}
