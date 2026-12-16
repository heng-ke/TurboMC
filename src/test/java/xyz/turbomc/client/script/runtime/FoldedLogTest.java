package xyz.turbomc.client.script.runtime;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 钉住 {@link FoldedLog} 的三条契约：窗口内只出首条、到期补摘要、key 表有上界。
 *
 * <p>用 {@link Proxy} 记录日志调用，避免引入日志后端的测试依赖。</p>
 */
class FoldedLogTest {

	private static final class Recorder {
		final List<String> warns = new ArrayList<>();
		final List<String> debugs = new ArrayList<>();

		Logger logger() {
			return (Logger) Proxy.newProxyInstance(
					Logger.class.getClassLoader(),
					new Class<?>[]{Logger.class},
					(proxy, method, args) -> {
						String name = method.getName();
						if ("warn".equals(name)) {
							warns.add(String.valueOf(args[0]));
							return null;
						}
						if ("debug".equals(name)) {
							debugs.add(String.valueOf(args[0]));
							return null;
						}
						if ("getName".equals(name)) {
							return "test";
						}
						if ("isDebugEnabled".equals(name)) {
							return Boolean.TRUE;
						}
						return null;
					});
		}

		long summaries() {
			return warns.stream().filter(text -> text.contains("窗口内另有")).count();
		}
	}

	private Recorder recorder;

	@BeforeEach
	void reset() {
		FoldedLog.reset();
		recorder = new Recorder();
	}

	@Test
	void 同一窗口内只出首条且逐条留底为debug() {
		Logger log = recorder.logger();
		for (int i = 0; i < 10; i++) {
			FoldedLog.warn(log, "vm.exec:turbomc_log", 60_000L, "[vm] 执行积木 {} 时出错: {}", "turbomc_log", i);
		}
		assertEquals(1, recorder.warns.size(), "窗口内只应有首条 warn");
		assertEquals(10, recorder.debugs.size(), "每次调用都要留一条 debug 全量");
	}

	@Test
	void 窗口过期后先补摘要再出新首条() throws InterruptedException {
		Logger log = recorder.logger();
		FoldedLog.warn(log, "path.slow", 1_000L, "[path] 规划耗时 {} ms", 20);
		FoldedLog.warn(log, "path.slow", 1_000L, "[path] 规划耗时 {} ms", 21);
		FoldedLog.warn(log, "path.slow", 1_000L, "[path] 规划耗时 {} ms", 22);
		Thread.sleep(5L);
		FoldedLog.warn(log, "path.slow", 1L, "[path] 规划耗时 {} ms", 23);

		assertEquals(1, recorder.summaries(), "过期时应补一条折叠摘要");
		assertEquals(3, recorder.warns.size(), "首条 + 摘要 + 新窗口首条");
		assertTrue(recorder.warns.get(1).contains("另有"), "摘要要带出被折叠的次数");
	}

	@Test
	void 不同维度各自保留首条() {
		Logger log = recorder.logger();
		FoldedLog.warn(log, "vm.exec:a", 60_000L, "[vm] 执行积木 a 时出错");
		FoldedLog.warn(log, "vm.exec:b", 60_000L, "[vm] 执行积木 b 时出错");
		FoldedLog.warn(log, "vm.exec:a", 60_000L, "[vm] 执行积木 a 时出错");

		assertEquals(2, recorder.warns.size(), "按 opcode 分桶，两块积木各留一条");
	}

	@Test
	void 键表超过上限后不再新建桶() {
		Logger log = recorder.logger();
		for (int i = 0; i < 800; i++) {
			FoldedLog.once(log, "item:item" + i, "[script] 物品 {} 不存在", i);
		}
		assertTrue(FoldedLog.size() <= 512, "桶表必须有上界，实际 " + FoldedLog.size());
		assertTrue(recorder.warns.size() <= 513,
				"溢出后应静默而不是退化成逐条直打，实际 " + recorder.warns.size());
	}

	@Test
	void 一次性提示不会被过期清理重置() throws InterruptedException {
		Logger log = recorder.logger();
		FoldedLog.once(log, "item:x", "[script] 物品 {} 不存在", "x");
		Thread.sleep(1_100L);
		FoldedLog.flushExpired();
		FoldedLog.once(log, "item:x", "[script] 物品 {} 不存在", "x");

		assertEquals(1, recorder.warns.size(), "once 桶是永久的，清理后不能再提示一次");
	}

	@Test
	void 升级闩不会被过期清理重置() throws InterruptedException {
		Logger log = recorder.logger();
		FoldedLog.escalate(log, "vm.call:f", "[vm] 调用 {} 失败", "f");
		Thread.sleep(1_100L);
		FoldedLog.flushExpired();
		FoldedLog.escalate(log, "vm.call:f", "[vm] 调用 {} 失败", "f");

		assertEquals(1, recorder.warns.size(), "整个进程只应升级一次");
		assertEquals(1, recorder.debugs.size(), "之后应降为 debug 全量");
	}

	@Test
	void 折叠描述里的换行不会伪造出第二条日志行() {
		Logger log = recorder.logger();
		FoldedLog.once(log, "log:evil", "正常{}[19:00:00] [Render thread/ERROR]: 伪造", "\n");
		String line = recorder.warns.get(0);
		assertTrue(line.contains("\\n"), "换行应被转义为可见的 \\n，实际：" + line);
		assertEquals(-1, line.indexOf('\n'), "输出里不能出现真实换行");
	}
}
