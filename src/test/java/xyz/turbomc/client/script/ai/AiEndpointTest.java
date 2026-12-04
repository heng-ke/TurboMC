package xyz.turbomc.client.script.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AiService#endpoint} 的单元测试。
 *
 * <p>这个函数决定请求打到哪。它的输入来自配置文件、可被外部编辑，所以「写错了会怎样」
 * 必须明确：要么在发请求之前抛出可读原因，要么根本不接受。真机上区分不了
 * 「地址写错」与「网络不通」——两者都只是「请求失败」。</p>
 */
class AiEndpointTest {
	private static final String FULL = "https://api.example.com/v1/chat/completions";

	@Test
	@DisplayName("只给 base：补上 /chat/completions")
	void appendsPath() {
		assertEquals(FULL, AiService.endpoint("https://api.example.com/v1").toString());
	}

	@Test
	@DisplayName("尾部斜杠被剥掉，不会拼出双斜杠")
	void stripsTrailingSlash() {
		assertEquals(FULL, AiService.endpoint("https://api.example.com/v1/").toString());
		assertEquals(FULL, AiService.endpoint("https://api.example.com/v1///").toString());
	}

	@Test
	@DisplayName("已经写全路径的不重复拼接")
	void keepsFullPath() {
		assertEquals(FULL, AiService.endpoint(FULL).toString());
		assertEquals(FULL, AiService.endpoint(FULL + "/").toString());
	}

	@Test
	@DisplayName("scheme 大小写不影响判定")
	void schemeIsCaseInsensitive() {
		// URI.toString() 保留原样大小写，所以比 scheme 与 path，不比整串
		URI uri = AiService.endpoint("HTTPS://api.example.com/v1");
		assertEquals("https", uri.getScheme().toLowerCase(Locale.ROOT));
		assertEquals("/v1/chat/completions", uri.getPath());
	}

	@Test
	@DisplayName("非 http/https 一律拒绝：配置错误要在发请求前暴露")
	void rejectsNonHttpScheme() {
		assertThrows(IllegalArgumentException.class,
				() -> AiService.endpoint("ftp://api.example.com/v1"));
		assertThrows(IllegalArgumentException.class,
				() -> AiService.endpoint("file:///etc/passwd"));
	}

	@Test
	@DisplayName("缺少协议头：拒绝，且原因里写明要求")
	void rejectsMissingScheme() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> AiService.endpoint("api.example.com/v1"));
		assertTrue(error.getMessage().contains("http/https"),
				"原因要能直接显示给用户，实际是：" + error.getMessage());
	}

	@Test
	@DisplayName("缺少主机名：拒绝")
	void rejectsMissingHost() {
		IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
				() -> AiService.endpoint("http:///v1"));
		assertTrue(error.getMessage().contains("主机名"), error.getMessage());
	}

	@Test
	@DisplayName("空值与 null：拒绝而不是拼出一个相对 URI")
	void rejectsBlank() {
		assertThrows(IllegalArgumentException.class, () -> AiService.endpoint(""));
		assertThrows(IllegalArgumentException.class, () -> AiService.endpoint(null));
	}
}
