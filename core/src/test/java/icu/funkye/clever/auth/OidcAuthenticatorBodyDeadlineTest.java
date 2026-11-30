package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OidcAuthenticatorBodyDeadlineTest {
    @Test
    void jwksBodyMustCompleteWithinTotalMetadataDeadline() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            byte[] body = "{\"keys\":[]}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // Expected when the bounded client cancels after the full-body deadline.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            Duration deadline = Duration.ofMillis(250);
            OidcAuthenticator authenticator = authenticator(server, deadline);
            long started = System.nanoTime();

            assertThatThrownBy(() -> authenticator.verify(unsignedProbeToken()))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("timed out");

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMillis).isLessThan(1_000L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void jwksRawBodyLimitFailsClosedBeforeJsonParsing() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            byte[] body =
                    ("{\"keys\":[],\"padding\":\"" + "x".repeat(512 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // The limiting subscriber is expected to cancel the exchange.
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            OidcAuthenticator authenticator = authenticator(server, Duration.ofSeconds(2));
            assertThatThrownBy(() -> authenticator.verify(unsignedProbeToken()))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("too large");
        } finally {
            server.stop(0);
        }
    }

    private static OidcAuthenticator authenticator(HttpServer server, Duration deadline) {
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new OidcAuthenticator(
                base + "/issuer",
                "clever-test",
                URI.create(base + "/jwks"),
                deadline,
                ApacheHttpTestClients.bounded(http));
    }

    private static String unsignedProbeToken() {
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        String header = encoder.encodeToString(
                "{\"alg\":\"RS256\",\"kid\":\"slow\",\"typ\":\"JWT\"}".getBytes(StandardCharsets.UTF_8));
        String payload = encoder.encodeToString("{}".getBytes(StandardCharsets.UTF_8));
        return header + "." + payload + ".AA";
    }
}
