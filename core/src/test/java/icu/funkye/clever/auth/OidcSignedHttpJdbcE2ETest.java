package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Signed external-Bearer / JWKS -> AuthService -> JDBC -> real Netty HTTP acceptance.
 * This is NOT an interactive OIDC code-flow / Keycloak-browser E2E.
 */
class OidcSignedHttpJdbcE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final String KID = "oidc-live-http-jdbc-key";

    @Test
    void signedExternalIdentityNeverInheritsAdminClaimsOrAnExistingUsersEmail() throws Exception {
        try (Fixture f = Fixture.start()) {
            UserRecord existingAdmin = f.identities.createUser(
                    "owner", "owner@example.test", null, "unused-password", true, List.of());
            // Model the GA packaged default: an external identity is explicitly pre-provisioned,
            // so authentication is deterministic even with OIDC JIT disabled.
            UserRecord external = f.identities.findOrCreateOidcUser(
                    f.issuer, "external-subject", "owner", "owner@example.test", true, null, true);
            assertThat(external.id()).isNotEqualTo(existingAdmin.id());
            assertThat(external.admin()).isFalse();
            assertThat(external.email()).isNull();
            ObjectNode tokenClaims = f.claims("external-subject");
            tokenClaims.put("preferred_username", "owner");
            tokenClaims.put("email", "owner@example.test");
            tokenClaims.put("email_verified", true);
            tokenClaims.put("is_admin", true);
            tokenClaims.putArray("roles").add("platform_admin");
            String signedToken = f.sign(tokenClaims);

            // This is a real JWT signature/JWKS fetch and authenticated Netty route,
            // NOT a mocked Principal injected into an HTTP handler.
            assertThat(f.http.get("/teams", signedToken).statusCode()).isEqualTo(200);
            assertThat(f.http.get("/users", signedToken).statusCode()).isEqualTo(403);
            assertThat(f.identities.listUsers()).hasSize(2);

            // The same unexpired IdP JWT must lose access as soon as JDBC disables the user.
            try (Connection connection = f.database.getConnection();
                 PreparedStatement update = connection.prepareStatement(
                         "UPDATE clever_user SET enabled=FALSE WHERE id=?")) {
                update.setString(1, external.id());
                assertThat(update.executeUpdate()).isEqualTo(1);
            }
            assertThat(f.http.get("/teams", signedToken).statusCode()).isEqualTo(401);
            assertThat(f.identities.listUsers()).hasSize(2);
        }
    }

    @Test
    void invalidSignatureIssuerAudienceAndAzpRejectEvenPreprovisionedIdentities() throws Exception {
        try (Fixture f = Fixture.start()) {
            // Pre-provision each subject (including the wrong issuer) so a verifier bug
            // cannot be masked by the packaged JVM's JIT-disabled deployment profile.
            for (String subject : List.of("never-created-audience", "never-created-expired",
                    "never-created-azp", "never-created-forged")) {
                f.identities.findOrCreateOidcUser(f.issuer, subject, subject, null, false, null, true);
            }
            f.identities.findOrCreateOidcUser(f.issuer + "/other", "never-created-issuer",
                    "wrong-issuer-user", null, false, null, true);
            int initialUsers = f.identities.listUsers().size();
            ObjectNode wrongIssuer = f.claims("never-created-issuer");
            wrongIssuer.put("iss", f.issuer + "/other");
            ObjectNode wrongAudience = f.claims("never-created-audience");
            wrongAudience.put("aud", "different-client");
            ObjectNode expired = f.claims("never-created-expired");
            expired.put("exp", Instant.now().minusSeconds(180).getEpochSecond());
            ObjectNode wrongAzp = f.claims("never-created-azp");
            ArrayNode audiences = wrongAzp.putArray("aud");
            audiences.add(f.audience).add("another-client");
            wrongAzp.put("azp", "another-client");

            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair otherSigningKey = generator.generateKeyPair();
            ObjectNode forged = f.claims("never-created-forged");

            for (String token : List.of(
                    f.sign(wrongIssuer), f.sign(wrongAudience), f.sign(expired),
                    f.sign(wrongAzp), f.signWith(otherSigningKey, forged))) {
                assertThat(f.http.get("/teams", token).statusCode()).isEqualTo(401);
                assertThat(f.identities.listUsers()).hasSize(initialUsers);
            }
        }
    }

    private static String unsigned(BigInteger value) {
        byte[] encoded = value.toByteArray();
        return B64.encodeToString(encoded.length > 1 && encoded[0] == 0
                ? Arrays.copyOfRange(encoded, 1, encoded.length) : encoded);
    }

    private static final class Fixture implements AutoCloseable {
        private final HttpServer idp;
        private final NettyHttp1TestServer http;
        private final JdbcDataSource database;
        private final JdbcIdentityStore identities;
        private final KeyPair signingKey;
        private final String issuer;
        private final String audience = "clever-oidc-integration-client";

        private Fixture(HttpServer idp, NettyHttp1TestServer http, JdbcDataSource database,
                        JdbcIdentityStore identities, KeyPair signingKey, String issuer) {
            this.idp = idp;
            this.http = http;
            this.database = database;
            this.identities = identities;
            this.signingKey = signingKey;
            this.issuer = issuer;
        }

        static Fixture start() throws Exception {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            KeyPair signingKey = generator.generateKeyPair();
            RSAPublicKey publicKey = (RSAPublicKey) signingKey.getPublic();
            ObjectNode jwks = JSON.createObjectNode();
            ObjectNode jwk = jwks.putArray("keys").addObject();
            jwk.put("kty", "RSA");
            jwk.put("use", "sig");
            jwk.put("alg", "RS256");
            jwk.put("kid", KID);
            jwk.put("n", unsigned(publicKey.getModulus()));
            jwk.put("e", unsigned(publicKey.getPublicExponent()));
            byte[] body = JSON.writeValueAsBytes(jwks);

            HttpServer idp = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            idp.createContext("/jwks", exchange -> {
                try {
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } finally {
                    exchange.close();
                }
            });
            idp.start();
            try {
                String origin = "http://127.0.0.1:" + idp.getAddress().getPort();
                String issuer = origin + "/issuer";
                JdbcDataSource database = new JdbcDataSource();
                database.setURL("jdbc:h2:mem:oidc_netty_e2e_" +
                        UUID.randomUUID().toString().replace("-", "") +
                        ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
                new JdbcSchemaMigrator(database, StandardDatabaseDialect.H2).migrate();
                JdbcIdentityStore identities = new JdbcIdentityStore(database);
                identities.ensureBuiltInRoles();

                OidcAuthenticator verifier = new OidcAuthenticator(
                        issuer, "clever-oidc-integration-client", URI.create(origin + "/jwks"),
                        Duration.ofSeconds(3), HttpClient.newBuilder()
                                .connectTimeout(Duration.ofSeconds(2))
                                .followRedirects(HttpClient.Redirect.NEVER).build());
                AuthService auth = new AuthService(CleverConfig.fromSystem(),
                        new LocalJwtService(Optional.of("local-oidc-netty-e2e-signing-secret-12345678")),
                        new JdbcApiTokenStore(database), identities,
                        new SessionTokenService(new JdbcSessionTokenStore(database)), null, verifier);
                Router router = new Router();
                new IdentityAdminApi(auth, identities).register(router);
                return new Fixture(idp, new NettyHttp1TestServer(router), database, identities,
                        signingKey, issuer);
            } catch (Exception failure) {
                idp.stop(0);
                throw failure;
            }
        }

        ObjectNode claims(String subject) {
            long now = Instant.now().getEpochSecond();
            ObjectNode claims = JSON.createObjectNode();
            claims.put("iss", issuer);
            claims.put("aud", audience);
            claims.put("sub", subject);
            claims.put("iat", now - 5);
            claims.put("exp", now + 300);
            return claims;
        }

        String sign(ObjectNode claims) throws Exception {
            return signWith(signingKey, claims);
        }

        String signWith(KeyPair key, ObjectNode claims) throws Exception {
            ObjectNode header = JSON.createObjectNode();
            header.put("alg", "RS256");
            header.put("typ", "JWT");
            header.put("kid", KID);
            String unsignedToken = B64.encodeToString(JSON.writeValueAsBytes(header)) + "."
                    + B64.encodeToString(JSON.writeValueAsBytes(claims));
            Signature signature = Signature.getInstance("SHA256withRSA");
            signature.initSign(key.getPrivate());
            signature.update(unsignedToken.getBytes(StandardCharsets.US_ASCII));
            return unsignedToken + "." + B64.encodeToString(signature.sign());
        }

        @Override
        public void close() {
            try {
                http.close();
            } finally {
                idp.stop(0);
            }
        }
    }
}
