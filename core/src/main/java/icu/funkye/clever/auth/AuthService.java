package icu.funkye.clever.auth;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcServerStore;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.servers.ServerStore;
import icu.funkye.clever.snapshot.ProductionSnapshotSettings.Delegation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** Authentication entry point. Credential interpretation and authorization remain separate concerns. */
public final class AuthService {
    public static final String WORKLOAD_AUTHORIZATION_HEADER = "Clever-Workload-Authorization";
    private static final ObjectMapper JWT_JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private final Optional<String> bootstrapToken;
    private final LocalJwtService jwt;
    private final ApiTokenStore tokenStore;
    private final IdentityStore identities;
    private final SessionTokenService sessions;
    private final OidcAuthenticator oidc;
    private final boolean oidcJitProvisioning;
    private final WorkloadCredentialService workloadCredentials;

    public boolean oidcConfigured() {
        return oidc.configured();
    }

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

    /** Accepts the OIDC verifier configured by the application. */
    public AuthService(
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

    /**
     * Authenticate against a caller-provided, fresh data-plane snapshot. The caller must obtain
     * the snapshot from the bounded snapshot provider for this request and each dispatch attempt.
     * External OIDC requires an explicitly capable snapshot and never falls back to JDBC here.
     */
    public Principal authenticateMcpSnapshot(GatewayRequest request, DataPlaneAuthenticationSnapshot snapshot)
            throws AuthenticationException {
        return authenticateMcpSnapshot(request, snapshot, null).principal();
    }

    /** Only the cryptographic verification is reusable; authorization is resolved from each fresh snapshot. */
    public McpAuthentication authenticateMcpSnapshot(
            GatewayRequest request, DataPlaneAuthenticationSnapshot snapshot, VerifiedLocalToken verified)
            throws AuthenticationException {
        return authenticateMcpSnapshot(request, snapshot, verified, Delegation.DATABASE);
    }

    /** Only verified MCP routes may resolve delegation entirely from their bounded generation. */
    public McpAuthentication authenticateMcpSnapshot(
            GatewayRequest request,
            DataPlaneAuthenticationSnapshot snapshot,
            VerifiedLocalToken verified,
            Delegation delegation)
            throws AuthenticationException {
        java.util.Objects.requireNonNull(snapshot, "snapshot");
        String authorization = request.header("authorization");
        String workloadAuthorization = request.header(WORKLOAD_AUTHORIZATION_HEADER);
        if (authorization == null || authorization.isBlank()) {
            if (workloadAuthorization != null && !workloadAuthorization.isBlank()) {
                throw new AuthenticationException(
                        "Primary Authorization is required with delegated workload credentials");
            }
            return new McpAuthentication(Principal.anonymous(), null);
        }
        String raw = requireBearer(authorization);
        McpAuthentication authentication = authenticateSnapshotPrimary(raw, snapshot, verified, delegation);
        Principal primary = authentication.principal();
        if (workloadAuthorization == null || workloadAuthorization.isBlank()) return authentication;
        if (primary.workloadIdentity() != null) {
            throw new AuthenticationException("Multiple workload credentials are not supported");
        }
        if (primary.userIdentity() == null) {
            throw new AuthenticationException(
                    "Delegated workload authentication requires an authoritative user identity");
        }
        WorkloadRecord workload = snapshot.authenticateWorkload(
                requireBearer(workloadAuthorization), Instant.now().getEpochSecond());
        return new McpAuthentication(
                workload.authorization().restrictUser(primary, workload.identity()), authentication.verified());
    }

    private McpAuthentication authenticateSnapshotPrimary(
            String raw, DataPlaneAuthenticationSnapshot snapshot, VerifiedLocalToken verified, Delegation delegation)
            throws AuthenticationException {
        if (bootstrapToken.isPresent() && constantTime(raw, bootstrapToken.orElseThrow())) {
            return new McpAuthentication(Principal.bootstrap(), null);
        }
        if (raw.startsWith(WorkloadCredentialService.TOKEN_PREFIX)) {
            WorkloadRecord workload =
                    snapshot.authenticateWorkload(raw, Instant.now().getEpochSecond());
            return new McpAuthentication(
                    new Principal(
                            workload.id(),
                            CredentialType.WORKLOAD_TOKEN,
                            workload.permissions(),
                            Map.of(),
                            workload.teams(),
                            false,
                            null,
                            workload.identity()),
                    null);
        }
        // Verify credentials before reading authorization from the current snapshot.
        // Snapshot OIDC deliberately cannot provision users or redeem invitations.
        if (verified == null || verified.owner != this || !verified.raw.equals(raw)) {
            try {
                verified = new VerifiedLocalToken(this, raw, jwt.verify(raw));
            } catch (AuthenticationException invalidLocal) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:166", invalidLocal);
                if (!oidc.configured() || isLocalJwtAlgorithm(raw)) throw invalidLocal;
                return new McpAuthentication(snapshot.authenticateOidc(oidc.verify(raw)), null);
            }
        }
        long now = Instant.now().getEpochSecond();
        jwt.requireCurrentLifetime(verified.claims, now);
        Principal principal = snapshot.authenticate(verified.claims, now, bootstrapToken.isPresent());
        // Snapshot authentication validates the token, owner, membership and grants on every check.
        // Only the live mode additionally compares them against the current primary.
        if (delegation != Delegation.MEMORY
                && "api".equals(verified.claims.tokenUse())
                && !"bootstrap".equals(verified.claims.subject())) {
            ApiTokenRecord fromSnapshot = snapshot.apiToken(verified.claims, now, bootstrapToken.isPresent());
            ApiTokenValidation.requireSameApiToken(fromSnapshot, requireActiveApiToken(verified.claims));
        }
        return new McpAuthentication(principal, verified);
    }

    /** Opaque capability: only this service can create a verified token for a particular credential. */
    public static final class VerifiedLocalToken {
        private final AuthService owner;
        private final String raw;
        private final LocalJwtService.TokenClaims claims;

        private VerifiedLocalToken(AuthService owner, String raw, LocalJwtService.TokenClaims claims) {
            this.owner = owner;
            this.raw = raw;
            this.claims = claims;
        }
    }

    public record McpAuthentication(Principal principal, VerifiedLocalToken verified) {}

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

    /** Check a global permission without expanding an explicitly team-scoped local session. */
    public boolean hasUnscopedPermission(GatewayRequest request, String permission) throws AuthenticationException {
        Principal principal = request.principal();
        if (principal == null || principal.workloadIdentity() != null || !principal.hasGlobalPermission(permission))
            return false;
        if (principal.credentialType() != CredentialType.SESSION) return true;
        LocalJwtService.TokenClaims claims = jwt.verify(requireBearer(request.header("authorization")));
        return "session".equals(claims.tokenUse())
                && !claims.teamsClaimPresent()
                && principal.subject().equals(claims.subject());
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:239", e);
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:260", e);
                throw e;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:264", e);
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
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:280", e);
                throw e;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:284", e);
                throw new AuthenticationStoreUnavailableException("Session catalog or identity store unavailable");
            }
        }
        ApiTokenRecord record = requireActiveApiToken(claims);
        boolean bypass = record.admin() && record.teams() == null;
        return new Principal(record.subject(), CredentialType.API_TOKEN, record.permissions(), record.teams(), bypass);
    }

    /** Verify the caller bearer once. Only cryptographic claims are reused within this request. */
    public ApiCaller verifyApiCaller(GatewayRequest request) throws AuthenticationException {
        return verifyApiCallerBearer(requireSingleApiCallerBearer(request));
    }

    ApiCaller verifyApiCallerBearer(String raw) throws AuthenticationException {
        var claims = jwt.verify(raw);
        if (!"api".equals(claims.tokenUse()) || !claims.teamsClaimPresent())
            throw new AuthenticationException("An API token is required");
        return new ApiCaller(
                claims.jti(),
                claims.teams(),
                "local:" + claims.jti(),
                claims.subject(),
                () -> requireActiveApiToken(claims));
    }

    /** Authenticate each use against the latest bounded data-plane generation. */
    public ApiCaller verifyApiCallerSnapshot(
            GatewayRequest request, java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots)
            throws AuthenticationException {
        String raw = requireSingleApiCallerBearer(request);
        var claims = jwt.verify(raw);
        if (!"api".equals(claims.tokenUse()) || !claims.teamsClaimPresent()) {
            throw new AuthenticationException("An API token is required");
        }
        var caller = new ApiCaller(claims.jti(), claims.teams(), "local:" + claims.jti(), claims.subject(), () -> {
            long now = Instant.now().getEpochSecond();
            jwt.requireCurrentLifetime(claims, now);
            ApiTokenRecord fromSnapshot = snapshots.get().apiToken(claims, now, bootstrapToken.isPresent());
            if (LlmOidcCallers.requiresLiveDelegation(snapshots, fromSnapshot)) {
                ApiTokenValidation.requireSameApiToken(fromSnapshot, requireCurrentSnapshotCaller(claims));
            }
            return fromSnapshot;
        });
        caller.current();
        return caller;
    }

    private ApiTokenRecord requireCurrentSnapshotCaller(LocalJwtService.TokenClaims claims)
            throws AuthenticationException {
        if (claims.teams() == null
                || claims.teams().size() != 1
                || !(tokenStore instanceof JdbcApiTokenStore jdbc)
                || !jdbc.sharesDataSource(identities)) {
            return requireActiveApiToken(claims);
        }
        try {
            return jdbc.requireSingleTeamDelegation(claims);
        } catch (AuthenticationException e) {
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:requireCurrentSnapshotCaller", e);
            throw new AuthenticationStoreUnavailableException("API token catalog unavailable");
        }
    }

    static String requireSingleApiCallerBearer(GatewayRequest request) throws AuthenticationException {
        var values = request.headerValues("authorization");
        if (values.size() != 1
                || !request.headerValues(WORKLOAD_AUTHORIZATION_HEADER).isEmpty()) {
            throw new AuthenticationException("A single API token bearer is required");
        }
        return requireBearer(values.getFirst());
    }

    ApiCaller oidcBoundLlmCaller(String callerId, String teamId, OidcAuthenticator.VerifiedIdentity verified) {
        return oidcBoundLlmCaller(callerId, teamId, verified, null);
    }

    ApiCaller oidcBoundLlmCaller(
            String callerId,
            String teamId,
            OidcAuthenticator.VerifiedIdentity verified,
            java.util.function.Supplier<DataPlaneAuthenticationSnapshot> snapshots) {
        var teams = Set.of(teamId);
        var identity = verified.identity();
        var utf8 = StandardCharsets.UTF_8.newEncoder();
        String cacheIdentity =
                utf8.canEncode(identity.subject()) && utf8.canEncode(identity.issuer()) && utf8.canEncode(callerId)
                        ? "oidc:"
                                + StableKeyHash.composite(
                                        callerId, StableKeyHash.composite(identity.issuer(), identity.subject()))
                        : null;
        long oidcExpiresAt = verified.expiresAt();
        return new ApiCaller(callerId, teams, cacheIdentity, null, () -> {
            long now = Instant.now().getEpochSecond();
            if (oidcExpiresAt <= now) throw new AuthenticationException("OIDC JWT expired");
            ApiTokenRecord record;
            if (snapshots == null) {
                record = findApiToken(callerId);
                ApiTokenValidation.requireActive(record, Instant.now().getEpochSecond());
                if (!teams.equals(record.teams())) {
                    throw new AuthenticationException("OIDC caller team does not match the authoritative catalog");
                }
                requireCurrentApiTokenDelegation(record);
            } else {
                record = snapshots
                        .get()
                        .inferenceCaller(callerId, teamId, Instant.now().getEpochSecond(), bootstrapToken.isPresent());
                if (LlmOidcCallers.requiresLiveDelegation(snapshots, record)) {
                    requireCurrentMappedCaller(callerId, teamId, record);
                }
            }
            if (oidcExpiresAt <= Instant.now().getEpochSecond()) {
                throw new AuthenticationException("OIDC JWT expired");
            }
            return record;
        });
    }

    private void requireCurrentMappedCaller(String callerId, String teamId, ApiTokenRecord record)
            throws AuthenticationException {
        if (tokenStore instanceof JdbcApiTokenStore jdbc && jdbc.sharesDataSource(identities)) {
            try {
                jdbc.requireMappedDelegation(callerId, teamId, record);
            } catch (AuthenticationException e) {
                throw e;
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthService.java:oidcBoundLlmCaller", e);
                throw new AuthenticationStoreUnavailableException("API token catalog unavailable");
            }
        } else {
            ApiTokenRecord current = findApiToken(callerId);
            ApiTokenValidation.requireActive(current, Instant.now().getEpochSecond());
            requireCurrentApiTokenDelegation(current);
            ApiTokenValidation.requireSameApiToken(record, current);
        }
    }

    @FunctionalInterface
    private interface CurrentApiToken {
        ApiTokenRecord read() throws AuthenticationException;
    }

    public static final class ApiCaller {
        private final String credentialId;
        private final Set<String> teams;
        private final String cacheIdentity;
        private final String localTokenOwner;
        private final CurrentApiToken current;

        private ApiCaller(
                String credentialId,
                Set<String> teams,
                String cacheIdentity,
                String localTokenOwner,
                CurrentApiToken current) {
            this.credentialId = credentialId;
            this.teams = teams;
            this.cacheIdentity = cacheIdentity;
            this.localTokenOwner = localTokenOwner;
            this.current = current;
        }

        /** Verified routing hints. Call current() before releasing any authorized data. */
        public String credentialId() {
            return credentialId;
        }

        public Set<String> teams() {
            return teams;
        }

        /** Local token or verified issuer/subject binding, even when external subjects share a managed caller. */
        public String cacheIdentity() {
            return cacheIdentity;
        }

        /** Signed local token owner. External identities do not inherit the mapped caller's owner. */
        public String localTokenOwner() {
            return localTokenOwner;
        }

        /** Read the current catalog and owner delegation from the shared authority. */
        public ApiTokenRecord current() throws AuthenticationException {
            return current.read();
        }
    }

    private ApiTokenRecord requireActiveApiToken(LocalJwtService.TokenClaims claims) throws AuthenticationException {
        if (!"api".equals(claims.tokenUse())) throw new AuthenticationException("Unsupported token_use");
        if (!claims.teamsClaimPresent()) throw new AuthenticationException("API token teams claim is required");

        ApiTokenRecord record = findApiToken(claims.jti());
        long now = Instant.now().getEpochSecond();
        ApiTokenValidation.requireMatchingActive(record, claims, now);
        requireCurrentApiTokenDelegation(record);
        return record;
    }

    private ApiTokenRecord findApiToken(String callerId) throws AuthenticationException {
        try {
            return tokenStore.find(callerId).orElseThrow(() -> new AuthenticationException("Unknown API token"));
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:296", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:300", e);
            throw new AuthenticationStoreUnavailableException("API token catalog unavailable");
        }
    }

    private void requireCurrentApiTokenDelegation(ApiTokenRecord record) throws AuthenticationException {
        if ("bootstrap".equals(record.subject())) {
            ApiTokenValidation.requireBootstrapDelegation(record, bootstrapToken.isPresent());
            return;
        }
        try {
            Principal owner = identities.resolveSessionPrincipal(record.subject(), record.teams(), true);
            ApiTokenValidation.requireHumanDelegation(record, owner);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:323", e);
            throw e;
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:327", e);
            throw new AuthenticationStoreUnavailableException("API token identity authorization unavailable");
        }
    }

    private WorkloadRecord authenticateWorkload(String raw) throws AuthenticationException {
        if (workloadCredentials == null) throw new AuthenticationException("Workload authentication is unavailable");
        return workloadCredentials.authenticate(raw, Instant.now().getEpochSecond());
    }

    /** Only a dispatch hint: unsigned header data never authenticates or authorizes a principal. */
    public static boolean isLocalJwtAlgorithm(String raw) {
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
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthService.java:351", ignored);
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

    private static boolean constantTime(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }
}
