package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.ApiTokenStore;
import icu.funkye.clever.auth.ApiTokenValidation;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

public final class JdbcApiTokenStore implements ApiTokenStore {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final TypeReference<Set<String>> STRING_SET = new TypeReference<>() {};
    private static final String SINGLE_TEAM_DELEGATION =
            "SELECT t.*,o.* FROM (SELECT jti,subject,name,permissions_json,teams_json,is_admin,issued_at,"
                    + "expires_at,revoked_at,suspended FROM clever_api_token WHERE jti=?) t LEFT JOIN ("
                    + JdbcIdentityStore.narrowedPrincipalSql(1)
                    + ") o ON o.id=t.subject";
    private final DataSource dataSource;

    boolean usesDataSource(DataSource candidate) {
        return dataSource == candidate;
    }

    public boolean sharesDataSource(IdentityStore identities) {
        return JdbcStorageBackend.isAuthoritativeTransactionDomain(dataSource)
                && identities instanceof JdbcIdentityStore jdbc
                && jdbc.usesDataSource(dataSource);
    }

    /**
     * The caller already verified the signed single-team API claims against its snapshot. Read the
     * current token and owner at one fresh statement snapshot on every check. The signed subject and
     * team bound the lookup only. Validate the catalog before consuming any owner grants.
     */
    public ApiTokenRecord requireSingleTeamDelegation(LocalJwtService.TokenClaims claims) throws Exception {
        return requireDelegation(
                claims.jti(),
                claims.subject(),
                claims.teams(),
                token -> ApiTokenValidation.requireMatchingActive(
                        token, claims, Instant.now().getEpochSecond()));
    }

    /** The verified OIDC mapping identifies a single team. Never treat its external subject as a local owner. */
    public void requireMappedDelegation(String callerId, String teamId, ApiTokenRecord binding) throws Exception {
        var teams = Set.of(teamId);
        if (!teams.equals(binding.teams())) {
            throw new AuthenticationException("OIDC caller team does not match the authoritative catalog");
        }
        requireDelegation(callerId, binding.subject(), teams, token -> {
            ApiTokenValidation.requireActive(token, Instant.now().getEpochSecond());
            ApiTokenValidation.requireSameApiToken(binding, token);
        });
    }

    @FunctionalInterface
    private interface TokenCheck {
        void validate(ApiTokenRecord token) throws AuthenticationException;
    }

    private ApiTokenRecord requireDelegation(String id, String subject, Set<String> teams, TokenCheck check)
            throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(SINGLE_TEAM_DELEGATION)) {
            ps.setString(1, id);
            JdbcIdentityStore.bindNarrowedPrincipal(ps, 2, subject, teams);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new AuthenticationException("Unknown API token");
                var token = read(rs);
                check.validate(token);
                if (!token.subject().equals(rs.getString("id")))
                    throw new AuthenticationException("Authenticated user no longer exists");
                var owner = JdbcIdentityStore.readNarrowedPrincipal(rs, CredentialType.SESSION, token.teams());
                ApiTokenValidation.requireHumanDelegation(token, owner);
                return token;
            }
        }
    }

    public JdbcApiTokenStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public ApiTokenRecord create(ApiTokenRecord record) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            insert(c, record);
        }
        return record;
    }

    static void insert(Connection c, ApiTokenRecord record) throws Exception {
        String sql =
                "INSERT INTO clever_api_token (jti,subject,name,subject_name_hash,permissions_json,teams_json,is_admin,issued_at,expires_at,revoked_at,suspended) VALUES (?,?,?,?,?,?,?,?,?,?,?)";
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, record.jti());
            ps.setString(i++, record.subject());
            ps.setString(i++, record.name());
            ps.setString(i++, StableKeyHash.composite(record.subject(), record.name()));
            ps.setString(i++, JSON.writeValueAsString(record.permissions()));
            if (record.teams() == null) ps.setNull(i++, Types.VARCHAR);
            else ps.setString(i++, JSON.writeValueAsString(record.teams()));
            ps.setBoolean(i++, record.admin());
            ps.setLong(i++, record.issuedAt());
            ps.setLong(i++, record.expiresAt());
            if (record.revokedAt() == null) ps.setNull(i++, Types.BIGINT);
            else ps.setLong(i++, record.revokedAt());
            ps.setBoolean(i, record.suspended());
            ps.executeUpdate();
        }
    }

    @Override
    public Optional<ApiTokenRecord> find(String jti) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("SELECT * FROM clever_api_token WHERE jti=?")) {
            ps.setString(1, jti);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(read(rs)) : Optional.empty();
            }
        }
    }

    @Override
    public List<ApiTokenRecord> list(String subject, boolean allSubjects) throws Exception {
        String sql = allSubjects
                ? "SELECT * FROM clever_api_token ORDER BY issued_at DESC,jti"
                : "SELECT * FROM clever_api_token WHERE subject=? ORDER BY issued_at DESC,jti";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            if (!allSubjects) ps.setString(1, subject);
            try (ResultSet rs = ps.executeQuery()) {
                List<ApiTokenRecord> result = new ArrayList<>();
                while (rs.next()) result.add(read(rs));
                return List.copyOf(result);
            }
        }
    }

    @Override
    public boolean revoke(String jti, String subject, boolean allSubjects, long revokedAt) throws Exception {
        String sql = allSubjects
                ? "UPDATE clever_api_token SET revoked_at=? WHERE jti=? AND revoked_at IS NULL"
                : "UPDATE clever_api_token SET revoked_at=? WHERE jti=? AND subject=? AND revoked_at IS NULL";
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, revokedAt);
            ps.setString(2, jti);
            if (!allSubjects) ps.setString(3, subject);
            return ps.executeUpdate() == 1;
        }
    }

    private static ApiTokenRecord read(ResultSet rs) throws Exception {
        String teamsJson = rs.getString("teams_json");
        Set<String> teams = teamsJson == null ? null : JSON.readValue(teamsJson, STRING_SET);
        long revoked = rs.getLong("revoked_at");
        Long revokedAt = rs.wasNull() ? null : revoked;
        return new ApiTokenRecord(
                rs.getString("jti"),
                rs.getString("subject"),
                rs.getString("name"),
                JSON.readValue(rs.getString("permissions_json"), STRING_SET),
                teams,
                rs.getBoolean("is_admin"),
                rs.getLong("issued_at"),
                rs.getLong("expires_at"),
                revokedAt,
                rs.getBoolean("suspended"));
    }
}
