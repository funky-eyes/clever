package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpOidcSnapshotAuthenticationTest {
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String CLIENT = "snapshot-client";

    @Test
    void verifiesRealOidcSignatureAndRechecksCurrentAuthorizationWithoutStores() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair key = generator.generateKeyPair();
        KeyPair wrongKey = generator.generateKeyPair();
        var publicKey = (RSAPublicKey) key.getPublic();
        var json = JsonMapper.builderWithJackson2Defaults().build();
        var jwks = json.createObjectNode();
        var jwk = jwks.putArray("keys").addObject();
        jwk.put("kty", "RSA")
                .put("use", "sig")
                .put("alg", "RS256")
                .put("kid", "snapshot-key")
                .put("n", unsigned(publicKey.getModulus()))
                .put("e", unsigned(publicKey.getPublicExponent()));
        byte[] body = json.writeValueAsBytes(jwks);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            String issuer = "https://issuer.example/issuer";
            var oidc = new OidcAuthenticator(
                    issuer, CLIENT, URI.create(base + "/jwks"), Duration.ofSeconds(3), ApacheHttpTestClients.bounded());
            var jwt = new LocalJwtService(Optional.of("snapshot-oidc-local-test-secret-at-least-32-characters"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    failing(ApiTokenStore.class),
                    failing(IdentityStore.class),
                    new SessionTokenService(failing(SessionTokenStore.class)),
                    null,
                    oidc);
            var revoked = new AtomicBoolean();
            var resolutions = new AtomicInteger();
            DataPlaneAuthenticationSnapshot snapshot = new DataPlaneAuthenticationSnapshot() {
                @Override
                public Principal authenticate(LocalJwtService.TokenClaims claims, long now, boolean configured) {
                    throw new AssertionError("OIDC token must not be interpreted as a local token");
                }

                @Override
                public Principal authenticateOidc(OidcAuthenticator.OidcIdentity identity)
                        throws AuthenticationException {
                    resolutions.incrementAndGet();
                    assertThat(identity.issuer()).isEqualTo(issuer);
                    assertThat(identity.subject()).isEqualTo("subject");
                    if (revoked.get()) throw new AuthenticationException("User unavailable");
                    return Principal.bootstrap();
                }
            };
            long now = Instant.now().getEpochSecond();
            var valid = bearer(token(key, issuer, CLIENT, now + 600));
            assertThat(auth.authenticateMcpSnapshot(valid, snapshot).authenticated())
                    .isTrue();
            assertThat(resolutions).hasValue(1);
            assertThatThrownBy(() ->
                            auth.authenticateMcpSnapshot(bearer(token(wrongKey, issuer, CLIENT, now + 600)), snapshot))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(
                            bearer(token(key, issuer, "wrong-client", now + 600)), snapshot))
                    .isInstanceOf(AuthenticationException.class);
            assertThatThrownBy(
                            () -> auth.authenticateMcpSnapshot(bearer(token(key, issuer, CLIENT, now - 600)), snapshot))
                    .isInstanceOf(AuthenticationException.class);
            assertThat(resolutions).hasValue(1);
            revoked.set(true);
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(valid, snapshot))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("User unavailable");
            assertThat(resolutions).hasValue(2);

            var ds = new org.h2.jdbcx.JdbcDataSource();
            ds.setURL("jdbc:h2:mem:signed_oidc_" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            new icu.funkye.clever.persistence.JdbcSchemaMigrator(
                            ds, icu.funkye.clever.persistence.StandardDatabaseDialect.H2)
                    .migrate();
            var identities = new icu.funkye.clever.persistence.jdbc.JdbcIdentityStore(ds);
            identities.ensureBuiltInRoles();
            var user = identities.findOrCreateOidcUser(issuer, "subject", "oidc", null, false, "OIDC User", true);
            var loader =
                    icu.funkye.clever.persistence.jdbc.JdbcAuthenticationSnapshotLoader.forOidcCandidateTesting(ds);
            var mapped = loader.load();
            assertThat(auth.authenticateMcpSnapshot(valid, mapped)
                            .userIdentity()
                            .id())
                    .isEqualTo(user.id());
            var team = identities.createTeam("OIDC team", null, null, List.of());
            var invitation = identities.addPendingExternalTeamMember(
                    team.id(), new PendingExternalMemberSeed(issuer, "subject", null, "viewer"));
            var pending = loader.load();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(valid, pending))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("invitation");
            assertThat(identities.listPendingExternalTeamMembers(team.id())).containsExactly(invitation);
            assertThat(auth.authenticateMcpSnapshot(valid, mapped)
                            .userIdentity()
                            .id())
                    .isEqualTo(user.id());
            assertThat(identities.removePendingExternalTeamMember(team.id(), invitation.id()))
                    .isTrue();
            try (var connection = ds.getConnection();
                    var disable = connection.prepareStatement("UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
                disable.setString(1, user.id());
                assertThat(disable.executeUpdate()).isEqualTo(1);
            }
            var disabled = loader.load();
            assertThatThrownBy(() -> auth.authenticateMcpSnapshot(valid, disabled))
                    .isInstanceOf(AuthenticationException.class)
                    .hasMessageContaining("User unavailable");
        } finally {
            server.stop(0);
        }
    }

    private static String token(KeyPair key, String issuer, String audience, long exp) throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        String header = B64.encodeToString(json.writeValueAsBytes(json.createObjectNode()
                .put("alg", "RS256")
                .put("kid", "snapshot-key")
                .put("typ", "JWT")));
        String claims = B64.encodeToString(json.writeValueAsBytes(json.createObjectNode()
                .put("iss", issuer)
                .put("aud", audience)
                .put("sub", "subject")
                .put("exp", exp)));
        String signed = header + "." + claims;
        var signer = Signature.getInstance("SHA256withRSA");
        signer.initSign(key.getPrivate());
        signer.update(signed.getBytes(StandardCharsets.US_ASCII));
        return signed + "." + B64.encodeToString(signer.sign());
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) bytes = java.util.Arrays.copyOfRange(bytes, 1, bytes.length);
        return B64.encodeToString(bytes);
    }

    private static GatewayRequest bearer(String token) {
        return new GatewayRequest(
                "POST", "/mcp", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T failing(Class<T> type) {
        return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (p, method, args) -> {
            throw new AssertionError("Unexpected live store access: " + type.getSimpleName());
        });
    }
}
