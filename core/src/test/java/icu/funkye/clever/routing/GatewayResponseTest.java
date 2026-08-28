package icu.funkye.clever.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GatewayResponseTest {
    @Test
    void streamingResponseRejectsLengthAndTransferEncodingHeaders() {
        assertThatThrownBy(() -> GatewayResponse.stream(200,
                Map.of("Content-Length", "1"), sink -> {}, () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> GatewayResponse.stream(200,
                Map.of("transfer-encoding", "chunked"), sink -> {}, () -> {}))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void abortHookCanReleaseResourcesWhenStreamNeverStarts() {
        AtomicInteger aborts = new AtomicInteger();
        GatewayResponse response = GatewayResponse.stream(200,
                Map.of("content-type", "text/event-stream"), sink -> {}, aborts::incrementAndGet);

        assertThat(response.streaming()).isTrue();
        response.abortStream();
        assertThat(aborts.get()).isEqualTo(1);
    }
}
