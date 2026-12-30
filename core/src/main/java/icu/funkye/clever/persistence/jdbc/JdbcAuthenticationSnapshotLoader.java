package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenValidation;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.DataPlaneAuthenticationSnapshot;
import icu.funkye.clever.auth.LocalJwtService.TokenClaims;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.PrincipalResolution;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.auth.SessionTokenValidation;
import icu.funkye.clever.auth.UserIdentity;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Primary-database loader for session/API-token authentication state. Production MCP routing
 * uses it as part of a verified composite snapshot with a bounded lifetime; unsupported credential
 * and request modes retain their existing authentication paths.
 */
public final class JdbcAuthenticationSnapshotLoader {
    private static final ObjectMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();
    private final DataSource primary;
    private final LongSupplier epochSeconds;
    private final boolean includeOidcCandidates;

    public JdbcAuthenticationSnapshotLoader(DataSource primary) {
        this(primary, () -> Instant.now().getEpochSecond());
    }

    /** Builds a candidate for isolated authentication tests; production routing remains unchanged. */
    public static JdbcAuthenticationSnapshotLoader forOidcCandidateTesting(DataSource primary) {
        return new JdbcAuthenticationSnapshotLoader(primary, () -> Instant.now().getEpochSecond(), true);
    }

    JdbcAuthenticationSnapshotLoader(DataSource primary, LongSupplier epochSeconds) {
        this(primary, epochSeconds, false);
    }

    /** Test-only until OIDC snapshot routing and invitation handling are verified. */
    JdbcAuthenticationSnapshotLoader(DataSource primary, LongSupplier epochSeconds, boolean includeOidcCandidates) {
        this.primary = Objects.requireNonNull(primary);
        this.epochSeconds = Objects.requireNonNull(epochSeconds);
        this.includeOidcCandidates = includeOidcCandidates;
    }

    /** The caller must ensure this datasource points to the primary and impose a bounded snapshot lifetime. */
    public Snapshot load() throws Exception {
        long now = epochSeconds.getAsLong();
        try (Connection c = primary.getConnection()) {
            c.setReadOnly(true);
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            if (c.getTransactionIsolation() != Connection.TRANSACTION_REPEATABLE_READ)
                throw new IllegalStateException("Repeatable-read transaction required");
            c.setAutoCommit(false);
            try {
                Snapshot result = load(c, now);
                c.commit();
                return result;
            } catch (Exception | Error e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuthenticationSnapshotLoader.java:75",
                        e);
                try {
                    c.rollback();
                } catch (Exception rollback) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcAuthenticationSnapshotLoader.java:81",
                            rollback);
                    e.addSuppressed(rollback);
                }
                throw e;
            }
        }
    }

    /** Reads on the caller-owned repeatable-read transaction without committing or closing it. */
    Snapshot load(Connection connection) throws Exception {
        return load(connection, epochSeconds.getAsLong());
    }

    private Snapshot load(Connection c, long now) throws Exception {
        Map<String, User> users = new LinkedHashMap<>();
        try (var s = c.prepareStatement("SELECT id,username,email,display_name,enabled,is_admin FROM clever_user");
                var r = s.executeQuery()) {
            while (r.next()) {
                String id = r.getString("id");
                users.put(
                        id,
                        new User(
                                new UserIdentity(
                                        id, r.getString("username"), r.getString("email"), r.getString("display_name")),
                                r.getBoolean("enabled"),
                                r.getBoolean("is_admin"),
                                new LinkedHashSet<>(),
                                new LinkedHashSet<>(),
                                new LinkedHashMap<>(),
                                null));
            }
        }
        try (var s = c.prepareStatement("SELECT team_id,user_id FROM clever_team_member");
                var r = s.executeQuery()) {
            while (r.next()) {
                User user = users.get(r.getString("user_id"));
                if (user == null) throw new IllegalStateException("Orphaned membership");
                user.memberships().add(r.getString("team_id"));
            }
        }
        // Read each permission once rather than multiplying it by every assignment.
        // Both queries use the database's canonical role name, including under case-insensitive collations.
        var permissions = new java.util.HashMap<String, Set<String>>();
        try (var s = c.prepareStatement(
                        "SELECT r.name,p.permission FROM clever_role_permission p JOIN clever_role r ON r.name=p.role_name");
                var r = s.executeQuery()) {
            while (r.next())
                permissions
                        .computeIfAbsent(r.getString(1), ignored -> new LinkedHashSet<>())
                        .add(r.getString(2));
        }
        try (var s = c.prepareStatement("SELECT ur.user_id,ur.scope_type,ur.scope_id,r.name "
                        + "FROM clever_user_role ur JOIN clever_role r ON r.name=ur.role_name");
                var r = s.executeQuery()) {
            while (r.next()) {
                var granted = permissions.get(r.getString(4));
                if (granted == null) continue;
                User user = users.get(r.getString(1));
                if (user == null) throw new IllegalStateException("Orphaned role assignment");
                String scope = r.getString(2);
                if ("GLOBAL".equals(scope)) user.global().addAll(granted);
                else if ("TEAM".equals(scope))
                    user.scoped()
                            .computeIfAbsent(r.getString(3), ignored -> new LinkedHashSet<>())
                            .addAll(granted);
                else throw new IllegalStateException("Unknown role scope");
            }
        }
        Map<String, SessionTokenRecord> sessions = new LinkedHashMap<>();
        try (var s = c.prepareStatement(
                "SELECT jti,user_id,issued_at,expires_at,revoked_at FROM clever_session_token WHERE revoked_at=0 AND expires_at>?")) {
            s.setLong(1, now);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    var record = new SessionTokenRecord(
                            r.getString(1), r.getString(2), r.getLong(3), r.getLong(4), r.getLong(5));
                    sessions.put(record.jti(), record);
                }
            }
        }
        // Scope dictionaries live only for this transaction. Never cache a token or its state across refreshes.
        var scopes = new java.util.HashMap<String, Set<String>>();
        Map<String, ApiTokenRecord> tokens = new LinkedHashMap<>();
        try (var s = c.prepareStatement(
                "SELECT jti,subject,name,permissions_json,teams_json,is_admin,issued_at,expires_at,revoked_at FROM clever_api_token WHERE revoked_at IS NULL AND suspended=FALSE AND expires_at>?")) {
            s.setLong(1, now);
            try (var r = s.executeQuery()) {
                while (r.next()) {
                    long revoked = r.getLong("revoked_at");
                    Long revokedAt = r.wasNull() ? null : revoked;
                    String teamsJson = r.getString("teams_json");
                    var record = new ApiTokenRecord(
                            r.getString("jti"),
                            r.getString("subject"),
                            r.getString("name"),
                            stringSet(scopes, r.getString("permissions_json")),
                            teamsJson == null ? null : stringSet(scopes, teamsJson),
                            r.getBoolean("is_admin"),
                            r.getLong("issued_at"),
                            r.getLong("expires_at"),
                            revokedAt);
                    tokens.put(record.jti(), record);
                }
            }
        }
        JdbcOidcIdentitySnapshot oidc = includeOidcCandidates ? JdbcOidcIdentitySnapshot.load(c) : null;
        users.replaceAll((id, user) -> user.freeze());
        return new Snapshot(users, sessions, tokens, null, oidc);
    }

    private static Set<String> stringSet(Map<String, Set<String>> scopes, String json) throws Exception {
        var cached = scopes.get(json);
        if (cached != null) return cached;
        JsonNode value = JSON.readTree(json);
        if (value == null || !value.isArray()) throw new IllegalStateException("Invalid token scope");
        Set<String> result = new LinkedHashSet<>();
        for (JsonNode item : value) {
            if (!item.isTextual()) throw new IllegalStateException("Invalid token scope element");
            result.add(item.textValue());
        }
        var frozen = Set.copyOf(result);
        scopes.put(json, frozen);
        return frozen;
    }

    private record User(
            UserIdentity identity,
            boolean enabled,
            boolean admin,
            Set<String> memberships,
            Set<String> global,
            Map<String, Set<String>> scoped,
            Principal fullScope) {
        User freeze() {
            Map<String, Set<String>> copy = new LinkedHashMap<>();
            scoped.forEach((k, v) -> copy.put(k, Set.copyOf(v)));
            // Precompute only the immutable full-scope owner. Token validity, delegation and
            // narrower team claims are still evaluated on every authorization.
            var full = PrincipalResolution.assemble(
                            identity.id(), CredentialType.SESSION, admin, admin ? null : memberships, global, copy)
                    .withUserIdentity(identity);
            return new User(
                    identity, enabled, admin, Set.copyOf(memberships), Set.copyOf(global), Map.copyOf(copy), full);
        }
    }

    /** Immutable view. JWT signature and expiry must also be verified by the caller on every request. */
    public static final class Snapshot implements DataPlaneAuthenticationSnapshot {
        private final Map<String, User> users;
        private final Map<String, SessionTokenRecord> sessions;
        private final Map<String, ApiTokenRecord> tokens;
        private final JdbcWorkloadAuthenticationSnapshot workloads;
        private final JdbcOidcIdentitySnapshot oidc;

        private Snapshot(
                Map<String, User> users,
                Map<String, SessionTokenRecord> sessions,
                Map<String, ApiTokenRecord> tokens,
                JdbcWorkloadAuthenticationSnapshot workloads,
                JdbcOidcIdentitySnapshot oidc) {
            // load() freezes the users before construction. withWorkloads can reuse that immutable view.
            this.users = Map.copyOf(users);
            this.sessions = Map.copyOf(sessions);
            this.tokens = Map.copyOf(tokens);
            this.workloads = workloads;
            this.oidc = oidc;
        }

        Snapshot withWorkloads(JdbcWorkloadAuthenticationSnapshot value) {
            return new Snapshot(users, sessions, tokens, Objects.requireNonNull(value), oidc);
        }

        JdbcOidcIdentitySnapshot oidcCandidates() {
            return oidc;
        }

        /** Membership used for LLM usage attribution, scoped to this same generation. */
        public boolean activeMember(String userId, String teamId) {
            User user = users.get(userId);
            return user != null && user.enabled() && user.memberships().contains(teamId);
        }

        /** Candidate only: callers must verify the external JWT and handle pending invitations separately. */
        Principal authenticateOidcCandidate(String issuer, String subject, String email, boolean emailVerified)
                throws AuthenticationException {
            if (oidc == null) throw new AuthenticationException("OIDC identity snapshot is unavailable");
            var resolution = oidc.resolve(issuer, subject, email, emailVerified);
            if (resolution.state() != JdbcOidcIdentitySnapshot.State.MAPPED) {
                throw AuthenticationException.oidcSnapshotTransition();
            }
            User user = users.get(resolution.userId());
            if (user == null || !user.enabled()) throw new AuthenticationException("User unavailable");
            Set<String> teams = PrincipalResolution.effectiveTeams(user.admin(), user.memberships(), null, false);
            return PrincipalResolution.assemble(
                            user.identity().id(),
                            CredentialType.OIDC,
                            user.admin(),
                            teams,
                            user.global(),
                            user.scoped())
                    .withUserIdentity(user.identity());
        }

        @Override
        public Principal authenticateOidc(icu.funkye.clever.auth.OidcAuthenticator.OidcIdentity identity)
                throws AuthenticationException {
            if (identity == null) throw new AuthenticationException("OIDC identity is unavailable");
            return authenticateOidcCandidate(
                    identity.issuer(), identity.subject(), identity.email(), identity.emailVerified());
        }

        boolean sameData(Snapshot other) {
            return other != null
                    && users.equals(other.users)
                    && sessions.equals(other.sessions)
                    && tokens.equals(other.tokens)
                    && (oidc == null ? other.oidc == null : oidc.sameData(other.oidc))
                    && (workloads == null ? other.workloads == null : workloads.sameData(other.workloads));
        }

        /**
         * Whether everything except user records is unchanged: every token, every existing session, workload and
         * OIDC state. User records are excluded because they are per subject; anything else can alter what any
         * subject may do. A newly issued session is not a change, as in {@link #sameDataExceptAddedSessions}.
         */
        boolean sameDataExceptUsers(Snapshot next) {
            if (next == null
                    || !tokens.equals(next.tokens)
                    || !(oidc == null ? next.oidc == null : oidc.sameData(next.oidc))
                    || !(workloads == null ? next.workloads == null : workloads.sameData(next.workloads))
                    || next.sessions.size() < sessions.size()) return false;
            for (var session : sessions.entrySet())
                if (!session.getValue().equals(next.sessions.get(session.getKey()))) return false;
            return true;
        }

        /** Whether every user record is unchanged. One comparison of the frozen maps. */
        boolean sameUsers(Snapshot next) {
            return next != null && users.equals(next.users);
        }

        /** Whether {@code subject} is an enabled user of this snapshot. Only such a subject can be vouched for. */
        boolean hasEnabledUser(String subject) {
            User user = subject == null ? null : users.get(subject);
            return user != null && user.enabled();
        }

        /**
         * User ids whose own record differs between this snapshot and {@code next}. A subject's authority derives
         * only from its own record (see {@link #principal}), so a change confined to OTHER subjects cannot alter
         * what this subject may do. Evaluated at publication, never on the request path.
         */
        java.util.Set<String> changedUsers(Snapshot next) {
            java.util.Set<String> changed = new java.util.HashSet<>();
            for (var entry : users.entrySet())
                if (!entry.getValue().equals(next.users.get(entry.getKey()))) changed.add(entry.getKey());
            for (String id : next.users.keySet()) if (!users.containsKey(id)) changed.add(id);
            return changed;
        }

        /** A newly issued session cannot change the authority of an existing LLM request. */
        boolean sameDataExceptAddedSessions(Snapshot next) {
            if (next == null
                    || !users.equals(next.users)
                    || !tokens.equals(next.tokens)
                    || !(oidc == null ? next.oidc == null : oidc.sameData(next.oidc))
                    || !(workloads == null ? next.workloads == null : workloads.sameData(next.workloads))
                    || next.sessions.size() < sessions.size()) return false;

            // Map.copyOf's entry set can scan linearly per contains(); look up each existing JTI directly.
            for (var session : sessions.entrySet()) {
                if (!session.getValue().equals(next.sessions.get(session.getKey()))) return false;
            }
            return true;
        }

        @Override
        public icu.funkye.clever.auth.WorkloadRecord authenticateWorkload(String credential, long now)
                throws AuthenticationException {
            if (workloads == null)
                throw new AuthenticationException("Workload authentication is unavailable for snapshot requests");
            return workloads.authenticate(credential, now);
        }

        @Override
        public Principal authenticate(TokenClaims claims, long now, boolean bootstrapConfigured)
                throws AuthenticationException {
            if (claims == null || claims.jti() == null || claims.subject() == null)
                throw new AuthenticationException("Missing verified claims");
            if ("session".equals(claims.tokenUse())) {
                SessionTokenRecord s = sessions.get(claims.jti());
                if (s == null) throw new AuthenticationException("Invalid session");
                SessionTokenValidation.requireMatchingActive(s, claims, now);
                return principal(claims.subject(), claims.teams(), claims.teamsClaimPresent());
            }
            if (!"api".equals(claims.tokenUse()) || !claims.teamsClaimPresent())
                throw new AuthenticationException("Invalid API token claims");
            ApiTokenRecord t = tokens.get(claims.jti());
            if (t == null) throw new AuthenticationException("Invalid API token");
            ApiTokenValidation.requireMatchingActive(t, claims, now);
            if ("bootstrap".equals(t.subject())) {
                ApiTokenValidation.requireBootstrapDelegation(t, bootstrapConfigured);
            } else {
                Principal owner = principal(t.subject(), t.teams(), true);
                ApiTokenValidation.requireHumanDelegation(t, owner);
            }
            return new Principal(
                    t.subject(), CredentialType.API_TOKEN, t.permissions(), t.teams(), t.admin() && t.teams() == null);
        }

        @Override
        public ApiTokenRecord apiToken(TokenClaims claims, long now, boolean bootstrapConfigured)
                throws AuthenticationException {
            if (claims == null || !"api".equals(claims.tokenUse())) {
                throw new AuthenticationException("An API token is required");
            }
            authenticate(claims, now, bootstrapConfigured);
            return tokens.get(claims.jti());
        }

        @Override
        public ApiTokenRecord inferenceCaller(String callerId, String team, long now, boolean bootstrapConfigured)
                throws AuthenticationException {
            ApiTokenRecord token = tokens.get(callerId);
            if (token == null) throw new AuthenticationException("Unknown API token");
            ApiTokenValidation.requireActive(token, now);
            if (!Set.of(team).equals(token.teams())) {
                throw new AuthenticationException("OIDC caller team does not match the authoritative catalog");
            }
            if ("bootstrap".equals(token.subject())) {
                ApiTokenValidation.requireBootstrapDelegation(token, bootstrapConfigured);
            } else {
                ApiTokenValidation.requireHumanDelegation(token, principal(token.subject(), token.teams(), true));
            }
            return token;
        }

        /** Revalidate a resource caller with the same platform/team scope as LLM request routing. */
        public ApiTokenRecord resourceCaller(String callerId, String team, long now, boolean bootstrapConfigured)
                throws AuthenticationException {
            ApiTokenRecord token = tokens.get(callerId);
            if (token == null) throw new AuthenticationException("Unknown API token");
            ApiTokenValidation.requireActive(token, now);
            Set<String> expected = "@platform".equals(team) ? Set.of() : Set.of(team);
            if (!expected.equals(token.teams())) throw new AuthenticationException("API token scope has changed");
            if ("bootstrap".equals(token.subject())) {
                ApiTokenValidation.requireBootstrapDelegation(token, bootstrapConfigured);
            } else {
                ApiTokenValidation.requireHumanDelegation(token, principal(token.subject(), token.teams(), true));
            }
            return token;
        }

        private Principal principal(String id, Set<String> narrowed, boolean narrowing) throws AuthenticationException {
            User u = users.get(id);
            if (u == null || !u.enabled()) throw new AuthenticationException("User unavailable");
            if (u.admin()
                    || !narrowing
                    || narrowed == null
                    || narrowed.isEmpty()
                    || u.memberships().equals(narrowed)) return u.fullScope();
            Set<String> teams = PrincipalResolution.effectiveTeams(u.admin(), u.memberships(), narrowed, narrowing);
            return PrincipalResolution.assemble(id, CredentialType.SESSION, u.admin(), teams, u.global(), u.scoped())
                    .withUserIdentity(u.identity());
        }
    }
}
