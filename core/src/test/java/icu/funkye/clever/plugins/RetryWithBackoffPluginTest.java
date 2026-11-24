package icu.funkye.clever.plugins;

import icu.funkye.clever.plugins.builtin.RetryWithBackoffPlugin;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class RetryWithBackoffPluginTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final RetryWithBackoffPlugin plugin = new RetryWithBackoffPlugin();

    @Test
    void retriesConfiguredTransientStatusOnlyWithinBudget() throws Exception {
        var config = JSON.readTree(
                """
                {"max_retries":2,"backoff_base_ms":200,"max_backoff_ms":5000,
                 "retry_on_status":[429,500,502,503,504],"jitter":false,"check_text_content":false}
                """);
        var failed = JSON.readTree("{\"isError\":true,\"_meta\":{\"httpStatus\":503}}");
        var context = context(failed);

        assertThat(plugin.onToolRetry(context, 0, config)).isEqualTo(ToolRetryDirective.retryAfter(200));
        assertThat(plugin.onToolRetry(context, 1, config)).isEqualTo(ToolRetryDirective.retryAfter(400));
        assertThat(plugin.onToolRetry(context, 2, config)).isEqualTo(ToolRetryDirective.none());
    }

    @Test
    void doesNotRetryNonTransientHttpErrorOrSuccess() throws Exception {
        var config = JSON.readTree("{\"max_retries\":2,\"jitter\":false}");
        assertThat(plugin.onToolRetry(
                                context(JSON.readTree("{\"isError\":true,\"_meta\":{\"httpStatus\":400}}")), 0, config)
                        .retry())
                .isFalse();
        assertThat(plugin.onToolRetry(context(JSON.readTree("{\"isError\":false}")), 0, config)
                        .retry())
                .isFalse();
    }

    @Test
    void retriesMcpIsErrorWithoutHttpStatusAndValidatesBounds() throws Exception {
        var config = JSON.readTree("{\"max_retries\":1,\"backoff_base_ms\":0,\"max_backoff_ms\":0,\"jitter\":false}");
        assertThat(plugin.onToolRetry(context(JSON.readTree("{\"isError\":true}")), 0, config)
                        .retry())
                .isTrue();
        assertThat(plugin.validateToolBindingConfig(JSON.readTree("{\"max_retries\":11}")))
                .isNotEmpty();
        assertThat(plugin.validateToolBindingConfig(
                        JSON.readTree("{\"backoff_base_ms\":5001,\"max_backoff_ms\":5000}")))
                .isNotEmpty();
    }

    private static ToolPostInvokeContext context(tools.jackson.databind.JsonNode result) {
        return new ToolPostInvokeContext(
                "remote",
                JSON.createObjectNode(),
                result,
                "user-1",
                "session",
                Set.of("tools.execute"),
                Set.of("finance"),
                "server-1",
                "model",
                "finance");
    }
}
