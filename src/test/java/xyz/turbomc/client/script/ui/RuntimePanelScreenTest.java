package xyz.turbomc.client.script.ui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RuntimePanelScreen#errorLines(String)} 的单元测试。
 *
 * <p>面板每行只做 {@code trimToWidth}、不自动折行；异常堆栈里的长行必须先折，
 * 否则右半段会被裁掉，「完整堆栈」仍然看不全。</p>
 */
class RuntimePanelScreenTest {

	@Test
	@DisplayName("空输入不产生行")
	void blankInput() {
		assertTrue(RuntimePanelScreen.errorLines(null).isEmpty());
		assertTrue(RuntimePanelScreen.errorLines("").isEmpty());
		assertTrue(RuntimePanelScreen.errorLines("  \n\t\n").isEmpty());
	}

	@Test
	@DisplayName("按换行拆分并跳过空行")
	void splitsLines() {
		List<String> lines = RuntimePanelScreen.errorLines("第一行\r\n\r\n第二行\n第三行");
		assertEquals(List.of("第一行", "第二行", "第三行"), lines);
	}

	@Test
	@DisplayName("超长行按 72 码点折行，续行带缩进")
	void wrapsLongLine() {
		String longLine = "x".repeat(200);
		List<String> lines = RuntimePanelScreen.errorLines(longLine);
		assertTrue(lines.size() >= 3, "200 字至少折成 3 行");
		assertEquals(72, lines.get(0).codePointCount(0, lines.get(0).length()));
		for (int i = 1; i < lines.size(); i++) {
			assertTrue(lines.get(i).startsWith("  "), "续行应带两个空格缩进");
			assertTrue(lines.get(i).codePointCount(0, lines.get(i).length()) <= 74,
					"续行（含缩进）不超过 74 码点");
		}
	}
}
