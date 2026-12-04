package xyz.turbomc.client.script.remote;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RemoteProtocol#originAllowed} 的单元测试。
 *
 * <p>这是远程桥唯一的安全边界：放行了不该放行的来源，任何本机进程都能接管游戏；
 * 拦错了，正常浏览器又会连不上且看不出原因。两边的错法都不容易在真机上区分，
 * 所以把两种规则形态（精确 / 端口通配）与它们的边界逐条钉住。</p>
 *
 * <p>刻意不引用 {@code TurboMCConfig.DEFAULT_DEV_ORIGINS}：那个类的静态初始化要读
 * {@code FabricLoader}，纯 JVM 里会直接炸（见 BACKLOG X-38）。这里自带白名单。</p>
 */
class RemoteOriginTest {

	@Test
	@DisplayName("精确规则：命中放行，不命中拒绝")
	void exactMatch() {
		List<String> rules = List.of("https://turbowarp.org", "tw-editor://.");
		assertTrue(RemoteProtocol.originAllowed("https://turbowarp.org", rules));
		assertTrue(RemoteProtocol.originAllowed("tw-editor://.", rules));
		assertFalse(RemoteProtocol.originAllowed("https://evil.example", rules));
	}

	@Test
	@DisplayName("精确规则大小写不敏感（scheme 与 host 按 RFC 如此）")
	void exactMatchIgnoresCase() {
		List<String> rules = List.of("https://turbowarp.org");
		assertTrue(RemoteProtocol.originAllowed("https://TURBOWARP.ORG", rules));
		assertTrue(RemoteProtocol.originAllowed("HTTPS://turbowarp.org", rules));
	}

	@Test
	@DisplayName("端口通配：放行任意端口")
	void wildcardPort() {
		List<String> rules = List.of("http://localhost:*");
		assertTrue(RemoteProtocol.originAllowed("http://localhost:3000", rules));
		assertTrue(RemoteProtocol.originAllowed("http://localhost:1", rules));
	}

	@Test
	@DisplayName("端口通配与精确规则同一套大小写口径")
	void wildcardIgnoresCase() {
		List<String> rules = List.of("HTTP://LOCALHOST:*");
		assertTrue(RemoteProtocol.originAllowed("http://localhost:8080", rules),
				"通配分支必须与精确分支一样忽略大小写，否则「白名单看着写对了却不放行」");
	}

	@Test
	@DisplayName("端口通配保留冒号：不误放行同前缀的其它域名")
	void wildcardKeepsColon() {
		List<String> rules = List.of("http://localhost:*");
		assertFalse(RemoteProtocol.originAllowed("http://localhost.example.com:3000", rules));
		assertFalse(RemoteProtocol.originAllowed("http://localhost.evil", rules));
	}

	@Test
	@DisplayName("不带 :* 的规则不做前缀匹配")
	void plainRuleIsNotPrefix() {
		List<String> rules = List.of("http://localhost");
		assertFalse(RemoteProtocol.originAllowed("http://localhost:3000", rules));
	}

	@Test
	@DisplayName("Origin 缺失按字面量 null 处理，只有显式写 \"null\" 才放行")
	void nullOriginIsLiteral() {
		assertFalse(RemoteProtocol.originAllowed(null, List.of("http://localhost:*")),
				"缺失不等于放行");
		assertTrue(RemoteProtocol.originAllowed(null, List.of("null")));
	}

	@Test
	@DisplayName("空白名单与空规则：一律拒绝")
	void emptyRulesDenyAll() {
		assertFalse(RemoteProtocol.originAllowed("https://turbowarp.org", List.of()));
		assertFalse(RemoteProtocol.originAllowed("https://turbowarp.org", null));
		assertFalse(RemoteProtocol.originAllowed("https://turbowarp.org",
				Arrays.asList("", "   ", null)));
	}

	@Test
	@DisplayName("规则两侧空白被裁掉")
	void rulesAreTrimmed() {
		assertTrue(RemoteProtocol.originAllowed("https://turbowarp.org",
				List.of("  https://turbowarp.org  ")));
	}
}
