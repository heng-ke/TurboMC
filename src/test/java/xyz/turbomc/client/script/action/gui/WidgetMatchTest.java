package xyz.turbomc.client.script.action.gui;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控件名称匹配与几何的两个纯函数。
 *
 * <p>只断言不碰 Minecraft 类的部分：{@code ScreenWidgets} 里凡是 `instanceof` 具体控件的
 * 分支都要真客户端，进不了单测；但「名称怎么算相等」和「中心点怎么算」这两件事恰恰是
 * 脚本作者最容易踩坑的地方——匹配错的表现是「点到了旁边的按钮」，且不会报错，
 * 所以必须在纯逻辑层面钉住。</p>
 */
class WidgetMatchTest {

	@Test
	@DisplayName("名称匹配用包含，能命中带状态后缀的控件")
	void contains() {
		assertTrue(ScreenWidgets.matches("音量：50%", "音量"),
				"原版控件常把状态拼进文本，相等匹配会一个都点不到");
		assertTrue(ScreenWidgets.matches("完成", "完成"));
		assertFalse(ScreenWidgets.matches("取消", "完成"));
	}

	@Test
	@DisplayName("名称匹配忽略大小写")
	void caseInsensitive() {
		assertTrue(ScreenWidgets.matches("Done", "done"));
		assertTrue(ScreenWidgets.matches("SEARCH", "Search"));
	}

	@Test
	@DisplayName("格式码要先去掉再比，否则带颜色的文本永远匹配不上")
	void stripsFormatting() {
		assertEquals("完成", ScreenWidgets.stripFormatting("\u00a7a完成"));
		assertEquals("确定", ScreenWidgets.stripFormatting("\u00a7l\u00a7c确定"));
		assertTrue(ScreenWidgets.matches("\u00a7a完成", "完成"));
		assertTrue(ScreenWidgets.matches("完成", "\u00a7a完成"),
				"搜索词自己带格式码时同样要剥掉");
	}

	@Test
	@DisplayName("空搜索词一律不匹配——空串命中所有控件是最危险的行为")
	void emptyNeedle() {
		assertFalse(ScreenWidgets.matches("完成", ""));
		assertFalse(ScreenWidgets.matches("完成", "   "));
		assertFalse(ScreenWidgets.matches("", ""),
				"空标签配空搜索词同样不能算命中");
	}

	@Test
	@DisplayName("首尾空白要忽略，脚本里的空格不该改变结果")
	void trims() {
		assertTrue(ScreenWidgets.matches("  完成  ", " 完成 "));
		assertTrue(ScreenWidgets.matches("完成", " 完成"));
	}

	@Test
	@DisplayName("中心点按几何算，点击从中心命中以避开描边")
	void center() {
		WidgetInfo info = new WidgetInfo(
				0, "widget", "button", "运行", "", 10, 24, 40, 20,
				0d, true, true, true, 0);
		assertEquals(30, info.centerX(), "10 + 40/2");
		assertEquals(34, info.centerY(), "24 + 20/2");
	}
}
