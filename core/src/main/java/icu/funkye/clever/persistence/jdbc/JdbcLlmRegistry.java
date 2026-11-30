package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.llm.LlmCallerAccess;
import icu.funkye.clever.llm.LlmCallerStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** Every operation reads the shared primary; neither routing metadata nor secrets are cached. */
public final class JdbcLlmRegistry implements LlmRegistry, LlmCallerStore {
    private static final String PROVIDER =
            """
            SELECT id, team_id, name, base_url, adapter, enabled, (secret_enc IS NOT NULL), version
            FROM clever_llm_provider WHERE team_id=?
            """;
    private static final String MODEL =
            """
            SELECT id, team_id, name, provider_id, provider_model, enabled, version, capability
            FROM clever_llm_model WHERE team_id=?
            """;
    private static final String PRIMARY =
            " FROM clever_llm_model m JOIN clever_llm_provider p" + " ON p.team_id=m.team_id AND p.id=m.provider_id";
    private static final String BACKUP = " FROM clever_llm_model m JOIN clever_llm_fallback f"
            + " ON f.team_id=m.team_id AND f.model_id=m.id JOIN clever_llm_provider p"
            + " ON p.team_id=f.team_id AND p.id=f.provider_id";
    private static final String ELIGIBLE = " WHERE m.team_id=? AND m.enabled=TRUE AND p.enabled=TRUE"
            + " AND p.secret_enc IS NOT NULL AND (p.adapter='openai' OR (p.adapter='anthropic' AND m.capability='chat'))";
    private static final String BY_ALIAS = ELIGIBLE + " AND m.name=?";
    private static final String GRANTED =
            """
             AND EXISTS (SELECT 1 FROM clever_llm_token_model g JOIN clever_api_token t ON t.jti=g.token_id
                         WHERE g.team_id=m.team_id AND g.model_id=m.id AND g.token_id=?
                           AND t.revoked_at IS NULL AND t.expires_at>?)
            """;
    private static final String ROUTE_COLUMNS =
            "SELECT m.id,m.version,p.id,p.version,p.base_url,m.team_id,m.name,p.adapter,";
    private static final String ROUTE_PRIMARY = ROUTE_COLUMNS + "0 AS priority" + PRIMARY + BY_ALIAS;
    private static final String ROUTE_BACKUP = ROUTE_COLUMNS + "f.priority AS priority" + BACKUP + BY_ALIAS;
    private static final String ROUTES = ROUTE_PRIMARY + " UNION ALL " + ROUTE_BACKUP + " ORDER BY priority";
    private static final String GRANTED_ROUTES =
            ROUTE_PRIMARY + GRANTED + " UNION ALL " + ROUTE_BACKUP + GRANTED + " ORDER BY priority";
    private static final String VERIFY_COLUMNS = "SELECT m.id,m.team_id,m.name,p.id,";
    private static final String VERIFY_META = ",m.enabled,m.version,m.capability,p.adapter,p.secret_enc,p.base_url";
    private static final String VERSIONS = " AND m.id=? AND m.version=? AND p.id=? AND p.version=?";
    private static final String VERIFIED =
            VERIFY_COLUMNS + "m.provider_model" + VERIFY_META + PRIMARY + BY_ALIAS + VERSIONS;
    private static final String VERIFIED_BACKUP =
            VERIFY_COLUMNS + "f.provider_model" + VERIFY_META + BACKUP + BY_ALIAS + VERSIONS;

    private final DataSource db;
    private final SecretCipher cipher;

    public JdbcLlmRegistry(DataSource db, SecretCipher cipher) {
        this.db = db;
        this.cipher = cipher;
    }

    @Override
    public List<Provider> providers(String team, String after, int limit) throws SQLException {
        return query(PROVIDER + " AND id>? ORDER BY id LIMIT ?", JdbcLlmRegistry::readProvider, team, after, limit);
    }

    @Override
    public Optional<Provider> provider(String team, String id) throws SQLException {
        return query(PROVIDER + " AND id=?", JdbcLlmRegistry::readProvider, team, id).stream()
                .findFirst();
    }

    private static Provider readProvider(ResultSet row) throws SQLException {
        return new Provider(
                row.getString(1),
                row.getString(2),
                row.getString(3),
                row.getString(4),
                row.getString(5),
                row.getBoolean(6),
                row.getBoolean(7),
                row.getLong(8));
    }

    @Override
    public void createProvider(Provider p, String secret) throws SQLException {
        write(
                """
                INSERT INTO clever_llm_provider(id,team_id,name,base_url,adapter,enabled,secret_enc,version)
                VALUES(?,?,?,?,?,?,?,0)
                """,
                p.id(),
                p.teamId(),
                p.name(),
                p.baseUrl(),
                p.adapter(),
                p.enabled(),
                cipher.encrypt(secret));
    }

    @Override
    public void updateProvider(Provider p, boolean replaceSecret, String secret) throws SQLException {
        if (replaceSecret) {
            write(
                    """
                    UPDATE clever_llm_provider SET name=?,base_url=?,enabled=?,secret_enc=?,version=version+1
                    WHERE team_id=? AND id=? AND version=?
                    """,
                    p.name(),
                    p.baseUrl(),
                    p.enabled(),
                    cipher.encrypt(secret),
                    p.teamId(),
                    p.id(),
                    p.version());
        } else {
            // A retained credential may only be sent to its original configured endpoint.
            write(
                    """
                    UPDATE clever_llm_provider SET name=?,base_url=CASE WHEN secret_enc IS NULL THEN ? ELSE base_url END,enabled=?,version=version+1
                    WHERE team_id=? AND id=? AND version=? AND (base_url=? OR secret_enc IS NULL)
                    """,
                    p.name(),
                    p.baseUrl(),
                    p.enabled(),
                    p.teamId(),
                    p.id(),
                    p.version(),
                    p.baseUrl());
        }
    }

    @Override
    public void deleteProvider(String team, String id, long version) throws SQLException {
        // Lock the parent first so a concurrent FK insert cannot attach an alias during removal.
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var lock = prepare(
                                c,
                                "SELECT id FROM clever_llm_provider WHERE team_id=? AND id=? AND version=? FOR UPDATE",
                                team,
                                id,
                                version);
                        var rows = lock.executeQuery()) {
                    if (!rows.next()) throw new Conflict();
                }
                try (var delete = prepare(
                        c,
                        """
                        DELETE FROM clever_llm_provider WHERE team_id=? AND id=? AND NOT EXISTS
                        (SELECT 1 FROM clever_llm_model WHERE team_id=? AND provider_id=?) AND NOT EXISTS
                        (SELECT 1 FROM clever_llm_fallback WHERE team_id=? AND provider_id=?)
                        """,
                        team,
                        id,
                        team,
                        id,
                        team,
                        id)) {
                    if (delete.executeUpdate() != 1) throw new Conflict();
                }
                try (var quota = prepare(
                        c,
                        "DELETE FROM clever_llm_quota WHERE team_id=? AND scope_kind='TARGET' AND target_id=?",
                        team,
                        id)) {
                    quota.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Override
    public List<Model> models(String team, String after, int limit) throws SQLException {
        return query(MODEL + " AND id>? ORDER BY id LIMIT ?", JdbcLlmRegistry::readModel, team, after, limit);
    }

    @Override
    public Optional<Model> model(String team, String id) throws SQLException {
        return query(MODEL + " AND id=?", JdbcLlmRegistry::readModel, team, id).stream()
                .findFirst();
    }

    private static Model readModel(ResultSet row) throws SQLException {
        return new Model(
                row.getString(1),
                row.getString(2),
                row.getString(3),
                row.getString(4),
                row.getString(5),
                row.getBoolean(6),
                row.getLong(7),
                Capability.fromWireName(row.getString(8)));
    }

    @Override
    public void createModel(Model m) throws SQLException {
        write(
                """
                INSERT INTO clever_llm_model(id,team_id,name,provider_id,provider_model,enabled,version,capability)
                VALUES(?,?,?,?,?,?,0,?)
                """,
                m.id(),
                m.teamId(),
                m.name(),
                m.providerId(),
                m.providerModel(),
                m.enabled(),
                m.capability().wireName());
    }

    @Override
    public void updateModel(Model m) throws SQLException {
        write(
                """
                UPDATE clever_llm_model SET provider_id=?,provider_model=?,enabled=?,capability=?,version=version+1
                WHERE team_id=? AND id=? AND version=? AND NOT EXISTS
                  (SELECT 1 FROM clever_llm_fallback WHERE team_id=? AND model_id=? AND provider_id=?)
                """,
                m.providerId(),
                m.providerModel(),
                m.enabled(),
                m.capability().wireName(),
                m.teamId(),
                m.id(),
                m.version(),
                m.teamId(),
                m.id(),
                m.providerId());
    }

    @Override
    public void deleteModel(String team, String id, long version) throws SQLException {
        write("DELETE FROM clever_llm_model WHERE team_id=? AND id=? AND version=?", team, id, version);
    }

    @Override
    public Route resolve(String team, String alias) throws SQLException {
        return resolveRoute(null, team, alias);
    }

    @Override
    public Route resolveGranted(String tokenId, String team, String alias) throws SQLException {
        return resolveRoute(java.util.Objects.requireNonNull(tokenId), team, alias);
    }

    private Route resolveRoute(String tokenId, String team, String alias) throws SQLException {
        var candidates = loadRoutes(tokenId, team, alias);
        if (!candidates.isEmpty()) return candidates.getFirst();
        if (tokenId != null) throw new LlmCallerAccess.Denied();
        throw new Conflict();
    }

    @Override
    public List<Route> candidates(String tokenId, String team, String alias) throws SQLException {
        return loadRoutes(java.util.Objects.requireNonNull(tokenId), team, alias);
    }

    private List<Route> loadRoutes(String tokenId, String team, String alias) throws SQLException {
        try (var c = db.getConnection();
                var ps = c.prepareStatement(tokenId == null ? ROUTES : GRANTED_ROUTES)) {
            int i = 1;
            long now = Instant.now().getEpochSecond();
            for (int branch = 0; branch < 2; branch++) {
                ps.setString(i++, team);
                ps.setString(i++, alias);
                if (tokenId != null) {
                    ps.setString(i++, tokenId);
                    ps.setLong(i++, now);
                }
            }
            ps.setMaxRows(1 + MAX_FALLBACKS);
            try (var rows = ps.executeQuery()) {
                var result = new java.util.ArrayList<Route>(1 + MAX_FALLBACKS);
                while (rows.next()) {
                    if (team.equals(rows.getString(6)) && alias.equals(rows.getString(7)))
                        result.add(new Route(
                                team,
                                alias,
                                rows.getString(1),
                                rows.getLong(2),
                                rows.getString(3),
                                rows.getLong(4),
                                rows.getString(5),
                                rows.getInt(9),
                                rows.getString(8)));
                }
                return result;
            }
        }
    }

    @Override
    public <T> T dispatchCurrent(Route selected, UpstreamTargetPolicy policy, Dispatch<T> dispatch) throws Exception {
        URI endpoint = policy.validate(selected.baseUrl());
        return dispatchVerified(null, selected, endpoint, dispatch);
    }

    @Override
    public <T> T dispatchGranted(
            String tokenId, Route selected, UpstreamTargetPolicy targets, Recheck caller, Dispatch<T> dispatch)
            throws Exception {
        java.util.Objects.requireNonNull(tokenId);
        URI endpoint = targets.validate(selected.baseUrl());
        caller.run();
        return dispatchVerified(tokenId, selected, endpoint, dispatch);
    }

    private <T> T dispatchVerified(String tokenId, Route selected, URI endpoint, Dispatch<T> dispatch)
            throws Exception {
        // After DNS/policy preparation recheck both identities, eligibility and versions on a fresh connection.
        // Release the JDBC connection before transport I/O.
        Model model;
        String adapter;
        String secret;
        String verify = selected.priority() == 0 ? VERIFIED : VERIFIED_BACKUP;
        try (Connection c = db.getConnection();
                var ps = c.prepareStatement(tokenId == null ? verify : verify + GRANTED)) {
            ps.setString(1, selected.teamId());
            ps.setString(2, selected.alias());
            ps.setString(3, selected.modelId());
            ps.setLong(4, selected.modelVersion());
            ps.setString(5, selected.providerId());
            ps.setLong(6, selected.providerVersion());
            if (tokenId != null) bindGrant(ps, 7, tokenId);
            try (var rows = ps.executeQuery()) {
                if (!rows.next()) throw new Conflict();
                if (!selected.baseUrl().equals(rows.getString(11))) throw new Conflict();
                model = readModel(rows);
                if (!selected.teamId().equals(model.teamId())
                        || !selected.alias().equals(model.name())) throw new Conflict();
                adapter = rows.getString(9);
                secret = cipher.decrypt(rows.getString(10));
                if (secret == null) throw new Conflict();
            }
        }
        return dispatch.send(model, adapter, endpoint, secret);
    }

    private static void bindGrant(PreparedStatement ps, int index, String tokenId) throws SQLException {
        ps.setString(index, tokenId);
        ps.setLong(index + 1, Instant.now().getEpochSecond());
    }

    @Override
    public List<Alias> discover(String tokenId, String team) throws SQLException {
        return query(
                "SELECT m.id,m.name " + PRIMARY + ELIGIBLE + GRANTED + " UNION SELECT m.id,m.name " + BACKUP + ELIGIBLE
                        + GRANTED + " ORDER BY 2",
                row -> new Alias(row.getString(1), row.getString(2)),
                team,
                tokenId,
                Instant.now().getEpochSecond(),
                team,
                tokenId,
                Instant.now().getEpochSecond());
    }

    @Override
    public List<String> grantedIds(String tokenId) throws SQLException {
        return query(
                "SELECT model_id FROM clever_llm_token_model WHERE token_id=? ORDER BY model_id",
                row -> row.getString(1),
                tokenId);
    }

    @Override
    public void issue(ApiTokenRecord record, Set<String> modelIds) throws Exception {
        if (record.teams() == null
                || record.teams().size() != 1
                || modelIds.size() > MAX_GRANTS
                || !(record.permissions().contains("llm.invoke")
                        || record.permissions().contains("*")))
            throw new IllegalArgumentException("Model grants require llm.invoke and one team");
        String team = record.teams().iterator().next();
        try (Connection c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                JdbcApiTokenStore.insert(c, record);
                try (var ps = c.prepareStatement(
                        """
                        INSERT INTO clever_llm_token_model(token_id,team_id,model_id)
                        SELECT ?,team_id,id FROM clever_llm_model WHERE team_id=? AND id=?
                        """)) {
                    ps.setString(1, record.jti());
                    ps.setString(2, team);
                    for (String id : modelIds) {
                        ps.setString(3, id);
                        if (ps.executeUpdate() != 1) throw new IllegalArgumentException("Invalid model grant for team");
                    }
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            }
        }
    }

    @Override
    public Fallbacks fallbacks(String team, String modelId) throws SQLException {
        try (var c = db.getConnection();
                var s = prepare(
                        c,
                        """
                SELECT m.version,f.provider_id,f.provider_model FROM clever_llm_model m LEFT JOIN clever_llm_fallback f
                  ON m.team_id=f.team_id AND m.id=f.model_id WHERE m.team_id=? AND m.id=? ORDER BY f.priority
                """,
                        team,
                        modelId);
                var r = s.executeQuery()) {
            if (!r.next()) throw new java.util.NoSuchElementException();
            long version = r.getLong(1);
            var targets = new java.util.ArrayList<Target>(MAX_FALLBACKS);
            do {
                if (r.getString(2) != null) targets.add(new Target(r.getString(2), r.getString(3)));
            } while (r.next());
            return new Fallbacks(version, targets);
        }
    }

    @Override
    public void replaceFallbacks(String team, String modelId, long version, List<Target> targets) throws SQLException {
        if (targets.size() > MAX_FALLBACKS) throw new IllegalArgumentException("Too many fallback targets");
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                try (var s = prepare(
                                c,
                                "SELECT provider_id FROM clever_llm_model WHERE team_id=? AND id=? AND version=? FOR UPDATE",
                                team,
                                modelId,
                                version);
                        var r = s.executeQuery()) {
                    if (!r.next()) throw new Conflict();
                    String primary = r.getString(1);
                    if (targets.stream().anyMatch(t -> primary.equals(t.providerId()))) throw new Conflict();
                }
                try (var s =
                        prepare(c, "DELETE FROM clever_llm_fallback WHERE team_id=? AND model_id=?", team, modelId)) {
                    s.executeUpdate();
                }
                int priority = 0;
                for (var t : targets) {
                    try (var s = prepare(
                            c,
                            "INSERT INTO clever_llm_fallback(team_id,model_id,priority,provider_id,provider_model) VALUES(?,?,?,?,?)",
                            team,
                            modelId,
                            ++priority,
                            t.providerId(),
                            t.providerModel())) {
                        s.executeUpdate();
                    }
                }
                try (var s = prepare(
                        c, "UPDATE clever_llm_model SET version=version+1 WHERE team_id=? AND id=?", team, modelId)) {
                    s.executeUpdate();
                }
                c.commit();
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                if (e instanceof SQLException sql
                        && sql.getSQLState() != null
                        && sql.getSQLState().startsWith("23")) throw new Conflict();
                throw e;
            }
        }
    }

    private void write(String sql, Object... args) throws SQLException {
        try (Connection c = db.getConnection();
                var ps = prepare(c, sql, args)) {
            if (ps.executeUpdate() != 1) throw new Conflict();
        } catch (SQLException e) {
            if (e.getSQLState() != null && e.getSQLState().startsWith("23")) throw new Conflict();
            throw e;
        }
    }

    @FunctionalInterface
    private interface Row<T> {
        T read(ResultSet row) throws SQLException;
    }

    private <T> List<T> query(String sql, Row<T> mapper, Object... args) throws SQLException {
        try (Connection c = db.getConnection();
                var ps = prepare(c, sql, args);
                var rows = ps.executeQuery()) {
            List<T> result = new ArrayList<>();
            while (rows.next()) result.add(mapper.read(rows));
            return result;
        }
    }

    private static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement ps = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) ps.setObject(i + 1, args[i]);
            return ps;
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
    }
}
