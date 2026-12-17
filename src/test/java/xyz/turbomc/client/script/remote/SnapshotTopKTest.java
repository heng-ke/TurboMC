package xyz.turbomc.client.script.remote;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** topK 选择语义：钉住堆方向（升序比较器建堆会保留最远一批）；纯函数以便脱离世界测试。 */
class SnapshotTopKTest {

	private static final Comparator<Integer> ASC = Comparator.naturalOrder();

	@Test
	@DisplayName("取最小的 k 个，且按升序返回")
	void keepsNearestAndReturnsAscending() {
		List<Integer> input = List.of(9, 3, 7, 1, 5, 2, 8);
		assertEquals(List.of(1, 2, 3), SnapshotPublisher.topK(input, 3, ASC));
	}

	@Test
	@DisplayName("k 大于输入时全部保留，顺序不变")
	void keepsAllWhenKFits() {
		List<Integer> input = List.of(5, 1, 4, 2, 3);
		assertEquals(List.of(1, 2, 3, 4, 5), SnapshotPublisher.topK(input, 10, ASC));
	}

	@Test
	@DisplayName("k 为 0 或负数时按 1 处理，不抛异常")
	void clampsK() {
		assertEquals(List.of(1), SnapshotPublisher.topK(List.of(4, 1, 3), 0, ASC));
		assertEquals(List.of(1), SnapshotPublisher.topK(List.of(4, 1, 3), -5, ASC));
	}

	@Test
	@DisplayName("空输入返回空表")
	void emptyInput() {
		assertTrue(SnapshotPublisher.topK(List.<Integer>of(), 8, ASC).isEmpty());
	}

	@Test
	@DisplayName("同键时次序完全由比较器决定：不会因入队顺序抖动")
	void deterministicOnTies() {
		// 距离（键）相同，次序靠 thenComparing 的第二个字段决定；这里用「值本身」模拟
		Comparator<Integer> byKeyThenValue = Comparator
				.comparingInt((Integer n) -> n / 10)
				.thenComparingInt(n -> n);
		List<Integer> input = List.of(22, 11, 33, 21, 31);
		assertEquals(List.of(11, 21, 22), SnapshotPublisher.topK(input, 3, byKeyThenValue));
	}

	@Test
	@DisplayName("保留的确实是前 k 个，不因堆的逆序方向取到最远的")
	void doesNotKeepFarthest() {
		// 输入按距离递减排列，最容易暴露「堆顶取错方向」
		List<Integer> input = List.of(100, 90, 80, 70, 60, 50, 40, 30, 20, 10);
		List<Integer> kept = SnapshotPublisher.topK(input, 3, ASC);
		assertEquals(List.of(10, 20, 30), kept);
		assertTrue(kept.stream().allMatch(n -> n <= 30));
	}
}
