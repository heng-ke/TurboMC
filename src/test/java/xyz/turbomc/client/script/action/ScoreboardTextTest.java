package xyz.turbomc.client.script.action;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 记分板行文本的格式化码剥离。
 *
 * <p>「记分板含 [关键字] 的行」直接按键做子串匹配，所以颜色码没剥干净就会让关键字
 * 永远匹配不上；而负空格这类字体偏移字符一旦被当成格式码删掉，行文本的排版会整体错位。
 * 两者都只在输出侧出错、不报异常，只能靠这里守住。</p>
 */
class ScoreboardTextTest {
	@Test
	void 颜色码被剥掉而文字保留() {
		assertEquals("金币: 1420", WorldQueries.stripFormatting("\u00a7a金币\u00a7r: \u00a7e1420"));
	}

	@Test
	void 十六进制颜色码整段剥掉() {
		assertEquals("时间", WorldQueries.stripFormatting("\u00a7x\u00a7R\u00a7R\u00a7G\u00a7G\u00a7B\u00a7B时间"));
	}

	@Test
	void 负空格等字体偏移字符必须保留() {
		// \uF801 是资源包常用的负空格，属于排版而不是格式码
		assertEquals("\uF801金币", WorldQueries.stripFormatting("\u00a7a\uF801金币"));
	}

	@Test
	void 空串与null都安全() {
		assertEquals("", WorldQueries.stripFormatting(null));
		assertEquals("", WorldQueries.stripFormatting(""));
	}

	@Test
	void 末尾孤立的格式符不会被吞掉文字() {
		assertEquals("abc\u00a7", WorldQueries.stripFormatting("abc\u00a7"));
	}
}
