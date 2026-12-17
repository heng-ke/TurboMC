package xyz.turbomc.client.script.vm;

import xyz.turbomc.client.script.action.NativeRegistry;
import xyz.turbomc.client.script.runtime.ExtensionHealth;
import xyz.turbomc.client.script.runtime.MonitorStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/** 冒烟测试（纯 JVM）：资源加载→VM 实例化→扩展注册→loadProject→greenFlag→step→JS 经 ScriptBridge 调 Java；仅手动：./gradlew vmSmoke。 */
public final class VmSmokeTest {
	private VmSmokeTest() {
	}

	/** 夹具在 classpath 中的位置；与 src/test/resources/turbomc-vm/ 一一对应。 */
	private static final String FIXTURE_ROOT = "/turbomc-vm/";

	public static void main(String[] args) throws Exception {
		String source = args.length > 0 ? args[0] : "project.json";
		String json = readFixture(source);
		if (json == null) {
			System.err.println("找不到工程夹具: " + source);
			System.err.println("可用的 classpath 夹具: project.json / hat-project.json /"
					+ " block-project.json / ask-project.json / wait-mouse-project.json /"
					+ " merged-project.json / json-project.json");
			System.exit(2);
		}

		NativeRegistry.bootstrapOnce();
		System.out.println("[smoke] 动作已注册");

		// 纯 JVM 没有客户端窗口：用同步作答替换界面，才能验证 QUESTION → 桥 → ANSWER 整条链
		ScriptBridge.setPresenter((question, onAnswer) -> onAnswer.accept("smoke"));

		RhinoVm vm = RhinoVm.get();
		vm.setBudgetMs(4);
		long t0 = System.nanoTime();
		vm.init();
		System.out.printf("[smoke] VM 就绪 %d ms，积木 %d 个%n",
				(System.nanoTime() - t0) / 1_000_000L, vm.blockCount());

		vm.loadProject(json);
		System.out.println("[smoke] 工程已载入，线程 " + vm.threadCount());

		// 两个判断积木都依赖 VM 输入设备被宿主接管；漏装时积木静默返回 false，必须显式断言
		boolean keyboardOk = vm.keyboardHooked();
		boolean mouseOk = vm.mouseHooked();
		boolean userOk = vm.userHooked();
		boolean askOk = vm.askHooked();
		boolean monitorOk = vm.monitorHooked();
		// 全量覆盖：每个扩展 opcode 都要有类型登记 + 动作层实现，缺了积木会静默返回空/假；
		// JSON 29 块反过来不许有原生实现（只在 JS 侧求值，见 §23）。
		Coverage coverage = checkCoverage();
		boolean coverageOk = coverage.ok();
		boolean boolOk = vm.booleanNormalizeOk();
		// 扩展积木的占位符数必须与查看器侧登记的参数数一致：不等就说明参数会错位
		String argProblems = vm.argsSelfTest();
		boolean argsOk = argProblems.isEmpty();
		// 扩展产物的 opcode 集合必须与 Sb3Mapping 完全一致。对不上时游戏里只会表现为
		// 「新积木拖不出来」或「点了没反应」，HUD 虽会警告，但 CI 上先失败更省事
		String extensionWarning = ExtensionHealth.warning();
		boolean extensionOk = extensionWarning.isEmpty();
		System.out.println("[smoke] 钩子：键盘 " + (keyboardOk ? "已装" : "缺失")
				+ "，鼠标 " + (mouseOk ? "已装" : "缺失")
				+ "，用户名 " + (userOk ? "已装" : "缺失")
				+ "，询问 " + (askOk ? "已装" : "缺失")
				+ "，监视器 " + (monitorOk ? "已装" : "缺失")
				+ "，布尔归一化 " + (boolOk ? "正常" : "异常"));
		System.out.println("[smoke] 覆盖 " + coverage.total() + " 块扩展积木（JSON " + coverage.json()
				+ " / 帽子 " + coverage.hat() + " / 需原生实现 " + coverage.nativeCount()
				+ "；帽子之外共 " + (coverage.json() + coverage.nativeCount()) + " 块）"
				+ (coverageOk ? "全部就位" : "有缺失：" + coverage.problems()));
		System.out.println("[smoke] 扩展参数名 " + (argsOk ? "一致" : "不一致：" + argProblems));
		System.out.println("[smoke] 扩展自检 " + (extensionOk ? "一致" : "不一致：" + extensionWarning));

		// 覆盖缺口是结构性错误，跟跑哪个模式无关：在这里就红，否则
		// `-PvmMode=hat` 之类的运行会把「某个查询永远返回空」掩盖成一次通过。
		if (!coverageOk) {
			System.out.println("SMOKE FAIL");
			System.exit(1);
		}

		boolean hatMode = args.length > 1 && "hat".equals(args[1]);
		boolean blockMode = args.length > 1 && "block".equals(args[1]);
		boolean waitMode = args.length > 1 && "wait".equals(args[1]);
		boolean jsonMode = args.length > 1 && "json".equals(args[1]);
		if (jsonMode) {
			// JSON 一族现在全部在 JS 侧求值：桥调用必须是 0，非零说明又有积木漏回了 Java 路径。
			// 同时抽查几个结果，确保「本地执行」不是只把空值写进变量。
			vm.greenFlag();
			for (int i = 0; i < 10; i++) {
				vm.tick(null);
			}
			String dump = vm.variableDump();
			String[] expected = {
					"r1=true",
					"r3=2",
					"r20=JSON 解析失败：不允许尾随逗号（位置 15）",
					"r41=[1,2,3]",
					"r42=[3,2,1]",
					"r48=[\"x\",\"{\\\"k\\\":1}\",\"\"]",
					"r49=6",
					"r52=2",
					"r53=0.6666666666666666",
					"r59=true"
			};
			int missing = 0;
			for (String part : expected) {
				if (dump.indexOf(part) < 0) {
					System.out.println("[smoke] 缺少结果：" + part);
					missing++;
				}
			}
			boolean localOk = ScriptBridge.callCount() == 0 && ScriptBridge.missCount() == 0;
			System.out.println("[smoke] JSON 本地求值：桥调用 " + ScriptBridge.callCount()
					+ " 次（期望 0），缺失结果 " + missing + " 项");
			boolean jsonOk = localOk && missing == 0;
			System.out.println(jsonOk ? "JSON SMOKE PASS" : "JSON SMOKE FAIL");
			System.exit(jsonOk ? 0 : 1);
			return;
		}
		if (waitMode) {
			// 「等待直到 <按下鼠标 [中键]?>」在没有任何鼠标输入时必须一直挂住。
			// 这条守住的是「布尔归一化接线断了 → 所有是/否积木恒真」那次事故：
			// 那时唯一的现象就是等待瞬间通过，脚本一路跑到结尾。
			vm.greenFlag();
			int frames = 40;
			for (int i = 0; i < frames; i++) {
				vm.tick(null);
			}
			String score = String.valueOf(vm.getVariable("score"));
			// 探针要能区分「挂住」与「条件根本没被求值」：后者同样不会通过，但是假绿
			long probes = ScriptBridge.callCount();
			boolean held = "0".equals(score);
			boolean probed = probes > 0;
			System.out.println("[smoke] 等待中键 " + frames + " 帧：未通过=" + held
					+ "，条件求值 " + probes + " 次");
			boolean waitOk = held && probed;
			System.out.println(waitOk ? "WAIT SMOKE PASS" : "WAIT SMOKE FAIL");
			System.exit(waitOk ? 0 : 1);
			return;
		}
		if (blockMode) {
			// 条件等待：「等待方块被挖破」在无客户端时无法判定，应挂起到 200 帧上限才放行
			vm.greenFlag();
			int hitFrame = -1;
			int frames = 260;
			for (int i = 0; i < frames; i++) {
				vm.tick(null);
				if (hitFrame < 0 && "1".equals(String.valueOf(vm.getVariable("score")))) {
					hitFrame = i;
				}
			}
			System.out.println("[smoke] score 在第 " + hitFrame + " 帧变为 1（期望约 200）");
			boolean blockOk = hitFrame >= 190 && hitFrame <= 215;
			System.out.println(blockOk ? "BLOCK SMOKE PASS" : "BLOCK SMOKE FAIL");
			System.exit(blockOk ? 0 : 1);
			return;
		}

		if (hatMode) {
			// 模拟宿主事件：聊天含 hello → 触发「当聊天包含 [MATCH]」帽子。
			// 不传匹配字段：扩展的 MATCH 声明为 input，而 startHats 的字段匹配只认 field，
			// 传了会在 hatFields[matchField].value 处崩（见阶段 2 报告已知限制）。
			int started = vm.startHat("turbomc_whenChat", (String) null);
			System.out.println("[smoke] startHat 起了 " + started + " 个线程");
			for (int i = 0; i < 5; i++) {
				vm.tick(null);
			}
			boolean hatOk = started > 0 && ScriptBridge.callCount() > 0;
			System.out.println("[smoke] 帽子触发完成，桥调用 " + ScriptBridge.callCount() + " 次");
			System.out.println(hatOk ? "HAT SMOKE PASS" : "HAT SMOKE FAIL");
			System.exit(hatOk ? 0 : 1);
			return;
		}

		vm.greenFlag();
		// 「停止全部」的联动靠 PROJECT_STOP_ALL 计数，这里验两件事：
		// 1) greenFlag 内部确实会 stopAll，钩子能收到（否则「停止全部」永远不生效）；
		// 2) takeProjectStops 取走即清零（否则会每 tick 重复收尾，一启动就被判成停止）。
		int stopsAfterFlag = vm.takeProjectStops();
		int stopsAfterTake = vm.takeProjectStops();
		System.out.println("[smoke] greenFlag 后停止计数 " + stopsAfterFlag + "（期望 ≥1），"
				+ "再取一次 " + stopsAfterTake + "（期望 0）");
		boolean stopHookOk = stopsAfterFlag >= 1 && stopsAfterTake == 0;
		for (int i = 0; i < 10; i++) {
			vm.tick(null);
		}
		System.out.println("[smoke] 步进 10 帧完成，线程 " + vm.threadCount()
				+ "，桥调用 " + ScriptBridge.callCount() + " 次，未映射 " + ScriptBridge.missCount() + " 次");
		// 「显示变量」由原生积木钩子登记，这里顺便核对是否真的落到监视器表里
		System.out.println("[smoke] 监视器 " + MonitorStore.snapshot());
		System.out.println("[smoke] 变量 " + vm.variableDump());

		boolean ok = ScriptBridge.callCount() > 0 && ScriptBridge.missCount() == 0
				&& keyboardOk && mouseOk && userOk && askOk && monitorOk && boolOk
				&& coverageOk && argsOk && stopHookOk && extensionOk;
		System.out.println(ok ? "SMOKE PASS" : "SMOKE FAIL");
		System.exit(ok ? 0 : 1);
	}

	/** 覆盖统计：三类积木各多少、缺哪些。{@code problems} 为空即全绿。 */
	private record Coverage(int total, int json, int hat, int nativeCount,
							java.util.List<String> problems) {
		boolean ok() {
			return problems.isEmpty();
		}
	}

	/** 校验扩展声明的每个 opcode：JSON 只在 JS 侧求值（不许原生实现）、帽子由宿主事件派发、其余必须有 Action/Function 实现。 */
	private static Coverage checkCoverage() {
		xyz.turbomc.client.script.block.BlockRegistry.bootstrapOnce();
		java.util.List<String> problems = new java.util.ArrayList<>();
		int total = 0;
		int json = 0;
		int hat = 0;
		int nativeCount = 0;
		for (String name : xyz.turbomc.client.script.sb3.Sb3Mapping.extensionOpcodes()) {
			total++;
			String sb3Opcode = "turbomc_" + name;
			String type = xyz.turbomc.client.script.sb3.Sb3Mapping.typeOf(sb3Opcode);
			if (type == null) {
				problems.add(name + "（未映射）");
				continue;
			}
			xyz.turbomc.client.script.block.BlockType block =
					xyz.turbomc.client.script.block.BlockRegistry.get(type);
			if (block == null) {
				problems.add(name + "（类型未登记 " + type + "）");
				continue;
			}
			boolean hasNative = NativeRegistry.getAction(type) != null
					|| NativeRegistry.getFunction(type) != null;
			if (type.startsWith("json.")) {
				json++;
				if (hasNative) {
					problems.add(name + "（JSON 块不该有原生实现 " + type + "）");
				}
			} else if (block.shape() == xyz.turbomc.client.script.block.BlockShape.HAT) {
				hat++;
			} else {
				nativeCount++;
				if (!hasNative) {
					problems.add(name + "（动作层未实现 " + type + "）");
				}
			}
		}
		return new Coverage(total, json, hat, nativeCount, problems);
	}

	/**
	 * 读夹具：先当路径找，再当 classpath 资源找。
	 *
	 * <p>classpath 里的是版本控制内的副本（src/test/resources/turbomc-vm/），CI 上只有这一份；
	 * 路径分支留给本地临时夹具。</p>
	 */
	static String readFixture(String source) throws IOException {
		Path path = Path.of(source);
		if (Files.isRegularFile(path)) {
			return Files.readString(path, StandardCharsets.UTF_8);
		}
		String resource = source.startsWith("/") ? source : FIXTURE_ROOT + source;
		try (InputStream in = VmSmokeTest.class.getResourceAsStream(resource)) {
			if (in == null) {
				return null;
			}
			return new String(in.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
}
