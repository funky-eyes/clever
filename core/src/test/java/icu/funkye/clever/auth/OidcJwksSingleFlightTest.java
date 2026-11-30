package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.InetSocketAddress;
import java.net.URI;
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
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String KID = "local-jwks-test";

    @Test
    @Timeout(30)
    void newSigningKeyRefreshesAfterCooldownAndRetiredKeyIsRejected() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair oldKey = generator.generateKeyPair();
        KeyPair newKey = generator.generateKeyPair();
        var document = new java.util.concurrent.atomic.AtomicReference<>(jwks(oldKey, "old"));
        var requests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            requests.incrementAndGet();
            byte[] body = document.get();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            var authenticator = new OidcAuthenticator(
                    issuer,
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(5),
                    ApacheHttpTestClients.bounded());
            String oldToken = signedToken(oldKey, issuer, "old");
            String newToken = signedToken(newKey, issuer, "new");
            assertThat(authenticator.verify(oldToken)).isNotNull();
            document.set(jwks(newKey, "new"));
            assertThatThrownBy(() -> authenticator.verify(newToken)).isInstanceOf(AuthenticationException.class);
            assertThat(requests).hasValue(1);
            Thread.sleep(1_100);
            assertThat(authenticator.verify(newToken)).isNotNull();
            assertThat(requests).hasValue(2);
            assertThatThrownBy(() -> authenticator.verify(oldToken)).isInstanceOf(AuthenticationException.class);
            assertThat(requests).hasValue(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void discoveryRecoversFromOutageAndPicksUpTheNewJwksAddress() throws Exception {
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair oldKey = generator.generateKeyPair();
        KeyPair newKey = generator.generateKeyPair();
        byte[] oldDocument = jwks(oldKey, "old");
        byte[] newDocument = jwks(newKey, "new");
        var unavailable = new java.util.concurrent.atomic.AtomicBoolean();
        var jwksPath = new java.util.concurrent.atomic.AtomicReference<>("/jwks-a");
        var discoveryRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/openid-configuration", exchange -> {
            discoveryRequests.incrementAndGet();
            if (unavailable.get()) {
                exchange.sendResponseHeaders(503, -1);
            } else {
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                byte[] body = JSON.writeValueAsBytes(
                        JSON.createObjectNode().put("issuer", base).put("jwks_uri", base + jwksPath.get()));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/jwks-a", exchange -> {
            exchange.sendResponseHeaders(200, oldDocument.length);
            exchange.getResponseBody().write(oldDocument);
            exchange.close();
        });
        server.createContext("/jwks-b", exchange -> {
            exchange.sendResponseHeaders(200, newDocument.length);
            exchange.getResponseBody().write(newDocument);
            exchange.close();
        });
        server.start();
        try {
            String issuer = "http://127.0.0.1:" + server.getAddress().getPort();
            var authenticator = new OidcAuthenticator(
                    issuer, "clever-client", null, Duration.ofSeconds(5), ApacheHttpTestClients.bounded());
            String oldToken = signedToken(oldKey, issuer, "old");
            String newToken = signedToken(newKey, issuer, "new");
            assertThat(authenticator.verify(oldToken)).isNotNull();
            unavailable.set(true);
            Thread.sleep(1_100);
            assertThat(authenticator.verify(oldToken)).isNotNull();
            assertThat(discoveryRequests).hasValue(2);
            unavailable.set(false);
            jwksPath.set("/jwks-b");
            Thread.sleep(1_100);
            assertThatThrownBy(() -> authenticator.verify(oldToken)).isInstanceOf(AuthenticationException.class);
            assertThat(authenticator.verify(newToken)).isNotNull();
            assertThat(discoveryRequests).hasValue(3);
        } finally {
            server.stop(0);
        }
    }

    private static byte[] jwks(KeyPair key, String kid) throws Exception {
        var rsa = (RSAPublicKey) key.getPublic();
        ObjectNode document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", kid)
                .put("n", unsignedParameter(rsa.getModulus().toByteArray()))
                .put("e", unsignedParameter(rsa.getPublicExponent().toByteArray()));
        return JSON.writeValueAsBytes(document);
    }

    @Test
    @Timeout(30)
    void refreshesExpiredKeysWhileOtherRequestsUseThePreviousGeneration() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();
        ObjectNode document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", KID)
                .put("n", unsignedParameter(publicKey.getModulus().toByteArray()))
                .put("e", unsignedParameter(publicKey.getPublicExponent().toByteArray()));
        byte[] jwks = JSON.writeValueAsBytes(document);
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch refreshStarted = new CountDownLatch(1);
        CountDownLatch releaseRefresh = new CountDownLatch(1);
        CountDownLatch refreshCompleted = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                if (requests.incrementAndGet() > 1) {
                    refreshStarted.countDown();
                    if (!releaseRefresh.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
                if (requests.get() > 1) refreshCompleted.countDown();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            var authenticator = new OidcAuthenticator(
                    issuer,
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(5),
                    ApacheHttpTestClients.bounded());
            String token = signedToken(keys, issuer, KID);
            authenticator.verify(token);
            Thread.sleep(600); // The test constructor sets a 1-second cache TTL.
            authenticator.verify(token);
            assertThat(requests.get()).isEqualTo(1);
            Thread.sleep(550);
            try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var refreshing = executor.submit(() -> authenticator.verify(token));
                assertThat(refreshStarted.await(2, TimeUnit.SECONDS)).isTrue();
                // A concurrent request may use the previously fetched key while the IdP is slow.
                assertThat(executor.submit(() -> authenticator.verify(token)).get(200, TimeUnit.MILLISECONDS))
                        .isNotNull();
                releaseRefresh.countDown();
                assertThat(refreshing.get(2, TimeUnit.SECONDS)).isNotNull();
            }
            assertThat(requests.get()).isEqualTo(2);
            assertThat(refreshCompleted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            releaseRefresh.countDown();
            server.stop(0);
        }
    }

    @Test
    @Timeout(30)
    void retainsPreviouslyFetchedKeyDuringAnIdpOutage() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();
        ObjectNode document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", KID)
                .put("n", unsignedParameter(publicKey.getModulus().toByteArray()))
                .put("e", unsignedParameter(publicKey.getPublicExponent().toByteArray()));
        byte[] jwks = JSON.writeValueAsBytes(document);
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch refreshFailed = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                if (requests.incrementAndGet() != 2) {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, jwks.length);
                    exchange.getResponseBody().write(jwks);
                } else {
                    exchange.sendResponseHeaders(503, -1);
                }
            } finally {
                exchange.close();
                if (requests.get() > 1) refreshFailed.countDown();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            var authenticator = new OidcAuthenticator(
                    issuer,
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(5),
                    ApacheHttpTestClients.bounded());
            String token = signedToken(keys, issuer, KID);
            authenticator.verify(token);
            Thread.sleep(1_150);
            assertThat(authenticator.verify(token)).isNotNull();
            assertThat(refreshFailed.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(authenticator.verify(token)).isNotNull();
            assertThat(requests).hasValue(2);
            assertThatThrownBy(() -> authenticator.verify(signedToken(keys, issuer, "unknown-kid")))
                    .isInstanceOf(AuthenticationException.class);
            assertThat(requests).hasValue(2);
            Thread.sleep(1_100);
            assertThat(authenticator.verify(token)).isNotNull();
            assertThat(requests).hasValue(3);
        } finally {
            server.stop(0);
        }
    }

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
                    ApacheHttpTestClients.bounded());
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

    @Test
    @Timeout(30)
    void concurrentRefreshFailureIsSharedAndTheNextRequestCanRecover() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair keys = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) keys.getPublic();
        ObjectNode document = JSON.createObjectNode();
        document.putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", KID)
                .put("n", unsignedParameter(publicKey.getModulus().toByteArray()))
                .put("e", unsignedParameter(publicKey.getPublicExponent().toByteArray()));
        byte[] jwks = JSON.writeValueAsBytes(document);
        AtomicInteger requests = new AtomicInteger();
        CountDownLatch releaseFailure = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                if (requests.incrementAndGet() == 1) {
                    try {
                        if (!releaseFailure.await(10, TimeUnit.SECONDS))
                            throw new IllegalStateException("test timeout");
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException(interrupted);
                    }
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, jwks.length);
                    exchange.getResponseBody().write(jwks);
                }
            } finally {
                exchange.close();
            }
        });
        server.start();
        List<Thread> threads = new java.util.concurrent.CopyOnWriteArrayList<>();
        ExecutorService executor = Executors.newFixedThreadPool(8, action -> {
            Thread thread = new Thread(action);
            threads.add(thread);
            return thread;
        });
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            var authenticator = new OidcAuthenticator(
                    issuer,
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(5),
                    ApacheHttpTestClients.bounded());
            String token = signedToken(keys, issuer, KID);
            List<Future<OidcAuthenticator.OidcIdentity>> futures = new ArrayList<>();
            for (int i = 0; i < 8; i++) futures.add(executor.submit(() -> authenticator.verify(token)));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((threads.size() != 8
                            || threads.stream().anyMatch(thread -> Arrays.stream(thread.getStackTrace())
                                    .noneMatch(frame -> frame.getClassName().equals(OidcAuthenticator.class.getName())
                                            && frame.getMethodName().equals("key"))))
                    && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(threads).hasSize(8);
            assertThat(threads).allSatisfy(thread -> assertThat(Arrays.stream(thread.getStackTrace())
                            .anyMatch(frame -> frame.getClassName().equals(OidcAuthenticator.class.getName())
                                    && frame.getMethodName().equals("key")))
                    .isTrue());
            releaseFailure.countDown();
            for (var future : futures) {
                assertThatThrownBy(() -> future.get(5, TimeUnit.SECONDS))
                        .hasCauseInstanceOf(AuthenticationException.class);
            }
            assertThat(requests).hasValue(1);
            assertThatThrownBy(() -> authenticator.verify(token)).isInstanceOf(AuthenticationException.class);
            assertThat(requests).hasValue(1);
            Thread.sleep(1_100);
            assertThat(authenticator.verify(token).subject()).isEqualTo("concurrent-subject");
            assertThat(requests).hasValue(2);
        } finally {
            releaseFailure.countDown();
            executor.shutdownNow();
            server.stop(0);
        }
    }

    private static void verifyConcurrently(OidcAuthenticator authenticator, String token) throws Exception {
        int callers = 12;
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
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
