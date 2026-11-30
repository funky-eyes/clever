package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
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
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** A JWKS kid is a unique key selector, not an order-dependent overwrite slot. */
class OidcDuplicateJwksKidTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();

    @Test
    void duplicateSigningKidIsRejectedEvenWhenOneKeyMatchesSignature() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair first = generator.generateKeyPair();
        KeyPair second = generator.generateKeyPair();

        // A provider's response may contain conflicting keys in either order.
        assertDuplicateRejected(first, second, first);
        assertDuplicateRejected(second, first, first);
        assertDuplicateRejected(first, first, first);
    }

    @Test
    void uniqueKidEntriesStillPermitValidRs256Authentication() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair first = generator.generateKeyPair();
        KeyPair second = generator.generateKeyPair();
        ObjectNode document = JSON.createObjectNode();
        ArrayNode keys = document.putArray("keys");
        addKey(keys, "first", first);
        addKey(keys, "second", second);
        withServer(document, (auth, issuer) -> {
            assertThat(auth.verify(signed(first, issuer, "first")).subject()).isEqualTo("test-subject");
            assertThat(auth.verify(signed(second, issuer, "second")).subject()).isEqualTo("test-subject");
        });
    }

    private static void assertDuplicateRejected(KeyPair one, KeyPair two, KeyPair signer) throws Exception {
        ObjectNode document = JSON.createObjectNode();
        ArrayNode keys = document.putArray("keys");
        addKey(keys, "duplicate", one);
        addKey(keys, "duplicate", two);
        withServer(
                document, (auth, issuer) -> assertThatThrownBy(() -> auth.verify(signed(signer, issuer, "duplicate")))
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessageContaining("duplicate signing key ids"));
    }

    private static void addKey(ArrayNode keys, String kid, KeyPair pair) {
        RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        keys.addObject()
                .put("kty", "RSA")
                .put("alg", "RS256")
                .put("use", "sig")
                .put("kid", kid)
                .put("n", unsigned(publicKey.getModulus().toByteArray()))
                .put("e", unsigned(publicKey.getPublicExponent().toByteArray()));
    }

    private static String unsigned(byte[] bytes) {
        return B64.encodeToString(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }

    private static String signed(KeyPair pair, String issuer, String kid) throws Exception {
        String header = B64.encodeToString(JSON.writeValueAsBytes(
                JSON.createObjectNode().put("alg", "RS256").put("kid", kid).put("typ", "JWT")));
        long now = Instant.now().getEpochSecond();
        String payload = B64.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                .put("iss", issuer)
                .put("aud", "clever-client")
                .put("sub", "test-subject")
                .put("iat", now - 10)
                .put("exp", now + 300)));
        String input = header + "." + payload;
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initSign(pair.getPrivate());
        signature.update(input.getBytes(StandardCharsets.US_ASCII));
        return input + "." + B64.encodeToString(signature.sign());
    }

    private static void withServer(ObjectNode document, Verification assertion) throws Exception {
        byte[] jwks = JSON.writeValueAsBytes(document);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwks.length);
                exchange.getResponseBody().write(jwks);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            OidcAuthenticator auth = new OidcAuthenticator(
                    base + "/issuer",
                    "clever-client",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(3),
                    ApacheHttpTestClients.bounded());
            assertion.check(auth, base + "/issuer");
        } finally {
            server.stop(0);
        }
    }

    @FunctionalInterface
    private interface Verification {
        void check(OidcAuthenticator auth, String issuer) throws Exception;
    }
}
