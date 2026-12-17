package xyz.turbomc.client.script.remote;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** RemoteAuth 单测：令牌比较过宽（空值放行/大小写不一致）或过窄都难在游戏内区分，逐条钉住。 */
class RemoteAuthTest {

	@Test
	@DisplayName("生成的令牌：长度固定、只含 Crockford 字符表、不重复")
	void generatedTokenShape() {
		Set<String> seen = new HashSet<>();
		for (int i = 0; i < 200; i++) {
			String token = RemoteAuth.newToken();
			assertEquals(RemoteAuth.TOKEN_LENGTH, token.length());
			assertTrue(token.matches("[0-9A-HJKMNP-TV-Z]+"),
					"只应出现 Crockford Base32（已去掉 I/L/O/U）：" + token);
			assertTrue(seen.add(token), "200 次生成出现重复，随机源有问题");
		}
	}

	@Test
	@DisplayName("归一化：去分隔符、去空白、转大写")
	void normalizeStripsAndUppercases() {
		assertEquals("A7K29XMD3QRF", RemoteAuth.normalize("a7k2-9xmd-3qrf"));
		assertEquals("A7K29XMD3QRF", RemoteAuth.normalize(" A7K2 9XMD 3QRF "));
		assertEquals("", RemoteAuth.normalize(null));
		assertEquals("", RemoteAuth.normalize("   "));
	}

	@Test
	@DisplayName("比较：分隔符与大小写不影响结果")
	void matchesIgnoresFormatting() {
		String token = "A7K29XMD3QRF";
		assertTrue(RemoteAuth.matches("A7K29XMD3QRF", token));
		assertTrue(RemoteAuth.matches("a7k2-9xmd-3qrf", token), "用户抄成小写或带分隔符应当通过");
		assertTrue(RemoteAuth.matches("A7K2-9XMD-3QRF", token));
	}

	@Test
	@DisplayName("比较：错误令牌一律不通过")
	void matchesRejectsWrongToken() {
		String token = "A7K29XMD3QRF";
		assertFalse(RemoteAuth.matches("A7K29XMD3QRG", token), "最后一位不同");
		assertFalse(RemoteAuth.matches("A7K29XMD3QR", token), "少一位");
		assertFalse(RemoteAuth.matches("A7K29XMD3QRFX", token), "多一位");
		assertFalse(RemoteAuth.matches("", token));
		assertFalse(RemoteAuth.matches(null, token));
	}

	@Test
	@DisplayName("比较：期望值为空一律拒绝（未生成令牌不等于无认证）")
	void emptyExpectedDeniesAll() {
		assertFalse(RemoteAuth.matches("ANYTHING", ""));
		assertFalse(RemoteAuth.matches("", ""));
		assertFalse(RemoteAuth.matches(null, null));
	}

	@Test
	@DisplayName("展示格式：每 4 字符一组")
	void formatsInGroups() {
		assertEquals("A7K2-9XMD-3QRF", RemoteAuth.format("a7k29xmd3qrf"));
		assertEquals("", RemoteAuth.format(""));
		assertEquals("", RemoteAuth.format(null));
	}

	@Test
	@DisplayName("手动令牌：至少 8 位字母数字")
	void manualTokenRules() {
		assertTrue(RemoteAuth.isAcceptableManual("abcd1234"));
		assertTrue(RemoteAuth.isAcceptableManual("ABCD-1234"), "分隔符归一化后仍是字母数字");
		assertFalse(RemoteAuth.isAcceptableManual("abc123"), "过短");
		assertFalse(RemoteAuth.isAcceptableManual(""), "空");
		assertFalse(RemoteAuth.isAcceptableManual("abcd 1234!"), "含符号会被归一化改变语义，不接受");
		assertFalse(RemoteAuth.isAcceptableManual("密码密码密码密码"), "非 ASCII");
	}

	@Test
	@DisplayName("回环判定：0.0.0.0 与内网地址都不是回环")
	void loopbackDetection() {
		assertTrue(RemoteAuth.isLoopback("127.0.0.1"));
		assertTrue(RemoteAuth.isLoopback("127.1.2.3"));
		assertTrue(RemoteAuth.isLoopback("localhost"));
		assertTrue(RemoteAuth.isLoopback("::1"));
		assertTrue(RemoteAuth.isLoopback(""), "空值按默认回环处理");
		assertFalse(RemoteAuth.isLoopback("0.0.0.0"), "通配监听必须被当作对局域网开放");
		assertFalse(RemoteAuth.isLoopback("192.168.1.5"));
		assertFalse(RemoteAuth.isLoopback("::"));
	}

	@Test
	@DisplayName("绑定地址：只接受 IP 字面量，拒绝域名与越界段")
	void bindAddressValidation() {
		assertTrue(RemoteAuth.isValidBindAddress("127.0.0.1"));
		assertTrue(RemoteAuth.isValidBindAddress("0.0.0.0"));
		assertTrue(RemoteAuth.isValidBindAddress("192.168.1.5"));
		assertTrue(RemoteAuth.isValidBindAddress("localhost"));
		assertFalse(RemoteAuth.isValidBindAddress("192.168.1.256"), "段越界");
		assertFalse(RemoteAuth.isValidBindAddress("example.com"), "域名要发 DNS 查询，而绑定在主线程");
		assertFalse(RemoteAuth.isValidBindAddress("192.168.1"), "段数不对");
		assertFalse(RemoteAuth.isValidBindAddress(""), "空");
		assertFalse(RemoteAuth.isValidBindAddress(null));
	}
}
