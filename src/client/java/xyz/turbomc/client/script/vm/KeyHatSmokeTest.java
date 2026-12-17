package xyz.turbomc.client.script.vm;

import xyz.turbomc.client.script.action.NativeRegistry;

/** 「当按下 [键]」帽子派发冒烟：键名匹配起 1 个线程并执行积木体，不匹配起 0 个（startHats 匹配失败会静默返回 0）。 */
public final class KeyHatSmokeTest {
	private static final String FIXTURE = "keyhat-project.json";

	public static void main(String[] args) throws Exception {
		String json = VmSmokeTest.readFixture(FIXTURE);
		if (json == null) {
			System.err.println("找不到工程夹具: " + FIXTURE);
			System.exit(2);
			return;
		}

		NativeRegistry.bootstrapOnce();
		RhinoVm vm = RhinoVm.get();
		vm.setBudgetMs(4);
		vm.init();
		vm.loadProject(json);

		// 1) 对得上：空格帽应起 1 个线程
		int hit = vm.startHat("event_whenkeypressed", "KEY_OPTION", "space");
		// 2) 对不上：按 a 不该启动任何脚本
		int miss = vm.startHat("event_whenkeypressed", "KEY_OPTION", "a");
		System.out.println("[keyhat] 空格命中 " + hit + " 个线程，a 命中 " + miss + " 个（期望 1 / 0）");

		long callsBefore = ScriptBridge.callCount();
		for (int i = 0; i < 5; i++) {
			vm.tick(null);
		}
		long executed = ScriptBridge.callCount() - callsBefore;
		System.out.println("[keyhat] 帽体执行 " + executed + " 次桥调用（期望 ≥1）");

		boolean ok = hit == 1 && miss == 0 && executed >= 1;
		System.out.println(ok ? "KEY HAT PASS" : "KEY HAT FAIL");
		System.exit(ok ? 0 : 1);
	}
}
