package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.Visibility;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VaultCredentialBodyDeadlineTest {

    @Test
    void fullBodyMustCompleteWithinVaultRequestDeadlineAfterHeadersArrive() throws Exception {
        HttpServer vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vault.createContext("/", exchange -> {
            byte[] body = "{\"data\":{\"data\":{\"headers\":{\"Authorization\":\"Bearer late\"}}}}"
                    .getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().flush();
                Thread.sleep(1_500);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // Expected when the client cancels the exchange at the configured deadline.
            } finally {
                exchange.close();
            }
        });
        vault.start();
        try {
            Duration timeout = Duration.ofMillis(250);
            VaultPerUserCredentialProvider provider = provider(vault, timeout, 64 * 1024);
            long started = System.nanoTime();

            assertThatThrownBy(() -> provider.resolve(gateway(), principal())).isInstanceOf(HttpTimeoutException.class);

            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertThat(elapsedMillis).isLessThan(1_000L);
        } finally {
            vault.stop(0);
        }
    }

    @Test
    void responseLimitKeepsExistingVaultFailureContract() throws Exception {
        HttpServer vault = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        vault.createContext("/", exchange -> {
            byte[] body = ("{\"data\":\"" + "x".repeat(8_192) + "\"}").getBytes(StandardCharsets.UTF_8);
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
                // The bounded subscriber may cancel before the server finishes writing.
            } finally {
                exchange.close();
            }
        });
        vault.start();
        try {
            VaultPerUserCredentialProvider provider = provider(vault, Duration.ofSeconds(2), 1024);
            assertThatThrownBy(() -> provider.resolve(gateway(), principal()))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Vault response exceeds configured maximum");
        } finally {
            vault.stop(0);
        }
    }

    private static VaultPerUserCredentialProvider provider(HttpServer server, Duration timeout, int maxBytes) {
        VaultCredentialSettings settings = new VaultCredentialSettings(
                true,
                URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                "vault-token",
                "",
                "secret",
                "contextforge/oauth",
                Duration.ofSeconds(2),
                timeout,
                maxBytes);
        HttpClient http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        return new VaultPerUserCredentialProvider(settings, ApacheHttpTestClients.bounded(http));
    }

    private static Principal principal() {
        return new Principal("alice@example.com", CredentialType.API_TOKEN, Set.of("tools.invoke"), Set.of(), false);
    }

    private static GatewayRecord gateway() {
        return new GatewayRecord(
                "g",
                "gateway",
                "https://mcp.example.com",
                "streamable-http",
                GatewayCredentialResolver.STATIC_BEARER,
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner",
                Map.of("Authorization", "Bearer static"),
                List.of(),
                1,
                1,
                0,
                0,
                0,
                0);
    }
}
