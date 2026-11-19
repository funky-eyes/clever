package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Coalesce concurrent JWKS refreshes without caching token identity or authorization. */
class OidcJwksSingleFlightTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String KID = "local-jwks-test";

    @Test
    @Timeout(30)
    void concurrentValidRs256TokensFetchOneJwksPerCacheGeneration() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();

        ObjectNode document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", KID)
                .put("alg", "RS256")
                .put("use", "sig")
                .put("n", unsignedParameter(publicKey.getModulus().toByteArray()))
                .put("e", unsignedParameter(publicKey.getPublicExponent().toByteArray()));
        byte[] jwks = JSON.writeValueAsBytes(document);
        AtomicInteger requests = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            requests.incrementAndGet();
            try {
                // An intentionally slow IdP makes simultaneous cache misses observable.
                try {
                    Thread.sleep(250);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            OidcAuthenticator authenticator = new OidcAuthenticator(
                    issuer,
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(5),
                    HttpClient.newHttpClient());
            String token = signedToken(keys, issuer, KID);

            verifyConcurrently(authenticator, token);
            assertThat(requests.get()).as("initial concurrent cache miss").isEqualTo(1);

            // An unknown kid must still fail closed without refetching during the cooldown.
            assertThatThrownBy(() -> authenticator.verify(signedToken(keys, issuer, "unknown-kid")))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("Unknown OIDC signing key");
            assertThat(requests.get()).isEqualTo(1);

            // The test constructor intentionally uses a 1-second cache TTL.
            Thread.sleep(1_200);
            verifyConcurrently(authenticator, token);
            assertThat(requests.get())
                    .as("concurrent requests after cache expiry")
                    .isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    private static void verifyConcurrently(OidcAuthenticator authenticator, String token) throws Exception {
        int callers = 12;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(callers);
        try {
            List<Future<OidcAuthenticator.OidcIdentity>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting for concurrent start");
                    }
                    return authenticator.verify(token);
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<OidcAuthenticator.OidcIdentity> future : futures) {
                assertThat(future.get(10, TimeUnit.SECONDS).subject()).isEqualTo("concurrent-subject");
            }
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    private static String signedToken(KeyPair keys, String issuer, String kid) throws Exception {
        String header = B64.encodeToString(JSON.writeValueAsBytes(
                JSON.createObjectNode().put("alg", "RS256").put("kid", kid).put("typ", "JWT")));
        long now = Instant.now().getEpochSecond();
        String payload = B64.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                .put("iss", issuer)
                .put("aud", "clever-client")
                .put("sub", "concurrent-subject")
                .put("iat", now - 10)
                .put("exp", now + 300)));
        String input = header + "." + payload;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(keys.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + B64.encodeToString(signature.sign());
    }

    private static String unsignedParameter(byte[] value) {
        return B64.encodeToString(value[0] == 0 ? Arrays.copyOfRange(value, 1, value.length) : value);
    }
}
