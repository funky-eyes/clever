package icu.funkye.clever.routing;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GatewayResponseTest {
    @Test
    void streamingResponseRejectsLengthAndTransferEncodingHeaders() {
        assertThatThrownBy(() -> GatewayResponse.stream(200, Map.of("Content-Length", "1"), sink -> {}, () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> GatewayResponse.stream(200, Map.of("transfer-encoding", "chunked"), sink -> {}, () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void noStorePreservesAuthChallengeAndExistingResponseBody() {
        byte[] body = "{\"detail\":\"Authentication required\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        GatewayResponse original = new GatewayResponse(
                401, Map.of("content-type", "application/json", "www-authenticate", "Bearer realm=\"clever\""), body);
        GatewayResponse safe = original.withNoStore();

        assertThat(safe.status()).isEqualTo(401);
        assertThat(safe.body()).isEqualTo(body);
        assertThat(safe.headers())
                .containsEntry("content-type", "application/json")
                .containsEntry("www-authenticate", "Bearer realm=\"clever\"")
                .containsEntry("cache-control", "no-store")
                .containsEntry("pragma", "no-cache");
        assertThat(original.headers()).doesNotContainKey("cache-control");
    }

    @Test
    void problemResponseUsesProblemJsonAndEscapesJsonStrings() {
        GatewayResponse response =
                GatewayResponse.problem(400, "bad_input", "Bad \"Request\"", "line one\\path\nline two\t" + (char) 1);

        assertThat(response.status()).isEqualTo(400);
        assertThat(response.headers()).containsEntry("content-type", "application/problem+json; charset=utf-8");
        assertThat(new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo("{\"type\":\"about:blank\",\"title\":\"Bad \\\"Request\\\"\",\"status\":400,"
                        + "\"code\":\"bad_input\",\"detail\":\"line one\\\\path\\nline two\\t\\u0001\"}");
    }

    @Test
    void problemResponseCanOmitOptionalDetail() {
        GatewayResponse response = GatewayResponse.problem(404, "missing", "Not Found", null);

        assertThat(new String(response.body(), StandardCharsets.UTF_8))
                .isEqualTo("{\"type\":\"about:blank\",\"title\":\"Not Found\",\"status\":404,\"code\":\"missing\"}");
    }

    @Test
    void abortHookCanReleaseResourcesWhenStreamNeverStarts() {
        AtomicInteger aborts = new AtomicInteger();
        GatewayResponse response = GatewayResponse.stream(
                200, Map.of("content-type", "text/event-stream"), sink -> {}, aborts::incrementAndGet);

        assertThat(response.streaming()).isTrue();
        response.abortStream();
        assertThat(aborts.get()).isEqualTo(1);
    }
}
