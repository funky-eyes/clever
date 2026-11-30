package icu.funkye.clever.routing;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ForwardedForPropagationTest {
    @Test
    void appendsOnlyTheImmediateSocketPeerAfterTheExistingChain() throws Exception {
        String forwardedFor = ForwardedFor.appendImmediatePeerAddress(
                List.of("8.8.8.8", "10.1.0.4"), new InetSocketAddress("10.1.0.9", 12345));

        assertThat(forwardedFor).isEqualTo("8.8.8.8, 10.1.0.4, 10.1.0.9");
    }

    @Test
    void distinguishesGloballyReachableAddressesFromPrivateAndSpecialUseRanges() {
        assertThat(ForwardedFor.isPublicAddress("8.8.8.8")).isTrue();
        assertThat(ForwardedFor.isPublicAddress("198.51.100.8")).isFalse();
        assertThat(ForwardedFor.isPublicAddress("2001:4860:4860::8888")).isTrue();
        assertThat(ForwardedFor.isPublicAddress("2001:db8::8")).isFalse();
    }

    @Test
    void sharedApacheTransportKeepsTheHeadersChosenByItsCaller() throws Exception {
        AtomicReference<String> observedForwardedFor = new AtomicReference<>();
        AtomicReference<String> observedMethod = new AtomicReference<>();
        AtomicReference<String> observedRequestId = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/probe", exchange -> {
            observedForwardedFor.set(exchange.getRequestHeaders().getFirst("X-Forwarded-For"));
            observedMethod.set(exchange.getRequestMethod());
            observedRequestId.set(exchange.getRequestHeaders().getFirst("X-Request-Id"));
            byte[] response = "ok".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var body = exchange.getResponseBody()) {
                body.write(response);
            }
        });
        server.start();
        try {
            String inboundChain = ForwardedFor.appendImmediatePeerAddress(
                    List.of("8.8.8.8, 10.1.0.4"), new InetSocketAddress("10.1.0.9", 12345));
            HttpRequest outbound = HttpRequest.newBuilder()
                    .uri(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/probe"))
                    .header("X-Forwarded-For", "192.0.2.250")
                    .header("X-Request-Id", "request-7")
                    .POST(HttpRequest.BodyPublishers.ofString("payload"))
                    .build();

            var response = ForwardedForContext.call(inboundChain, () -> ApacheHttpTestClients.bounded()
                    .send(
                            outbound,
                            "payload".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                            Duration.ofSeconds(3),
                            128));

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(observedForwardedFor.get()).isEqualTo("192.0.2.250");
            assertThat(observedMethod.get()).isEqualTo("POST");
            assertThat(observedRequestId.get()).isEqualTo("request-7");
            assertThat(ForwardedForContext.current()).isNull();
        } finally {
            server.stop(0);
        }
    }
}
