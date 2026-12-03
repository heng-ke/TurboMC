package xyz.turbomc.client.script.action.path;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 「上次走向 [结果]？」的契约：Java 返回的字符串必须与扩展菜单的 value 逐字一致。
 *
 * <p>一旦两边改名而不改对方，积木会静默恒假——脚本照跑、条件永远不成立、
 * 没有任何报错。这类漂移只能靠测试拦。</p>
 */
class PathResultContractTest {

	@Test
	void 四种终态各映射到固定字符串() {
		assertEquals("arrived", PathFollower.resultOf(PathFollower.State.ARRIVED));
		assertEquals("gave_up", PathFollower.resultOf(PathFollower.State.GAVE_UP));
		assertEquals("timeout", PathFollower.resultOf(PathFollower.State.TIMEOUT));
		assertEquals("cancelled", PathFollower.resultOf(PathFollower.State.CANCELLED));
	}

	@Test
	void 进行中映射为running且从未走过为空串() {
		// running 让作者能「检测到别人在走就先不动手」，比事后读终态更早一步
		assertEquals("running", PathFollower.resultOf(PathFollower.State.FOLLOWING));
		// IDLE（从未走过）才是空串：五档全假，语义正确
		assertEquals("", PathFollower.resultOf(PathFollower.State.IDLE));
	}

	/**
	 * 从扩展数据源里抓 {@code moveResult} 菜单的 value 集合。
	 *
	 * <p>不引 JS 解析器：这段结构固定，按大括号截取足够；抓不到就失败，
	 * 而不是静默跳过——跳过等于测试消失。</p>
	 */
	@Test
	void 菜单值与Java返回值一致() throws IOException {
		Path data = Path.of("turbowarp", "src", "blocks.data.js");
		assertTrue(Files.isRegularFile(data), "找不到 " + data.toAbsolutePath());

		String source = Files.readString(data, StandardCharsets.UTF_8);
		int start = source.indexOf("moveResult: {");
		assertTrue(start >= 0, "blocks.data.js 里找不到 moveResult 菜单");

		int end = source.indexOf("]}", start);
		assertTrue(end > start, "moveResult 菜单结构异常");
		String block = source.substring(start, end);

		Matcher matcher = Pattern.compile("value: '([a-z_]+)'").matcher(block);
		java.util.Set<String> values = new java.util.TreeSet<>();
		while (matcher.find()) {
			values.add(matcher.group(1));
		}

		assertEquals(new java.util.TreeSet<>(java.util.List.of(
						"running", "arrived", "gave_up", "timeout", "cancelled")),
				values, "菜单 value 必须与 PathFollower.resultOf 的五个返回值一致");
	}
}
