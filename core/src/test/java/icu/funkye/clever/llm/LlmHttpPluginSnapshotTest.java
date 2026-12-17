package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;

import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The router-level LLM snapshot hook must treat a missing snapshot as "no policy available" and fail closed. It
 * must never turn an absent snapshot into an unchecked request or a null pointer error.
 */
class LlmHttpPluginSnapshotTest {
    private static final String CHAT = "/v1/chat/completions";
    private static final String BODY = "{\"model\":\"chat\",\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}";

    @Test
    void aRequestArrivingWithoutASnapshotIsRefusedAsUnavailable() throws Exception {
        // The supplier reports no snapshot at all, as it does when the last one has expired.
        Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> missing = () -> null;
        var router = new Router();
        LlmHttpPluginSnapshot.configure(router, PluginPipeline.disabled(), missing);

        try (var gateway = new NettyHttp1TestServer(router)) {
            var response = gateway.post(CHAT, null, BODY);
            // Refused as unavailable. It is neither answered by an unguarded handler nor reported as an
            // internal error.
            assertThat(response.statusCode()).as(response.body()).isEqualTo(503);
            assertThat(response.body()).doesNotContain("internal_error");
        }
    }
}
