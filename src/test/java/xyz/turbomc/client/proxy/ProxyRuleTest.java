package xyz.turbomc.client.proxy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** ProxyRule 解析单测：账号密码、百分号编码、IPv6 与各种非法输入。 */
class ProxyRuleTest {

	@Test
	@DisplayName("direct / 空串 / null 都解析为直连")
	void directAliases() {
		assertTrue(ProxyRule.parse(null).isDirect());
		assertTrue(ProxyRule.parse("").isDirect());
		assertTrue(ProxyRule.parse("  direct  ").isDirect());
		assertTrue(ProxyRule.parse("DIRECT").isDirect());
		assertEquals("direct", ProxyRule.direct().display());
	}

	@Test
	@DisplayName("带凭据的 socks5：解析出主机、端口、用户名密码")
	void parsesCredentials() {
		ProxyRule rule = ProxyRule.parse("socks5://user:p%40ss%3A1@example.com:1080");
		assertFalse(rule.isDirect());
		assertEquals("example.com", rule.host());
		assertEquals(1080, rule.port());
		assertEquals("user", rule.username());
		assertEquals("p@ss:1", rule.password());
		assertTrue(rule.hasCredentials());
		assertEquals("socks5://example.com:1080", rule.display());
		assertEquals("用户名密码认证", rule.authText());
	}

	@Test
	@DisplayName("展示文本永不包含密码")
	void displayNeverLeaksPassword() {
		ProxyRule rule = ProxyRule.parse("socks5://alice:topsecret@127.0.0.1:1080");
		assertFalse(rule.display().contains("topsecret"));
		assertFalse(rule.display().contains("alice"));
		assertFalse(rule.toString().contains("topsecret"));
		assertFalse(rule.authText().contains("alice"));
	}

	@Test
	@DisplayName("无凭据、只有用户名、空密码都能解析")
	void credentialVariants() {
		ProxyRule noAuth = ProxyRule.parse("socks5://example.com:1080");
		assertNull(noAuth.username());
		assertNull(noAuth.password());
		assertFalse(noAuth.hasCredentials());
		assertEquals("无认证", noAuth.authText());

		ProxyRule userOnly = ProxyRule.parse("socks5://bob@example.com:1080");
		assertEquals("bob", userOnly.username());
		assertEquals("", userOnly.password());
		assertTrue(userOnly.hasCredentials());

		ProxyRule emptyPass = ProxyRule.parse("socks5://bob:@example.com:1080");
		assertEquals("bob", emptyPass.username());
		assertEquals("", emptyPass.password());
	}

	@Test
	@DisplayName("IPv6 字面量去掉方括号")
	void ipv6Host() {
		ProxyRule rule = ProxyRule.parse("socks5://[2001:db8::1]:1080");
		assertEquals("2001:db8::1", rule.host());
		assertEquals(1080, rule.port());
	}

	@Test
	@DisplayName("configString：凭据与特殊字符可原样回读（含 IPv6 方括号与 direct）")
	void configStringRoundTrip() {
		ProxyRule original = ProxyRule.socks5("2001:db8::1", 1080, "u@ser", "p:a#s%s=");
		String text = original.configString();
		assertEquals("socks5://u%40ser:p%3Aa%23s%25s%3D@[2001:db8::1]:1080", text);
		ProxyRule parsed = ProxyRule.parse(text);
		assertEquals(original.host(), parsed.host());
		assertEquals(original.port(), parsed.port());
		assertEquals(original.username(), parsed.username());
		assertEquals(original.password(), parsed.password());
		assertEquals("direct", ProxyRule.direct().configString());
		assertEquals("socks5://example.com:1080", ProxyRule.parse("socks5://example.com:1080").configString());
	}

	@Test
	@DisplayName("非法规则给出可读错误")
	void rejectsInvalid() {
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("http://host:8080"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://host"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://:1080"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://host:99999"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://host:0"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://user:pass@host:port"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://user:pass with space@host:1080"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.parse("socks5://user@:1080"));
	}

	@Test
	@DisplayName("RFC 1929 长度上限：用户名/密码不能超过 255 字节")
	void enforcesRfc1929Lengths() {
		String max = "a".repeat(255);
		ProxyRule ok = ProxyRule.socks5("h", 1080, max, max);
		assertEquals(max, ok.username());
		String tooLong = "a".repeat(256);
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("h", 1080, tooLong, "p"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("h", 1080, "u", tooLong));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("", 1080, null, null));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("h", 0, null, null));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("h", 1080, null, "p"));
		assertThrows(IllegalArgumentException.class, () -> ProxyRule.socks5("h", 1080, "", null));
	}
}
