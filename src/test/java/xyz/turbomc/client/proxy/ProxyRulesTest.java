package xyz.turbomc.client.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ProxyRules 单测：账号匹配优先级、开关、损坏配置的 failClosed 行为与规则校验。 */
class ProxyRulesTest {

	/** 按 fromRaw 的真实入口拼装规则（键值对交替传入：账号, 规则, 账号, 规则…）。 */
	private static ProxyRules rules(boolean enabled, String defaultRule, String... pairs) {
		Map<String, String> accounts = new LinkedHashMap<>();
		for (int i = 0; i + 1 < pairs.length; i += 2) {
			accounts.put(pairs[i], pairs[i + 1]);
		}
		return ProxyRules.fromRaw(enabled, defaultRule, accounts);
	}

	@Test
	@DisplayName("按账号命中规则，未命中回落到 default")
	void accountMatchAndFallback() {
		ProxyRules rules = rules(true, "direct",
				"Steve", "socks5://u1:p1@1.2.3.4:1080",
				"Alex", "direct");
		ProxyRules.Resolution steve = rules.resolve("Steve");
		assertEquals(ProxyRules.Kind.SOCKS5, steve.kind());
		assertEquals("1.2.3.4", steve.rule().host());
		assertEquals(1080, steve.rule().port());
		assertEquals("u1", steve.rule().username());
		assertEquals("p1", steve.rule().password());

		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve("Alex").kind());
		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve("Nobody").kind());
		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve(null).kind());
	}

	@Test
	@DisplayName("default 可设为 SOCKS5：未列出的账号都走它")
	void defaultSocks() {
		ProxyRules rules = rules(true, "socks5://9.9.9.9:1080", "DirectGuy", "direct");
		ProxyRules.Resolution other = rules.resolve("Other");
		assertEquals(ProxyRules.Kind.SOCKS5, other.kind());
		assertEquals("9.9.9.9", other.rule().host());
		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve("DirectGuy").kind());
	}

	@Test
	@DisplayName("enabled=false 时即使有账号规则也全部直连")
	void disabledTurnsEverythingDirect() {
		ProxyRules rules = rules(false, "socks5://1.1.1.1:1080", "Steve", "socks5://2.2.2.2:1080");
		assertFalse(rules.enabled());
		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve("Steve").kind());
		assertEquals(ProxyRules.Kind.DIRECT, rules.resolve("Other").kind());
	}

	@Test
	@DisplayName("损坏/缺失配置的两个工厂：disabled 直连，broken 一律 BLOCKED")
	void brokenAndDisabledFactories() {
		ProxyRules disabled = ProxyRules.disabled();
		assertFalse(disabled.enabled());
		assertEquals(ProxyRules.Kind.DIRECT, disabled.resolve("Steve").kind());

		ProxyRules broken = ProxyRules.broken("turbomc.json 的 proxy 段无效: 第 1 行");
		assertEquals(ProxyRules.Kind.BLOCKED, broken.resolve("Steve").kind());
		assertEquals(ProxyRules.Kind.BLOCKED, broken.resolve("Other").kind());
		assertNotNull(broken.resolve("Other").reason());
		assertTrue(broken.describe().contains("proxy 段无效"));
		assertFalse(broken.describe().contains("p1"));
	}

	@Test
	@DisplayName("fromRaw：账号映射与默认规则经 configString 往返后凭据/特殊字符不丢失")
	void fromRawRoundTrip() {
		Map<String, String> raw = new LinkedHashMap<>();
		raw.put("Steve", ProxyRule.socks5("1.2.3.4", 1080, "user", "p@ss:#%").configString());
		raw.put("Alex", ProxyRule.direct().configString());
		ProxyRules parsed = ProxyRules.fromRaw(true, "socks5://u2:p2@5.6.7.8:1080", raw);
		assertTrue(parsed.enabled());
		assertTrue(parsed.failClosed());
		assertEquals("5.6.7.8", parsed.defaultRule().host());
		assertEquals("u2", parsed.defaultRule().username());
		assertEquals("p2", parsed.defaultRule().password());
		ProxyRules.Resolution steve = parsed.resolve("Steve");
		assertEquals(ProxyRules.Kind.SOCKS5, steve.kind());
		assertEquals("p@ss:#%", steve.rule().password());
		assertEquals(ProxyRules.Kind.DIRECT, parsed.resolve("Alex").kind());
		assertFalse(ProxyRules.fromRaw(false, "direct", Map.of()).enabled());
	}

	@Test
	@DisplayName("fromRaw 校验：默认规则/账号规则非法、空账号名都带上下文报错")
	void rejectsInvalidRules() {
		assertThrows(IllegalArgumentException.class, () -> ProxyRules.fromRaw(true, "bogus", Map.of()));
		// 错误信息要带账号名，方便定位是哪一条写错
		IllegalArgumentException badRule = assertThrows(IllegalArgumentException.class,
				() -> ProxyRules.fromRaw(true, "direct", Map.of("Steve", "http://1.2.3.4:80")));
		assertTrue(badRule.getMessage().contains("Steve"), badRule.getMessage());
		IllegalArgumentException badDefault = assertThrows(IllegalArgumentException.class,
				() -> ProxyRules.fromRaw(true, "not-a-uri", Map.of()));
		assertTrue(badDefault.getMessage().contains("default"), badDefault.getMessage());
		IllegalArgumentException emptyAccount = assertThrows(IllegalArgumentException.class,
				() -> ProxyRules.fromRaw(true, "direct", Map.of("  ", "direct")));
		assertTrue(emptyAccount.getMessage().contains("空账号名"), emptyAccount.getMessage());
	}

	@Test
	@DisplayName("fromRaw：账号名去除首尾空白后匹配")
	void trimsAccountNames() {
		ProxyRules rules = ProxyRules.fromRaw(true, "direct", Map.of("  Steve  ", "socks5://u:p@1.2.3.4:1080"));
		assertEquals(ProxyRules.Kind.SOCKS5, rules.resolve("Steve").kind());
	}

	@Test
	@DisplayName("describe 摘要不暴露凭据")
	void describeHidesCredentials() {
		ProxyRules rules = rules(true, "socks5://u1:p1@1.2.3.4:1080");
		String text = rules.describe();
		assertTrue(text.contains("byAccount=0"));
		assertFalse(text.contains("p1"));
		assertFalse(text.contains("u1"));
	}
}
