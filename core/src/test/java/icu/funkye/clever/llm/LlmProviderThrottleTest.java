package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.net.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class LlmProviderThrottleTest {
    @Test
    void onlyAScopedOpenAiAccountWithAStructured429CanReportQuotaExhaustion() throws Exception {
        var headers = headers("application/json; charset=utf-8");
        byte[] exhausted = bytes(
                """
                {"error":{"code":"insufficient_quota","message":"private error detail"}}
                """);
        assertThat(LlmProviderThrottle.quotaExhausted(429, headers, exhausted)).isFalse();
        assertThat(LlmProviderThrottle.inspectOpenAi(
                        "anthropic", () -> LlmProviderThrottle.quotaExhausted(429, headers, exhausted)))
                .isFalse();
        LlmProviderThrottle.inspectOpenAi("openai", () -> {
            assertThat(LlmProviderThrottle.quotaExhausted(429, headers, exhausted))
                    .isTrue();
            assertThat(LlmProviderThrottle.quotaExhausted(503, headers, exhausted))
                    .isFalse();
            assertThat(LlmProviderThrottle.quotaExhausted(429, headers("text/plain"), exhausted))
                    .isFalse();
            assertThat(LlmProviderThrottle.quotaExhausted(
                            429, headers("application/json", "application/json"), exhausted))
                    .isFalse();
            assertThat(
                            LlmProviderThrottle.quotaExhausted(
                                    429,
                                    headers,
                                    bytes(
                                            """
                    {"error":{"message":"insufficient_quota"}}
                    """)))
                    .isFalse();
            assertThat(
                            LlmProviderThrottle.quotaExhausted(
                                    429,
                                    headers,
                                    bytes(
                                            """
                    {"error":{"code":"rate_limit_exceeded"}}
                    """)))
                    .isFalse();
            assertThat(LlmProviderThrottle.quotaExhausted(
                            429, headers, bytes(new String(exhausted, StandardCharsets.UTF_8) + " ".repeat(4096))))
                    .isFalse();
            return null;
        });
    }

    private static HttpHeaders headers(String... contentTypes) {
        return HttpHeaders.of(Map.of("Content-Type", List.of(contentTypes)), (name, value) -> true);
    }

    private static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }
}
