package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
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
import java.util.Arrays;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real signed-JWT acceptance for the OIDC aud/azp client-identity binding. */
class OidcAuthorizedPartyBindingTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String CLIENT_ID = "clever-oidc-test";
    private static final String OTHER_CLIENT = "another-relying-party";

    @Test
    void acceptOnlyTokensAuthorizedForThisRelyingParty() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair signingKey = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) signingKey.getPublic();
        ObjectNode jwks = JSON.createObjectNode();
        ObjectNode jwk = jwks.putArray("keys").addObject();
        jwk.put("kty", "RSA");
        jwk.put("use", "sig");
        jwk.put("alg", "RS256");
        jwk.put("kid", "azp-test-key");
        jwk.put("n", encodeUnsigned(publicKey.getModulus()));
        jwk.put("e", encodeUnsigned(publicKey.getPublicExponent()));
        byte[] jwksBody = JSON.writeValueAsBytes(jwks);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, jwksBody.length);
                exchange.getResponseBody().write(jwksBody);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = base + "/issuer";
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            OidcAuthenticator auth = new OidcAuthenticator(
                    issuer,
                    CLIENT_ID,
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(3),
                    ApacheHttpTestClients.bounded(client));

            assertThat(auth.verify(token(signingKey, issuer, CLIENT_ID, null)).subject())
                    .isEqualTo("test-user");
            assertThat(auth.verify(token(signingKey, issuer, CLIENT_ID, CLIENT_ID))
                            .subject())
                    .isEqualTo("test-user");
            assertThat(auth.verify(token(signingKey, issuer, audiences(CLIENT_ID), null))
                            .subject())
                    .isEqualTo("test-user");
            assertThat(auth.verify(token(signingKey, issuer, audiences(CLIENT_ID, OTHER_CLIENT), CLIENT_ID))
                            .subject())
                    .isEqualTo("test-user");

            // The correct aud alone is insufficient when another client is the authorized party.
            assertThatThrownBy(() ->
                            auth.verify(token(signingKey, issuer, audiences(CLIENT_ID, OTHER_CLIENT), OTHER_CLIENT)))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("azp");
            assertThatThrownBy(() -> auth.verify(token(signingKey, issuer, audiences(CLIENT_ID, OTHER_CLIENT), null)))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("azp");
            assertThatThrownBy(() -> auth.verify(token(signingKey, issuer, CLIENT_ID, OTHER_CLIENT)))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("azp");
            assertThatThrownBy(() -> auth.verify(token(signingKey, issuer, CLIENT_ID, "")))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("azp");

            // A present azp must be a single client-id string, not another JSON type.
            for (tools.jackson.databind.JsonNode invalidAzp : new tools.jackson.databind.JsonNode[] {
                JSON.getNodeFactory().nullNode(),
                JSON.getNodeFactory().numberNode(42),
                JSON.getNodeFactory().booleanNode(true),
                audiences(CLIENT_ID),
                JSON.createObjectNode().put("client", CLIENT_ID)
            }) {
                assertThatThrownBy(() -> auth.verify(
                                tokenWithAzpNode(signingKey, issuer, audiences(CLIENT_ID, OTHER_CLIENT), invalidAzp)))
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessageContaining("azp");
            }

            // Even a single-audience token must reject a present but malformed azp.
            for (tools.jackson.databind.JsonNode invalidAzp : new tools.jackson.databind.JsonNode[] {
                JSON.getNodeFactory().nullNode(),
                JSON.getNodeFactory().numberNode(42),
                JSON.getNodeFactory().booleanNode(false),
                audiences(CLIENT_ID),
                JSON.createObjectNode().put("client", CLIENT_ID)
            }) {
                assertThatThrownBy(() -> auth.verify(tokenWithAzpNode(
                                signingKey, issuer, JSON.getNodeFactory().textNode(CLIENT_ID), invalidAzp)))
                        .isInstanceOf(AuthenticationException.class)
                        .hasMessageContaining("azp");
            }
            assertThatThrownBy(() -> auth.verify(token(signingKey, issuer, CLIENT_ID, "   ")))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("azp");

            // This never relaxes the separate mandatory audience check.
            assertThatThrownBy(() -> auth.verify(token(signingKey, issuer, OTHER_CLIENT, CLIENT_ID)))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("audience");
        } finally {
            server.stop(0);
        }
    }

    private static ArrayNode audiences(String... entries) {
        ArrayNode value = JSON.createArrayNode();
        for (String entry : entries) value.add(entry);
        return value;
    }

    private static String token(KeyPair signingKey, String issuer, String audience, String azp) throws Exception {
        return token(signingKey, issuer, JSON.getNodeFactory().textNode(audience), azp);
    }

    private static String token(KeyPair signingKey, String issuer, tools.jackson.databind.JsonNode audience, String azp)
            throws Exception {
        return tokenWithAzpNode(
                signingKey,
                issuer,
                audience,
                azp == null ? null : JSON.getNodeFactory().textNode(azp));
    }

    private static String tokenWithAzpNode(
            KeyPair signingKey,
            String issuer,
            tools.jackson.databind.JsonNode audience,
            tools.jackson.databind.JsonNode azp)
            throws Exception {
        ObjectNode header = JSON.createObjectNode();
        header.put("alg", "RS256");
        header.put("kid", "azp-test-key");
        header.put("typ", "JWT");
        ObjectNode claims = JSON.createObjectNode();
        claims.put("iss", issuer);
        claims.put("sub", "test-user");
        claims.set("aud", audience);
        if (azp != null) claims.set("azp", azp);
        claims.put("iat", Instant.now().minusSeconds(10).getEpochSecond());
        claims.put("exp", Instant.now().plusSeconds(300).getEpochSecond());
        String signingInput = B64.encodeToString(JSON.writeValueAsBytes(header)) + "."
                + B64.encodeToString(JSON.writeValueAsBytes(claims));
        Signature signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(signingKey.getPrivate());
        signer.update(signingInput.getBytes(StandardCharsets.US_ASCII));
        return signingInput + "." + B64.encodeToString(signer.sign());
    }

    private static String encodeUnsigned(BigInteger number) {
        byte[] signed = number.toByteArray();
        return B64.encodeToString(
                signed.length > 1 && signed[0] == 0 ? Arrays.copyOfRange(signed, 1, signed.length) : signed);
    }
}
