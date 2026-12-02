package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.BoundedHttpClient;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Strict RS256 OIDC JWT verifier. IdP claims prove identity only; local JDBC remains the authorization authority. */
public final class OidcAuthenticator {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(OidcAuthenticator.class);
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final ObjectReader OIDC_JWT = JSON.reader();
    private static final ObjectReader INFERENCE_JWT = OIDC_JWT.with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final Base64.Decoder B64 = Base64.getUrlDecoder();
    private static final long CLOCK_SKEW_SECONDS = 30;
    private static final int MAX_TOKEN_CHARS = 64 * 1024;
    private static final int MAX_METADATA_BYTES = 512 * 1024;
    private static final Duration DEFAULT_METADATA_DEADLINE = Duration.ofSeconds(5);
    private static final long JWKS_REFRESH_FLOOR_MILLIS = 1_000;

    private final Optional<String> issuer;
    private final Optional<String> audience;
    private final Optional<URI> configuredJwksUri;
    private final Optional<URI> issuerUri;
    private final Set<String> allowedDiscoveredJwksHosts;
    private final boolean allowHttp;
    private final long cacheTtlMillis;
    private final BoundedHttpClient http;
    private final Duration metadataDeadline;
    private volatile URI discoveredJwksUri;
    private volatile long discoveredAtMillis;
    private volatile KeyCache keyCache = new KeyCache(Map.of(), 0, 0);
    private final AtomicReference<CompletableFuture<KeyCache>> keysRefresh = new AtomicReference<>();
    private final AtomicLong lastRefreshAttemptNanos = new AtomicLong();

    public OidcAuthenticator(CleverConfig config) {
        this(config, null);
    }

    public OidcAuthenticator(CleverConfig config, ApacheHttpRuntime runtime) {
        this(config, runtime, config.oidcIssuer(), config.oidcAudience(), config.oidcJwksUri());
    }

    static OidcAuthenticator forInference(
            CleverConfig config, ApacheHttpRuntime runtime, String issuer, String audience) {
        return new OidcAuthenticator(config, runtime, Optional.of(issuer), Optional.of(audience), Optional.empty());
    }

    private OidcAuthenticator(
            CleverConfig config,
            ApacheHttpRuntime runtime,
            Optional<String> issuer,
            Optional<String> audience,
            Optional<String> jwksUri) {
        this.issuer = issuer;
        this.audience = audience;
        this.allowHttp = config.oidcAllowHttp();
        this.cacheTtlMillis = Math.max(1_000, config.oidcJwksCacheTtl().toMillis());
        this.configuredJwksUri = jwksUri.map(this::validatedEndpoint);
        this.allowedDiscoveredJwksHosts = OidcEndpointPolicy.normalizeAllowedHosts(config.oidcAllowedJwksHosts());
        this.issuerUri = issuer.map(this::validatedEndpoint);
        if (issuerUri.isPresent()) {
            URI value = issuerUri.orElseThrow();
            if (value.getRawQuery() != null) throw new IllegalArgumentException("OIDC issuer must not contain a query");
        }
        this.http = BoundedHttpClient.open(runtime, DEFAULT_METADATA_DEADLINE);
        this.metadataDeadline = DEFAULT_METADATA_DEADLINE;
    }

    /** Package-private transport injection for deterministic OIDC HTTP boundary tests. */
    OidcAuthenticator(String issuer, String audience, URI jwksUri, Duration metadataDeadline, BoundedHttpClient http) {
        this.issuer = Optional.of(Objects.requireNonNull(issuer, "issuer"));
        this.audience = Optional.of(Objects.requireNonNull(audience, "audience"));
        this.allowHttp = "http".equalsIgnoreCase(URI.create(issuer).getScheme())
                || (jwksUri != null && "http".equalsIgnoreCase(jwksUri.getScheme()));
        this.cacheTtlMillis = 1_000;
        this.allowedDiscoveredJwksHosts = Set.of();
        this.issuerUri = Optional.of(validatedEndpoint(issuer));
        this.configuredJwksUri = Optional.ofNullable(jwksUri).map(uri -> validatedEndpoint(uri.toString()));
        this.metadataDeadline = Objects.requireNonNull(metadataDeadline, "metadataDeadline");
        if (metadataDeadline.isZero() || metadataDeadline.isNegative()) {
            throw new IllegalArgumentException("metadataDeadline must be positive");
        }
        this.http = Objects.requireNonNull(http, "http");
    }

    public boolean configured() {
        return issuer.isPresent() && audience.isPresent();
    }

    public OidcIdentity verify(String token) throws AuthenticationException {
        return verify(token, false).verified().identity();
    }

    VerifiedJwt verifyInference(String token) throws AuthenticationException {
        return verify(token, true);
    }

    /** Only selects a verifier from configured issuers. The signed issuer is still checked. */
    static String inferenceIssuerHint(String token) throws AuthenticationException {
        String[] parts = tokenParts(token);
        try {
            return requiredText(jwtPart(parts[1], true), "iss");
        } catch (Exception invalid) {
            throw new AuthenticationException("Malformed OIDC JWT claims");
        }
    }

    private static String[] tokenParts(String token) throws AuthenticationException {
        if (token == null || token.length() > MAX_TOKEN_CHARS) throw new AuthenticationException("Malformed OIDC JWT");
        String[] parts = token.split("\\.", -1);
        if (parts.length != 3 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
            throw new AuthenticationException("Malformed OIDC JWT");
        }
        return parts;
    }

    private static JsonNode jwtPart(String encoded, boolean inference) throws IOException {
        byte[] data = B64.decode(encoded);
        if (!inference) return OIDC_JWT.readTree(data);
        var utf8 = StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try (var reader = new InputStreamReader(new ByteArrayInputStream(data), utf8)) {
            return INFERENCE_JWT.readTree(reader);
        }
    }

    private VerifiedJwt verify(String token, boolean inference) throws AuthenticationException {
        if (!configured()) throw new AuthenticationException("OIDC authentication is not configured");
        String[] parts = tokenParts(token);
        try {
            JsonNode header = jwtPart(parts[0], inference);
            if (header == null || !header.isObject()) throw new AuthenticationException("Malformed OIDC JWT header");
            if (!"RS256".equals(requiredText(header, "alg")))
                throw new AuthenticationException("OIDC JWT algorithm must be RS256");
            String kid = requiredText(header, "kid");
            JsonNode typ = header.get("typ");
            if (typ != null && (!typ.isTextual() || !"JWT".equalsIgnoreCase(typ.asText()))) {
                throw new AuthenticationException("Invalid OIDC JWT type");
            }
            RSAPublicKey key = key(kid);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            byte[] signature = B64.decode(parts[2]);
            if (!verifier.verify(signature)) throw new AuthenticationException("Invalid OIDC JWT signature");

            JsonNode claims = jwtPart(parts[1], inference);
            if (claims == null || !claims.isObject()) throw new AuthenticationException("Malformed OIDC JWT claims");
            if (!issuer.orElseThrow().equals(requiredText(claims, "iss")))
                throw new AuthenticationException("Invalid OIDC issuer");
            if (!hasAudience(claims.get("aud"), audience.orElseThrow()))
                throw new AuthenticationException("Invalid OIDC audience");
            // Deliberately strict relying-party binding: for a multi-audience ID Token,
            // require azp; whenever azp is present it must identify this client.
            // This is Clever policy (OIDC Core recommends, rather than universally mandates, azp checks).
            requireAuthorizedParty(claims.get("aud"), claims.get("azp"), audience.orElseThrow());
            String subject = requiredText(claims, "sub");
            long exp = requiredIntegral(claims, "exp", inference);
            long now = Instant.now().getEpochSecond();
            if (exp <= now - CLOCK_SKEW_SECONDS || inference && exp <= now) {
                throw new AuthenticationException("OIDC JWT expired");
            }
            JsonNode nbf = claims.get("nbf");
            if (nbf != null && (!validIntegral(nbf, inference) || nbf.longValue() > now + CLOCK_SKEW_SECONDS)) {
                throw new AuthenticationException("OIDC JWT is not active");
            }
            JsonNode iat = claims.get("iat");
            if (iat != null && (!validIntegral(iat, inference) || iat.longValue() > now + CLOCK_SKEW_SECONDS)) {
                throw new AuthenticationException("OIDC JWT issue time is invalid");
            }
            var identity = new OidcIdentity(
                    issuer.orElseThrow(),
                    subject,
                    optionalText(claims, "preferred_username"),
                    optionalText(claims, "email"),
                    booleanClaim(claims, "email_verified"),
                    optionalText(claims, "name"));
            return new VerifiedJwt(new VerifiedIdentity(identity, exp), inference ? claims : null);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:156", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:160", e);
            throw new AuthenticationException("Malformed or unverifiable OIDC JWT");
        }
    }

    private RSAPublicKey key(String kid) throws AuthenticationException {
        while (true) {
            long now = System.currentTimeMillis();
            KeyCache current = keyCache;
            RSAPublicKey found = current.keys.get(kid);
            if (found != null && now < current.expiresAt) return found;
            CompletableFuture<KeyCache> ongoing = keysRefresh.get();
            if (ongoing != null && found != null) return found;
            if (ongoing == null) {
                long attemptedAt = lastRefreshAttemptNanos.get();
                if (attemptedAt != 0
                        && System.nanoTime() - attemptedAt
                                < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(JWKS_REFRESH_FLOOR_MILLIS)) {
                    if (found != null) return found;
                    throw new AuthenticationException("Unknown OIDC signing key");
                }
                var mine = new CompletableFuture<KeyCache>();
                if (!keysRefresh.compareAndSet(null, mine)) continue;
                try {
                    KeyCache latest = keyCache;
                    if (latest != current) mine.complete(latest);
                    else mine.complete(refreshKeys());
                } catch (Throwable failure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:189", failure);
                    mine.completeExceptionally(failure);
                } finally {
                    lastRefreshAttemptNanos.set(System.nanoTime());
                    keysRefresh.compareAndSet(mine, null);
                }
                ongoing = mine;
            }
            try {
                ongoing.get();
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:201", interrupted);
                Thread.currentThread().interrupt();
                throw new AuthenticationException("OIDC signing key refresh interrupted");
            } catch (ExecutionException failed) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:206", failed);
                Throwable cause = failed.getCause();
                if (cause instanceof Error error) throw error;
                if (found != null) {
                    LOG.warn("OIDC signing key refresh failed; continuing with previously fetched keys");
                    return found;
                }
                if (cause instanceof AuthenticationException authentication) throw authentication;
                throw new AuthenticationException("Unable to refresh OIDC signing keys");
            }
        }
    }

    private KeyCache refreshKeys() throws AuthenticationException {
        URI jwks = configuredJwksUri.orElseGet(() -> {
            URI value = discoveredJwksUri;
            if (value != null && System.currentTimeMillis() - discoveredAtMillis < cacheTtlMillis) return value;
            try {
                value = discoverJwksUri();
                discoveredJwksUri = value;
                discoveredAtMillis = System.currentTimeMillis();
                return value;
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:230", e);
                if (value != null) {
                    LOG.warn("OIDC discovery refresh failed; continuing with the previously discovered JWKS endpoint");
                    return value;
                }
                throw new DiscoveryRuntimeException(e);
            }
        });
        try {
            JsonNode root = fetchJson(jwks);
            JsonNode keys = root.get("keys");
            if (keys == null || !keys.isArray()) throw new AuthenticationException("OIDC JWKS has no keys array");
            LinkedHashMap<String, RSAPublicKey> parsed = new LinkedHashMap<>();
            for (JsonNode key : keys) {
                if (!key.isObject() || !"RSA".equals(key.path("kty").asText())) continue;
                if (key.has("use") && !"sig".equals(key.path("use").asText())) continue;
                if (key.has("alg") && !"RS256".equals(key.path("alg").asText())) continue;
                String kid = optionalText(key, "kid");
                String n = optionalText(key, "n");
                String e = optionalText(key, "e");
                if (kid == null || n == null || e == null) continue;
                // A kid must identify exactly one verification key within this JWKS.
                // Last-wins would make verification depend on provider key ordering.
                if (parsed.containsKey(kid)) {
                    throw new AuthenticationException("OIDC JWKS contains duplicate signing key ids");
                }
                parsed.put(kid, rsaKey(n, e));
            }
            if (parsed.isEmpty()) throw new AuthenticationException("OIDC JWKS contains no usable RS256 keys");
            // Start the TTL after the HTTP fetch completes, not before a slow IdP response.
            long refreshedAt = System.currentTimeMillis();
            KeyCache refreshed = new KeyCache(Map.copyOf(parsed), refreshedAt + cacheTtlMillis, refreshedAt);
            keyCache = refreshed;
            return refreshed;
        } catch (DiscoveryRuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:266", e);
            throw e.cause;
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:270", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:274", e);
            throw new AuthenticationException("Unable to refresh OIDC signing keys");
        }
    }

    private URI discoverJwksUri() throws AuthenticationException {
        String base = issuer.orElseThrow();
        URI discovery = validatedEndpoint(
                base.endsWith("/")
                        ? base + ".well-known/openid-configuration"
                        : base + "/.well-known/openid-configuration");
        JsonNode metadata = fetchJson(discovery);
        if (!issuer.orElseThrow().equals(optionalText(metadata, "issuer"))) {
            throw new AuthenticationException("OIDC discovery issuer mismatch");
        }
        String value = optionalText(metadata, "jwks_uri");
        if (value == null) throw new AuthenticationException("OIDC discovery has no jwks_uri");
        URI jwks = validatedEndpoint(value);
        if (!OidcEndpointPolicy.trustedDiscoveredJwksHost(issuerUri.orElseThrow(), jwks, allowedDiscoveredJwksHosts)) {
            throw new AuthenticationException("OIDC discovery jwks_uri host is not trusted");
        }
        return jwks;
    }

    private JsonNode fetchJson(URI uri) throws AuthenticationException {
        try {
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(metadataDeadline)
                    .header("Accept", "application/json")
                    .build();
            ApacheAsyncHttpTransport.Response response = http.send(request, metadataDeadline, MAX_METADATA_BYTES);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new AuthenticationException("OIDC metadata endpoint returned HTTP " + response.statusCode());
            }
            return JSON.readTree(response.body());
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:312", e);
            throw e;
        } catch (InterruptedException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:316", e);
            Thread.currentThread().interrupt();
            throw new AuthenticationException("OIDC metadata request interrupted");
        } catch (HttpTimeoutException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:321", e);
            throw new AuthenticationException("OIDC metadata request timed out");
        } catch (IOException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:325", e);
            if (BoundedHttpClient.isResponseLimitFailure(e)) {
                throw new AuthenticationException("OIDC metadata response is too large");
            }
            throw new AuthenticationException("OIDC metadata endpoint unavailable");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:332", e);
            throw new AuthenticationException("OIDC metadata endpoint unavailable");
        }
    }

    private URI validatedEndpoint(String value) {
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/OidcAuthenticator.java:343", e);
            throw new IllegalArgumentException("Invalid OIDC endpoint URI", e);
        }
        String scheme = uri.getScheme();
        if (scheme == null || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException(
                    "OIDC endpoint must be an absolute network URI without userinfo/fragment");
        }
        if (!"https".equalsIgnoreCase(scheme) && !(allowHttp && "http".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("OIDC endpoints must use HTTPS unless CLEVER_OIDC_ALLOW_HTTP=true");
        }
        return uri;
    }

    private static RSAPublicKey rsaKey(String n, String e) throws Exception {
        BigInteger modulus = new BigInteger(1, B64.decode(n));
        BigInteger exponent = new BigInteger(1, B64.decode(e));
        if (modulus.bitLength() < 2048 || exponent.signum() <= 0)
            throw new AuthenticationException("OIDC RSA key is too weak or invalid");
        return (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
    }

    static boolean hasAudience(JsonNode aud, String expected) throws AuthenticationException {
        if (aud == null) throw new AuthenticationException("OIDC JWT missing aud");
        if (aud.isTextual())
            return MessageDigest.isEqual(
                    aud.asText().getBytes(StandardCharsets.UTF_8), expected.getBytes(StandardCharsets.UTF_8));
        if (!aud.isArray()) throw new AuthenticationException("OIDC aud must be a string or array");
        // RFC 7519 requires every member of an aud array to be a string. Inspect the *entire*
        // array even after finding this client, or a valid prefix could hide a malformed suffix.
        boolean matched = false;
        for (JsonNode value : aud) {
            if (!value.isTextual()) {
                throw new AuthenticationException("OIDC aud array must contain only strings");
            }
            if (value.asText().equals(expected)) matched = true;
        }
        return matched;
    }

    private static void requireAuthorizedParty(JsonNode aud, JsonNode azp, String clientId)
            throws AuthenticationException {
        boolean multipleAudiences = aud != null && aud.isArray() && aud.size() > 1;
        if (azp == null && !multipleAudiences) return;
        if (azp == null
                || !azp.isTextual()
                || azp.asText().isBlank()
                || !MessageDigest.isEqual(
                        azp.asText().getBytes(StandardCharsets.UTF_8), clientId.getBytes(StandardCharsets.UTF_8))) {
            throw new AuthenticationException("Invalid OIDC authorized party (azp)");
        }
    }

    private static String requiredText(JsonNode node, String field) throws AuthenticationException {
        String v = optionalText(node, field);
        if (v == null || v.isBlank()) throw new AuthenticationException("OIDC JWT missing " + field);
        return v;
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isTextual() ? v.asText() : null;
    }

    private static long requiredIntegral(JsonNode node, String field, boolean exact) throws AuthenticationException {
        JsonNode v = node.get(field);
        if (v == null || !validIntegral(v, exact))
            throw new AuthenticationException("OIDC JWT " + field + " must be an integer");
        return v.longValue();
    }

    private static boolean validIntegral(JsonNode node, boolean exact) {
        return node.isIntegralNumber() && (!exact || node.canConvertToLong());
    }

    private static boolean booleanClaim(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.isBoolean() && v.booleanValue();
    }

    private record KeyCache(Map<String, RSAPublicKey> keys, long expiresAt, long refreshedAt) {}

    private static final class DiscoveryRuntimeException extends RuntimeException {
        final AuthenticationException cause;

        DiscoveryRuntimeException(AuthenticationException cause) {
            this.cause = cause;
        }
    }

    record VerifiedIdentity(OidcIdentity identity, long expiresAt) {}

    record VerifiedJwt(VerifiedIdentity verified, JsonNode claims) {
        @Override
        public String toString() {
            return "VerifiedJwt";
        }
    }

    public record OidcIdentity(
            String issuer,
            String subject,
            String preferredUsername,
            String email,
            boolean emailVerified,
            String name) {}
}
