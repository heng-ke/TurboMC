package xyz.turbomc.client.script.ai;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AiService.Settings#toString()} 的单元测试。
 *
 * <p>record 的默认实现会把每个分量原样拼进字符串，包括 {@code apiKey}。当前没有任何
 * 日志在打整个 {@code Settings}，但那是「还没发生」，不是「不会发生」——带密钥的类型
 * 应该默认安全。</p>
 */
class AiSettingsTest {

	private static AiService.Settings settings(String apiKey) {
		return new AiService.Settings("https://api.example.com/v1", apiKey, "gpt-4o-mini",
				0.7, 300, 30000, 8, 2);
	}

	@Test
	@DisplayName("toString 不出现明文 apiKey")
	void masksApiKey() {
		String text = settings("sk-secret-value-123").toString();
		assertFalse(text.contains("sk-secret-value-123"), "密钥不得出现在 toString 里：" + text);
		assertTrue(text.contains("apiKey=***"), text);
	}

	@Test
	@DisplayName("没有 key 时不打星号，避免让人以为配了一个")
	void emptyKeyHasNoMask() {
		assertFalse(settings("").toString().contains("***"));
		assertFalse(settings(null).toString().contains("***"));
	}

	@Test
	@DisplayName("其余分量照常可读，便于排查配置问题")
	void keepsOtherFields() {
		String text = settings("k").toString();
		assertTrue(text.contains("gpt-4o-mini"), text);
		assertTrue(text.contains("historyTurns=8"), text);
		assertTrue(text.contains("maxConcurrent=2"), text);
	}
}
