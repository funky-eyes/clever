package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Optional;

/** Authentication entry point. Credential interpretation and authorization remain separate concerns. */
public final class AuthService {
    public static final String AGENT_AUTHORIZATION_HEADER = "x-clever-agent-authorization";

    private final Optional<String> bootstrapToken;
    private final LocalJwtService jwt;
    private final ApiTokenStore tokenStore;
    private final IdentityStore identities;
    private final OidcAuthenticator oidc;
    private final boolean oidcJitProvisioning;

    public AuthService(CleverConfig config, LocalJwtService jwt, ApiTokenStore tokenStore, IdentityStore identities) {
        this.bootstrapToken = config.managementBootstrapToken();
        this.jwt = jwt;
        this.tokenStore = tokenStore;
        this.identities = identities;
        this.oidc = new OidcAuthenticator(config);
        this.oidcJitProvisioning = config.oidcJitProvisioning();
    }

    public Principal authenticate(GatewayRequest request) throws AuthenticationException {
        String authorization = request.header("authorization");
        if (authorization == null || authorization.isBlank()) return Principal.anonymous();
        String raw = bearer(authorization);
        if (bootstrapToken.isPresent() && constantTime(raw, bootstrapToken.orElseThrow())) return Principal.bootstrap();

        LocalJwtService.TokenClaims claims = null;
        AuthenticationException localJwtError = null;
        try { claims = jwt.verify(raw); }
        catch (AuthenticationException e) { localJwtError = e; }
        if (claims == null) {
            if (!oidc.configured()) throw localJwtError;
            OidcAuthenticator.OidcIdentity external = oidc.verify(raw);
            try {
                UserRecord user = identities.findOrCreateOidcUser(external.issuer(), external.subject(),
                        external.preferredUsername(), external.email(), external.emailVerified(), external.name(),
                        oidcJitProvisioning);
                // No external roles/groups/admin claims are consulted here. JDBC is the sole authorization authority.
                return identities.resolveOidcPrincipal(user.id());
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationException("OIDC identity store unavailable");
            }
        }
        if ("session".equals(claims.tokenUse())) {
            try {
                return identities.resolveSessionPrincipal(
                        claims.subject(), claims.teams(), claims.teamsClaimPresent());
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationException("Session identity store unavailable");
            }
        }
        if ("agent".equals(claims.tokenUse())) {
            throw new AuthenticationException("Agent credentials must use X-Clever-Agent-Authorization");
        }
        if (!"api".equals(claims.tokenUse())) throw new AuthenticationException("Unsupported token_use");
        ApiTokenRecord record = authoritativeToken(claims, ApiTokenPurpose.USER);
        boolean bypass = record.admin() && record.teams() == null;
        return new Principal(record.subject(), CredentialType.API_TOKEN, record.permissions(), record.teams(), bypass);
    }

    /**
     * Authenticates the optional second credential used to constrain an end-user MCP request.
     * Ordinary API tokens are deliberately rejected here; the token must have been issued with purpose=agent.
     */
    public Optional<AgentPrincipal> authenticateAgent(GatewayRequest request) throws AuthenticationException {
        String authorization = request.header(AGENT_AUTHORIZATION_HEADER);
        if (authorization == null || authorization.isBlank()) return Optional.empty();
        LocalJwtService.TokenClaims claims = jwt.verify(bearer(authorization));
        if (!"agent".equals(claims.tokenUse())) {
            throw new AuthenticationException("X-Clever-Agent-Authorization requires an agent credential");
        }
        ApiTokenRecord record = authoritativeToken(claims, ApiTokenPurpose.AGENT);
        if (record.admin()) throw new AuthenticationException("Agent credentials cannot carry admin bypass");
        return Optional.of(new AgentPrincipal(record.jti(), record.name(), record.subject(), record.permissions(),
                record.teams(), record.issuedAt(), record.expiresAt()));
    }

    private ApiTokenRecord authoritativeToken(LocalJwtService.TokenClaims claims, ApiTokenPurpose expectedPurpose)
            throws AuthenticationException {
        if (!claims.teamsClaimPresent()) throw new AuthenticationException("API token teams claim is required");
        ApiTokenRecord record;
        try {
            record = tokenStore.find(claims.jti())
                    .orElseThrow(() -> new AuthenticationException("Unknown API token"));
        } catch (AuthenticationException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthenticationException("API token catalog unavailable");
        }
        long now = Instant.now().getEpochSecond();
        if (record.revoked() || record.expiresAt() <= now) throw new AuthenticationException("API token revoked or expired");
        if (record.purpose() != expectedPurpose) throw new AuthenticationException("API token purpose mismatch");
        if (!record.subject().equals(claims.subject()) || record.expiresAt() != claims.expiresAt()
                || record.issuedAt() != claims.issuedAt() || record.admin() != claims.admin()
                || !record.permissions().equals(claims.permissions()) || !equalNullable(record.teams(), claims.teams())) {
            throw new AuthenticationException("API token claims do not match the authoritative catalog");
        }
        return record;
    }

    private static String bearer(String authorization) throws AuthenticationException {
        if (!authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new AuthenticationException("Bearer authentication required");
        }
        String raw = authorization.substring(7).trim();
        if (raw.isEmpty()) throw new AuthenticationException("Empty bearer token");
        return raw;
    }

    private static boolean equalNullable(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    private static boolean constantTime(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
