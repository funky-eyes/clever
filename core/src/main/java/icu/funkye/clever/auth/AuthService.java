package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerStore;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;

/** Authentication entry point. Credential interpretation and authorization remain separate concerns. */
public final class AuthService {
    public static final String WORKLOAD_AUTHORIZATION_HEADER = "Clever-Workload-Authorization";
    private static final ObjectMapper JWT_JSON = new ObjectMapper();

    private final Optional<String> bootstrapToken;
    private final LocalJwtService jwt;
    private final ApiTokenStore tokenStore;
    private final IdentityStore identities;
    private final SessionTokenService sessions;
    private final OidcAuthenticator oidc;
    private final boolean oidcJitProvisioning;
    private final WorkloadCredentialService workloadCredentials;

    public AuthService(
            CleverConfig config,
            LocalJwtService jwt,
            ApiTokenStore tokenStore,
            IdentityStore identities,
            SessionTokenService sessions) {
        this(config, jwt, tokenStore, identities, sessions, null);
    }

    public AuthService(
            CleverConfig config,
            LocalJwtService jwt,
            ApiTokenStore tokenStore,
            IdentityStore identities,
            SessionTokenService sessions,
            WorkloadCredentialService workloadCredentials) {
        this(config, jwt, tokenStore, identities, sessions, workloadCredentials, new OidcAuthenticator(config));
    }

    /** Package-private verifier injection for deterministic authentication-entry tests. */
    AuthService(
            CleverConfig config,
            LocalJwtService jwt,
            ApiTokenStore tokenStore,
            IdentityStore identities,
            SessionTokenService sessions,
            WorkloadCredentialService workloadCredentials,
            OidcAuthenticator oidc) {
        this.bootstrapToken = config.managementBootstrapToken();
        this.jwt = jwt;
        this.tokenStore = tokenStore;
        this.identities = identities;
        this.sessions = java.util.Objects.requireNonNull(sessions, "sessions");
        this.oidc = java.util.Objects.requireNonNull(oidc, "oidc");
        this.oidcJitProvisioning = config.oidcJitProvisioning();
        this.workloadCredentials = workloadCredentials;
    }

    public Principal authenticate(GatewayRequest request) throws AuthenticationException {
        String authorization = request.header("authorization");
        String workloadAuthorization = request.header(WORKLOAD_AUTHORIZATION_HEADER);
        if (authorization == null || authorization.isBlank()) {
            if (workloadAuthorization != null && !workloadAuthorization.isBlank()) {
                throw new AuthenticationException(
                        "Primary Authorization is required with delegated workload credentials");
            }
            return Principal.anonymous();
        }
        String raw = requireBearer(authorization);
        Principal primary = authenticatePrimary(raw);
        if (workloadAuthorization == null || workloadAuthorization.isBlank()) return primary;
        if (primary.workloadIdentity() != null) {
            throw new AuthenticationException("Multiple workload credentials are not supported");
        }
        if (primary.userIdentity() == null) {
            throw new AuthenticationException(
                    "Delegated workload authentication requires an authoritative user identity");
        }
        WorkloadRecord workload = authenticateWorkload(requireBearer(workloadAuthorization));
        return workload.authorization().restrictUser(primary, workload.identity());
    }

    /** Require the concrete identity and session stores to share the Server transaction domain. */
    public boolean supportsAssociationSessionFence(ServerStore store) {
        return store instanceof JdbcServerStore jdbc
                && jdbc.sharesDataSource(identities)
                && sessions.sharesDataSource(jdbc);
    }

    /** Obtain the verified local session identity for an already authenticated, unrestricted administrator. */
    public ManagementSessionFence requireLocalAdminSession(GatewayRequest request) throws AuthenticationException {
        Principal principal = request.principal();
        if (principal == null
                || principal.credentialType() != CredentialType.SESSION
                || !principal.adminBypass()
                || principal.userIdentity() == null
                || principal.workloadIdentity() != null
                || request.header(WORKLOAD_AUTHORIZATION_HEADER) != null) {
            throw new AuthenticationException("An interactive local platform administrator session is required");
        }
        LocalJwtService.TokenClaims claims = jwt.verify(requireBearer(request.header("authorization")));
        if (!"session".equals(claims.tokenUse())
                || claims.teamsClaimPresent()
                || !principal.subject().equals(claims.subject())) {
            throw new AuthenticationException("An unrestricted local administrator session is required");
        }
        return new ManagementSessionFence(claims.subject(), claims.jti(), claims.issuedAt(), claims.expiresAt());
    }

    private Principal authenticatePrimary(String raw) throws AuthenticationException {
        if (bootstrapToken.isPresent() && constantTime(raw, bootstrapToken.orElseThrow())) return Principal.bootstrap();
        if (raw.startsWith(WorkloadCredentialService.TOKEN_PREFIX)) {
            WorkloadRecord workload = authenticateWorkload(raw);
            return new Principal(
                    workload.id(),
                    CredentialType.WORKLOAD_TOKEN,
                    workload.permissions(),
                    Map.of(),
                    workload.teams(),
                    false,
                    null,
                    workload.identity());
        }

        LocalJwtService.TokenClaims claims = null;
        AuthenticationException localJwtError = null;
        try {
            claims = jwt.verify(raw);
        } catch (AuthenticationException e) {
            localJwtError = e;
        }
        if (claims == null) {
            // Locally issued tokens are HS256; external OIDC JWTs are RS256.
            // An invalid local token must never be offered to another verifier.
            if (!oidc.configured() || isLocalJwtAlgorithm(raw)) throw localJwtError;
            OidcAuthenticator.OidcIdentity external = oidc.verify(raw);
            try {
                UserRecord user = identities.findOrCreateOidcUser(
                        external.issuer(),
                        external.subject(),
                        external.preferredUsername(),
                        external.email(),
                        external.emailVerified(),
                        external.name(),
                        oidcJitProvisioning);
                // No external roles/groups/admin claims are consulted here. JDBC is the sole authorization authority.
                return identities.resolveOidcPrincipal(user.id()).withUserIdentity(UserIdentity.from(user));
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationStoreUnavailableException("OIDC identity store unavailable");
            }
        }
        if ("session".equals(claims.tokenUse())) {
            try {
                // Fail closed for legacy/unregistered JTI values before consulting identity authorization state.
                sessions.requireActive(claims);
                Principal principal = identities.resolveSessionPrincipal(
                        claims.subject(), claims.teams(), claims.teamsClaimPresent());
                UserRecord user = identities
                        .findUserById(principal.subject())
                        .orElseThrow(() -> new AuthenticationException("Authenticated user no longer exists"));
                return principal.withUserIdentity(UserIdentity.from(user));
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                throw new AuthenticationStoreUnavailableException("Session catalog or identity store unavailable");
            }
        }
        if (!"api".equals(claims.tokenUse())) throw new AuthenticationException("Unsupported token_use");
        if (!claims.teamsClaimPresent()) throw new AuthenticationException("API token teams claim is required");

        ApiTokenRecord record;
        try {
            record = tokenStore.find(claims.jti()).orElseThrow(() -> new AuthenticationException("Unknown API token"));
        } catch (AuthenticationException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthenticationStoreUnavailableException("API token catalog unavailable");
        }
        long now = Instant.now().getEpochSecond();
        if (record.revoked() || record.expiresAt() <= now)
            throw new AuthenticationException("API token revoked or expired");
        if (!record.subject().equals(claims.subject())
                || record.expiresAt() != claims.expiresAt()
                || record.issuedAt() != claims.issuedAt()
                || record.admin() != claims.admin()
                || !record.permissions().equals(claims.permissions())
                || !equalNullable(record.teams(), claims.teams())) {
            throw new AuthenticationException("API token claims do not match the authoritative catalog");
        }
        // Refresh human delegation against the authoritative JDBC identity, not a JWT/DB token snapshot.
        // Transitional bootstrap-issued tokens have no database user: their continued validity is tied to
        // the bootstrap credential still being explicitly configured by the operator.
        requireCurrentApiTokenDelegation(record);
        boolean bypass = record.admin() && record.teams() == null;
        return new Principal(record.subject(), CredentialType.API_TOKEN, record.permissions(), record.teams(), bypass);
    }

    private void requireCurrentApiTokenDelegation(ApiTokenRecord record) throws AuthenticationException {
        if ("bootstrap".equals(record.subject())) {
            if (bootstrapToken.isEmpty() || !record.admin()) {
                throw new AuthenticationException("Bootstrap-issued API token is no longer authorized");
            }
            return;
        }
        try {
            Principal owner = identities.resolveSessionPrincipal(record.subject(), record.teams(), true);
            if (record.admin() && !owner.adminBypass()) {
                throw new AuthenticationException("API token owner is no longer a platform administrator");
            }
            if (record.teams() == null) {
                if (!record.admin()) throw new AuthenticationException("Unrestricted API token requires administrator");
            } else if (!owner.adminBypass()
                    && (owner.teams() == null || !owner.teams().containsAll(record.teams()))) {
                throw new AuthenticationException("API token team membership has been revoked");
            }
            java.util.Set<String> available = owner.delegablePermissions(record.teams());
            if (!available.contains("*") && !available.containsAll(record.permissions())) {
                throw new AuthenticationException("API token delegated permissions have been revoked");
            }
        } catch (AuthenticationException e) {
            throw e;
        } catch (Exception e) {
            throw new AuthenticationStoreUnavailableException("API token identity authorization unavailable");
        }
    }

    private WorkloadRecord authenticateWorkload(String raw) throws AuthenticationException {
        if (workloadCredentials == null) throw new AuthenticationException("Workload authentication is unavailable");
        return workloadCredentials.authenticate(raw, Instant.now().getEpochSecond());
    }

    /** Only a negative dispatch hint: unsigned header data never authorizes a principal. */
    static boolean isLocalJwtAlgorithm(String raw) {
        if (raw == null || raw.length() > 64 * 1024) return false;
        int dot = raw.indexOf('.');
        if (dot <= 0 || dot > 2048) return false;
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(raw.substring(0, dot));
            if (bytes.length > 2048) return false;
            JsonNode header = JWT_JSON.readTree(bytes);
            return header != null
                    && header.isObject()
                    && "HS256".equals(header.path("alg").asText());
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String requireBearer(String authorization) throws AuthenticationException {
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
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
