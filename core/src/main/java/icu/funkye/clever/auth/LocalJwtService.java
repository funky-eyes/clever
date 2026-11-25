package icu.funkye.clever.auth;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Small, deliberately strict HS256 JWT codec.
 *
 * <p>The JWT is never the authority for API-token scope. API-token claims are compared with the
 * JDBC catalog on every request so revocation and scope changes fail closed immediately.</p>
 */
public final class LocalJwtService {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();
    private static final String ISSUER = "clever";
    private static final long CLOCK_SKEW_SECONDS = 30;
    // Match the external OIDC verifier and reject oversized input before any base64/JSON/HMAC work.
    private static final int MAX_TOKEN_CHARS = 64 * 1024;
    private final byte[] secret;

    public LocalJwtService(Optional<String> configured) {
        if (configured.isEmpty()) {
            this.secret = null;
            return;
        }
        String value = configured.orElseThrow();
        if (value.length() < 32 || value.equals("__REPLACE_ME__") || value.equalsIgnoreCase("changeme")) {
            throw new IllegalArgumentException(
                    "CLEVER_JWT_SECRET must be a non-placeholder secret of at least 32 characters");
        }
        this.secret = value.getBytes(StandardCharsets.UTF_8);
    }

    public boolean configured() {
        return secret != null;
    }

    public String issueApiToken(ApiTokenRecord record) {
        requireConfigured();
        ObjectNode header = JSON.createObjectNode().put("alg", "HS256").put("typ", "JWT");
        ObjectNode claims = JSON.createObjectNode();
        claims.put("iss", ISSUER);
        claims.put("sub", record.subject());
        claims.put("jti", record.jti());
        claims.put("iat", record.issuedAt());
        claims.put("exp", record.expiresAt());
        claims.put("token_use", "api");
        claims.put("is_admin", record.admin());
        claims.set("permissions", JSON.valueToTree(record.permissions()));
        if (record.teams() == null) {
            claims.putNull("teams");
        } else {
            claims.set("teams", JSON.valueToTree(record.teams()));
        }
        return sign(header, claims);
    }

    /** Issue an interactive local session. Authorization is intentionally absent from the token. */
    public String issueSessionToken(String subject, Set<String> narrowedTeams, long issuedAt, long expiresAt) {
        requireConfigured();
        if (subject == null || subject.isBlank()) throw new IllegalArgumentException("session subject is required");
        if (expiresAt <= issuedAt) throw new IllegalArgumentException("session expiry must be after issue time");
        ObjectNode header = JSON.createObjectNode().put("alg", "HS256").put("typ", "JWT");
        ObjectNode claims = JSON.createObjectNode();
        claims.put("iss", ISSUER);
        claims.put("sub", subject);
        claims.put("jti", java.util.UUID.randomUUID().toString());
        claims.put("iat", issuedAt);
        claims.put("exp", expiresAt);
        claims.put("token_use", "session");
        // An omitted teams claim means "do not narrow". The database remains authoritative.
        if (narrowedTeams != null) claims.set("teams", JSON.valueToTree(narrowedTeams));
        return sign(header, claims);
    }

    public TokenClaims verify(String token) throws AuthenticationException {
        requireConfiguredAuth();
        if (token == null || token.length() > MAX_TOKEN_CHARS) {
            throw new AuthenticationException("Malformed bearer token");
        }
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new AuthenticationException("Malformed bearer token");
        }
        try {
            JsonNode header = JSON.readTree(B64D.decode(parts[0]));
            if (header == null || !header.isObject()) throw new AuthenticationException("Malformed JWT header");
            if (!"HS256".equals(header.path("alg").asText())) {
                throw new AuthenticationException("Unsupported JWT algorithm");
            }
            JsonNode typ = header.get("typ");
            if (typ != null && (!typ.isTextual() || !"JWT".equalsIgnoreCase(typ.asText()))) {
                throw new AuthenticationException("Invalid JWT type");
            }

            byte[] actual = B64D.decode(parts[2]);
            byte[] expected = hmac((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (actual.length != expected.length || !MessageDigest.isEqual(actual, expected)) {
                throw new AuthenticationException("Invalid JWT signature");
            }

            JsonNode claims = JSON.readTree(B64D.decode(parts[1]));
            if (claims == null || !claims.isObject()) throw new AuthenticationException("Malformed JWT claims");
            if (!ISSUER.equals(requiredText(claims, "iss"))) throw new AuthenticationException("Invalid JWT issuer");
            String subject = requiredText(claims, "sub");
            String jti = requiredText(claims, "jti");
            String tokenUse = requiredText(claims, "token_use");
            long issuedAt = requiredIntegral(claims, "iat");
            long expiresAt = requiredIntegral(claims, "exp");
            long now = Instant.now().getEpochSecond();
            requireCurrentLifetime(issuedAt, expiresAt, now);

            if ("session".equals(tokenUse) && (claims.has("permissions") || claims.has("is_admin"))) {
                throw new AuthenticationException("Session JWT must not embed authorization claims");
            }
            Set<String> permissions = stringSet(claims.get("permissions"), "permissions", "api".equals(tokenUse));
            Set<String> teams = null;
            boolean teamsClaimPresent = claims.has("teams");
            if (teamsClaimPresent && !claims.get("teams").isNull()) {
                teams = stringSet(claims.get("teams"), "teams", false);
            }
            JsonNode adminNode = claims.get("is_admin");
            if (adminNode != null && !adminNode.isBoolean()) {
                throw new AuthenticationException("JWT is_admin must be boolean");
            }
            boolean admin = adminNode != null && adminNode.booleanValue();
            return new TokenClaims(
                    subject, jti, tokenUse, permissions, teams, teamsClaimPresent, admin, issuedAt, expiresAt);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/LocalJwtService.java:144", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/LocalJwtService.java:148", e);
            throw new AuthenticationException("Malformed JWT");
        }
    }

    private String sign(ObjectNode header, ObjectNode claims) {
        try {
            String signingInput = encode(JSON.writeValueAsBytes(header)) + "." + encode(JSON.writeValueAsBytes(claims));
            return signingInput + "." + encode(hmac(signingInput.getBytes(StandardCharsets.US_ASCII)));
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/LocalJwtService.java:159", e);
            throw new IllegalStateException("Unable to issue JWT", e);
        }
    }

    private byte[] hmac(byte[] input) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        return mac.doFinal(input);
    }

    private static String encode(byte[] bytes) {
        return B64.encodeToString(bytes);
    }

    private static String requiredText(JsonNode node, String field) throws AuthenticationException {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new AuthenticationException("JWT missing " + field);
        }
        return value.asText();
    }

    private static long requiredIntegral(JsonNode node, String field) throws AuthenticationException {
        JsonNode value = node.get(field);
        if (value == null || !value.isIntegralNumber())
            throw new AuthenticationException("JWT " + field + " must be an integer");
        return value.longValue();
    }

    private static Set<String> stringSet(JsonNode node, String field, boolean required) throws AuthenticationException {
        if (node == null || node.isNull()) {
            if (required) throw new AuthenticationException("JWT " + field + " must be an array");
            return Set.of();
        }
        if (!node.isArray()) throw new AuthenticationException("JWT " + field + " must be an array");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode value : node) {
            if (!value.isTextual() || value.asText().isBlank()) {
                throw new AuthenticationException("JWT " + field + " must contain non-empty strings");
            }
            result.add(value.asText());
        }
        return Set.copyOf(result);
    }

    private void requireConfigured() {
        if (secret == null) throw new IllegalStateException("CLEVER_JWT_SECRET is required for local JWT issuance");
    }

    private void requireConfiguredAuth() throws AuthenticationException {
        if (secret == null) throw new AuthenticationException("Local JWT authentication is not configured");
    }

    /** Recheck the time-dependent part when using claims verified earlier in the same request. */
    void requireCurrentLifetime(TokenClaims claims, long now) throws AuthenticationException {
        requireConfiguredAuth();
        requireCurrentLifetime(claims.issuedAt(), claims.expiresAt(), now);
    }

    private static void requireCurrentLifetime(long issuedAt, long expiresAt, long now) throws AuthenticationException {
        if (issuedAt > now + CLOCK_SKEW_SECONDS || expiresAt <= now || expiresAt <= issuedAt) {
            throw new AuthenticationException("JWT expired or invalid");
        }
    }

    public record TokenClaims(
            String subject,
            String jti,
            String tokenUse,
            Set<String> permissions,
            Set<String> teams,
            boolean teamsClaimPresent,
            boolean admin,
            long issuedAt,
            long expiresAt) {}
}
