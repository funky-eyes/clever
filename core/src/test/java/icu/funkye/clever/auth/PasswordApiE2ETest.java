package icu.funkye.clever.auth;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCredentialStore;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordApiE2ETest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String JWT_SECRET = "password-change-e2e-secret-password-change-123";
    private static final String OLD = "correct-password-123";
    private static final String NEXT = "replacement-password-456";

    @Test
    void passwordChangeRevokesCurrentSessionAndRotatesLoginCredential() throws Exception {
        Fixture f = fixture();
        GatewayResponse login = f.login.login(f.loginRequest(OLD));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        GatewayRequest bearer = bearerRequest(token);
        assertThat(f.auth.authenticate(bearer).credentialType()).isEqualTo(CredentialType.SESSION);

        GatewayResponse changed = f.passwords.changePassword(changeRequest(token, OLD, NEXT, NEXT));
        assertThat(changed.status()).isEqualTo(204);
        assertThat(changed.headers()).containsEntry("cache-control", "no-store").containsEntry("pragma", "no-cache");
        assertThatThrownBy(() -> f.auth.authenticate(bearer)).isInstanceOf(AuthenticationException.class);
        assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(401);
        assertThat(f.login.login(f.loginRequest(NEXT)).status()).isEqualTo(200);
        assertThat(f.identities.findUserById(f.user.id()))
                .get()
                .extracting(UserRecord::version)
                .isEqualTo(1L);
    }

    @Test
    void tamperedLocalSessionJwtIsRejectedAtAuthenticationEntry() throws Exception {
        Fixture f = fixture();
        GatewayResponse login = f.login.login(f.loginRequest(OLD));
        assertThat(login.status()).isEqualTo(200);
        String token = JSON.readTree(login.body()).path("access_token").asText();
        assertThat(f.auth.authenticate(bearerRequest(token)).credentialType()).isEqualTo(CredentialType.SESSION);

        // Preserve the HS256 header and claims but corrupt the signature.
        // A failed local verification must not authenticate the request.
        int signatureStart = token.lastIndexOf('.') + 1;
        String signature = token.substring(signatureStart);
        String replacement = signature.startsWith("A") ? "B" : "A";
        String tampered = token.substring(0, signatureStart) + replacement + signature.substring(1);
        assertThat(AuthService.isLocalJwtAlgorithm(tampered)).isTrue();
        assertThatThrownBy(() -> f.auth.authenticate(bearerRequest(tampered)))
                .isInstanceOf(AuthenticationException.class);
    }

    @Test
    void tamperedLocalSessionJwtCannotFallbackWhenOidcVerifierIsConfigured() throws Exception {
        Fixture f = fixture();
        String token = JSON.readTree(f.login.login(f.loginRequest(OLD)).body())
                .path("access_token")
                .asText();
        assertThat(f.auth.authenticate(bearerRequest(token)).credentialType()).isEqualTo(CredentialType.SESSION);
        int signatureStart = token.lastIndexOf('.') + 1;
        String signature = token.substring(signatureStart);
        String tampered =
                token.substring(0, signatureStart) + (signature.startsWith("A") ? "B" : "A") + signature.substring(1);

        // A configured external verifier is present. A local HS256 failure must
        // retain its local rejection without ever reaching the external JWKS.
        OidcAuthenticator configuredOidc = new OidcAuthenticator(
                "http://127.0.0.1:1/issuer",
                "clever-test-client",
                URI.create("http://127.0.0.1:1/jwks"),
                Duration.ofMillis(100),
                ApacheHttpTestClients.bounded());
        AuthService withOidc = new AuthService(
                CleverConfig.fromSystem(),
                new LocalJwtService(Optional.of(JWT_SECRET)),
                new EmptyApiTokenStore(),
                f.identities,
                new SessionTokenService(new JdbcSessionTokenStore(f.dataSource)),
                null,
                configuredOidc);
        assertThatThrownBy(() -> withOidc.authenticate(bearerRequest(tampered)))
                .isInstanceOf(AuthenticationException.class)
                .hasMessageContaining("Invalid JWT signature");
    }

    @Test
    void validSignedExternalRs256TokenStillAuthenticatesThroughConfiguredOidc() throws Exception {
        Fixture f = fixture();
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        RSAPublicKey publicKey = (RSAPublicKey) pair.getPublic();
        Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
        byte[] modulus = publicKey.getModulus().toByteArray();
        byte[] exponent = publicKey.getPublicExponent().toByteArray();
        tools.jackson.databind.node.ObjectNode jwksDocument = JSON.createObjectNode();
        jwksDocument
                .putArray("keys")
                .addObject()
                .put("kty", "RSA")
                .put("kid", "external-test-key")
                .put("alg", "RS256")
                .put("use", "sig")
                .put(
                        "n",
                        encoder.encodeToString(
                                modulus[0] == 0 ? Arrays.copyOfRange(modulus, 1, modulus.length) : modulus))
                .put(
                        "e",
                        encoder.encodeToString(
                                exponent[0] == 0 ? Arrays.copyOfRange(exponent, 1, exponent.length) : exponent));
        byte[] jwks = JSON.writeValueAsBytes(jwksDocument);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jwks", exchange -> {
            try {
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
            f.identities.findOrCreateOidcUser(
                    issuer,
                    "external-test-sub",
                    "external-test-user",
                    "external@example.invalid",
                    false,
                    "External Test",
                    true);
            OidcAuthenticator verifier = new OidcAuthenticator(
                    issuer,
                    "clever-api",
                    URI.create(base + "/jwks"),
                    Duration.ofSeconds(3),
                    ApacheHttpTestClients.bounded());
            AuthService withOidc = new AuthService(
                    CleverConfig.fromSystem(),
                    new LocalJwtService(Optional.of(JWT_SECRET)),
                    new EmptyApiTokenStore(),
                    f.identities,
                    new SessionTokenService(new JdbcSessionTokenStore(f.dataSource)),
                    null,
                    verifier);
            String header = encoder.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                    .put("alg", "RS256")
                    .put("kid", "external-test-key")
                    .put("typ", "JWT")));
            long now = Instant.now().getEpochSecond();
            String payload = encoder.encodeToString(JSON.writeValueAsBytes(JSON.createObjectNode()
                    .put("iss", issuer)
                    .put("sub", "external-test-sub")
                    .put("aud", "clever-api")
                    .put("iat", now - 10)
                    .put("exp", now + 300)));
            String input = header + "." + payload;
            Signature signer = Signature.getInstance("SHA256withRSA");
            signer.initSign(pair.getPrivate());
            signer.update(input.getBytes(StandardCharsets.US_ASCII));
            String signed = input + "." + encoder.encodeToString(signer.sign());
            assertThat(AuthService.isLocalJwtAlgorithm(signed)).isFalse();
            assertThat(withOidc.authenticate(bearerRequest(signed)).credentialType())
                    .isEqualTo(CredentialType.OIDC);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void configuredPasswordPolicyRejectsWeakReplacementWithoutMutatingCredential() throws Exception {
        PasswordPolicy strict = new PasswordPolicy(new PasswordPolicySettings(12, 128, true, true, true, true));
        Fixture f = fixture(strict);
        String token = JSON.readTree(f.login.login(f.loginRequest(OLD)).body())
                .path("access_token")
                .asText();
        GatewayResponse weak =
                f.passwords.changePassword(changeRequest(token, OLD, "lowercase-only-123", "lowercase-only-123"));
        assertThat(weak.status()).isEqualTo(400);
        assertThat(new String(weak.body(), StandardCharsets.UTF_8)).contains("uppercase");
        assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(200);
        assertThat(f.identities.findUserById(f.user.id()))
                .get()
                .extracting(UserRecord::version)
                .isEqualTo(0L);
    }

    @Test
    void wrongCurrentPasswordUsesLoginFailureThrottleAndDoesNotChangeCredential() throws Exception {
        Fixture f = fixture();
        String token = JSON.readTree(f.login.login(f.loginRequest(OLD)).body())
                .path("access_token")
                .asText();
        GatewayResponse wrong = f.passwords.changePassword(changeRequest(token, "wrong-password-123", NEXT, NEXT));
        assertThat(wrong.status()).isEqualTo(401);
        assertThat(new String(wrong.body(), StandardCharsets.UTF_8)).contains("Invalid current password");
        assertThat(f.login.login(f.loginRequest(OLD)).status()).isEqualTo(200);
        assertThat(f.login.login(f.loginRequest(NEXT)).status()).isEqualTo(401);
        assertThat(f.identities.findUserById(f.user.id()))
                .get()
                .extracting(UserRecord::version)
                .isEqualTo(0L);
    }

    private static Fixture fixture() throws Exception {
        return fixture(PasswordPolicy.defaults());
    }

    private static Fixture fixture(PasswordPolicy policy) throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:password_api_" + suffix + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        identities.ensureBuiltInRoles();
        UserRecord user =
                identities.createUser("alice-" + suffix.substring(0, 8), null, "Alice", hash(OLD), false, List.of());
        JdbcSessionTokenStore sessionStore = new JdbcSessionTokenStore(ds);
        SessionTokenService sessions = new SessionTokenService(sessionStore);
        JdbcLoginProtectionStore protection = new JdbcLoginProtectionStore(ds);
        LoginProtectionSettings settings = new LoginProtectionSettings(10, Duration.ofSeconds(60), Duration.ZERO);
        LocalJwtService jwt = new LocalJwtService(Optional.of(JWT_SECRET));
        AuthService auth =
                new AuthService(CleverConfig.fromSystem(), jwt, new EmptyApiTokenStore(), identities, sessions);
        AuthApi login = new AuthApi(
                identities,
                jwt,
                3600,
                protection,
                settings,
                sessions,
                System::currentTimeMillis,
                System::nanoTime,
                ignored -> {});
        PasswordApi passwords = new PasswordApi(
                auth,
                identities,
                new JdbcLocalCredentialStore(ds),
                protection,
                settings,
                policy,
                System::currentTimeMillis,
                System::nanoTime,
                ignored -> {});
        return new Fixture(ds, identities, user, auth, login, passwords);
    }

    private static String hash(String raw) {
        char[] chars = raw.toCharArray();
        try {
            return PasswordHasher.hash(chars);
        } finally {
            java.util.Arrays.fill(chars, '\0');
        }
    }

    private static GatewayRequest loginRequest(String username, String password) {
        String json = "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
        return new GatewayRequest(
                "POST",
                "/auth/login",
                null,
                Map.of("content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8),
                null);
    }

    private static GatewayRequest changeRequest(String token, String current, String replacement, String confirmation) {
        String json = "{\"current_password\":\"" + current + "\",\"new_password\":\"" + replacement
                + "\",\"confirm_password\":\"" + confirmation + "\"}";
        return new GatewayRequest(
                "POST",
                "/users/me/change-password",
                null,
                Map.of("authorization", List.of("Bearer " + token), "content-type", List.of("application/json")),
                json.getBytes(StandardCharsets.UTF_8),
                null);
    }

    private static GatewayRequest bearerRequest(String token) {
        return new GatewayRequest(
                "GET", "/whoami", null, Map.of("authorization", List.of("Bearer " + token)), new byte[0], null);
    }

    private static final class EmptyApiTokenStore implements ApiTokenStore {
        @Override
        public ApiTokenRecord create(ApiTokenRecord record) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Optional<ApiTokenRecord> find(String jti) {
            return Optional.empty();
        }

        @Override
        public List<ApiTokenRecord> list(String subject, boolean allSubjects) {
            return List.of();
        }

        @Override
        public boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) {
            return false;
        }
    }

    private record Fixture(
            DataSource dataSource,
            JdbcIdentityStore identities,
            UserRecord user,
            AuthService auth,
            AuthApi login,
            PasswordApi passwords) {
        private GatewayRequest loginRequest(String password) {
            return PasswordApiE2ETest.loginRequest(user.username(), password);
        }
    }

    private record DriverManagerDataSource(String url, String username, String password) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public Connection getConnection(String user, String pass) throws SQLException {
            return DriverManager.getConnection(url, user, pass);
        }

        @Override
        public PrintWriter getLogWriter() {
            return null;
        }

        @Override
        public void setLogWriter(PrintWriter out) {}

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
