package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmHealthPolicy;
import icu.funkye.clever.llm.LlmHealthStore;
import icu.funkye.clever.llm.LlmRegistry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static icu.funkye.clever.persistence.jdbc.JdbcLlmHealthStore.databaseTime;
import static icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry.prepare;

/** Claims work for one concrete primary revision across replicas using the database clock. */
final class JdbcLlmBackgroundHealth {
    private static final String BACKGROUND_POLICY = "%\"background_check\":{%";
    private static final String ELIGIBLE =
            """
            FROM clever_llm_model m JOIN clever_llm_provider p ON p.id=m.provider_id AND p.team_id=m.team_id
            """;
    private static final String SELECTABLE =
            """
            m.catalog_model_id IS NULL AND m.team_id<>? AND m.enabled=TRUE AND m.capability='chat'
              AND m.name NOT LIKE '%*%' AND m.provider_model NOT LIKE '%*%'
              AND m.health_policy LIKE ? AND p.adapter='openai' AND p.enabled=TRUE AND p.secret_enc IS NOT NULL
            """;
    private final DataSource db;

    JdbcLlmBackgroundHealth(DataSource db) {
        this.db = db;
    }

    record Due(String team, String alias) {}

    static List<Due> configured(Connection c) throws SQLException {
        String sql = "SELECT m.team_id,m.name " + ELIGIBLE + " WHERE " + SELECTABLE + " ORDER BY m.id";
        try (var statement = prepare(c, sql, LlmRegistry.PLATFORM, BACKGROUND_POLICY);
                var rows = statement.executeQuery()) {
            var targets = new ArrayList<Due>();
            while (rows.next()) targets.add(new Due(rows.getString(1), rows.getString(2)));
            return targets;
        }
    }

    List<Due> due(int limit) throws SQLException {
        try (var c = db.getConnection()) {
            long now = databaseTime(c);
            String sql = "SELECT m.team_id,m.name " + ELIGIBLE
                    + """
                    LEFT JOIN clever_llm_background_health b ON b.model_id=m.id
                    WHERE
                    """
                    + SELECTABLE
                    + """
                    AND (b.model_id IS NULL OR (b.lease_until<=? AND
                        (b.due_at<=? OR b.provider_id<>p.id OR b.model_version<>m.version OR b.provider_version<>p.version)))
                    ORDER BY COALESCE(b.due_at,0),m.id LIMIT ?
                    """;
            try (var statement = prepare(c, sql, LlmRegistry.PLATFORM, BACKGROUND_POLICY, now, now, limit);
                    var rows = statement.executeQuery()) {
                var targets = new ArrayList<Due>(limit);
                while (rows.next()) targets.add(new Due(rows.getString(1), rows.getString(2)));
                return targets;
            }
        }
    }

    LlmHealthStore.BackgroundPermit claim(LlmHealthStore.Target target) throws SQLException {
        var settings = target.policy().background();
        if (settings == null) return null;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                var permit = claim(c, target, settings);
                c.commit();
                return permit;
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static LlmHealthStore.BackgroundPermit claim(
            Connection c, LlmHealthStore.Target target, LlmHealthPolicy.Background settings) throws SQLException {
        if (!current(c, target)) return null;
        long now = databaseTime(c);
        boolean exists;
        boolean matches = false;
        try (var read = prepare(
                        c,
                        """
                SELECT provider_id,model_version,provider_version,due_at,lease_until
                FROM clever_llm_background_health WHERE model_id=?
                """,
                        target.modelId());
                var row = read.executeQuery()) {
            exists = row.next();
            if (exists) {
                matches = target.providerId().equals(row.getString(1))
                        && target.modelVersion() == row.getLong(2)
                        && target.providerVersion() == row.getLong(3);
                // Wait for a previous revision's in-flight probe to finish as well.
                if (row.getLong(5) > now || matches && row.getLong(4) > now) return null;
            }
        }
        String id = UUID.randomUUID().toString();
        long due = now + 1000L * settings.intervalSeconds();
        long leased = now + 1000L * (settings.timeoutSeconds() + 10);
        if (!exists) {
            try (var insert = prepare(
                    c,
                    """
                    INSERT INTO clever_llm_background_health
                    (provider_id,model_version,provider_version,due_at,lease_id,lease_until,model_id,unhealthy_until)
                    VALUES (?,?,?,?,?,?,?,0)
                    """,
                    target.providerId(),
                    target.modelVersion(),
                    target.providerVersion(),
                    due,
                    id,
                    leased,
                    target.modelId())) {
                insert.executeUpdate();
            }
        } else {
            String keep = matches ? "" : ",unhealthy_until=0,checked_at=NULL,status_code=NULL";
            try (var update = prepare(
                    c,
                    """
                    UPDATE clever_llm_background_health
                    SET provider_id=?,model_version=?,provider_version=?,due_at=?,lease_id=?,lease_until=?
                    """
                            + keep + " WHERE model_id=?",
                    target.providerId(),
                    target.modelVersion(),
                    target.providerVersion(),
                    due,
                    id,
                    leased,
                    target.modelId())) {
                update.executeUpdate();
            }
        }
        return new LlmHealthStore.BackgroundPermit(target, id);
    }

    boolean canDispatch(LlmHealthStore.BackgroundPermit permit) throws SQLException {
        var target = permit.target();
        try (var c = db.getConnection()) {
            long deadline =
                    databaseTime(c) + 1000L * target.policy().background().timeoutSeconds();
            String sql = "SELECT 1 " + ELIGIBLE
                    + """
                    JOIN clever_llm_background_health b ON b.model_id=m.id AND b.provider_id=p.id
                        AND b.model_version=m.version AND b.provider_version=p.version
                    WHERE m.id=? AND m.version=? AND p.id=? AND p.version=? AND b.lease_id=? AND b.lease_until>?
                      AND
                    """
                    + SELECTABLE;
            try (var statement = prepare(
                            c,
                            sql,
                            target.modelId(),
                            target.modelVersion(),
                            target.providerId(),
                            target.providerVersion(),
                            permit.leaseId(),
                            deadline,
                            LlmRegistry.PLATFORM,
                            BACKGROUND_POLICY);
                    var rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    void finish(LlmHealthStore.BackgroundPermit permit, LlmHealthStore.BackgroundOutcome outcome, Integer status)
            throws SQLException {
        var target = permit.target();
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (outcome != LlmHealthStore.BackgroundOutcome.SKIPPED && current(c, target)) {
                    long now = databaseTime(c);
                    boolean unhealthy = outcome == LlmHealthStore.BackgroundOutcome.FAILURE
                            || outcome == LlmHealthStore.BackgroundOutcome.IGNORED && blocked(c, target);
                    long expiry = unhealthy
                            ? now + 3000L * target.policy().background().intervalSeconds()
                            : 0;
                    try (var update = prepare(
                            c,
                            """
                            UPDATE clever_llm_background_health
                            SET unhealthy_until=?,checked_at=?,status_code=?,lease_id=NULL,lease_until=0
                            WHERE model_id=? AND provider_id=? AND model_version=? AND provider_version=?
                              AND lease_id=? AND lease_until>?
                            """,
                            expiry,
                            now,
                            status,
                            target.modelId(),
                            target.providerId(),
                            target.modelVersion(),
                            target.providerVersion(),
                            permit.leaseId(),
                            now)) {
                        update.executeUpdate();
                    }
                } else {
                    try (var release = prepare(
                            c,
                            """
                            UPDATE clever_llm_background_health SET lease_id=NULL,lease_until=0
                            WHERE model_id=? AND lease_id=?
                            """,
                            target.modelId(),
                            permit.leaseId())) {
                        release.executeUpdate();
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    static boolean blocked(Connection c, LlmHealthStore.Target target) throws SQLException {
        if (target.policy().background() == null) return false;
        try (var read = prepare(
                        c,
                        """
                SELECT unhealthy_until,CURRENT_TIMESTAMP(3) FROM clever_llm_background_health
                WHERE model_id=? AND provider_id=? AND model_version=? AND provider_version=?
                """,
                        target.modelId(),
                        target.providerId(),
                        target.modelVersion(),
                        target.providerVersion());
                var row = read.executeQuery()) {
            return row.next() && row.getLong(1) > row.getTimestamp(2).getTime();
        }
    }

    private static boolean current(Connection c, LlmHealthStore.Target target) throws SQLException {
        // Serialize background lease updates on the same authoritative model row as passive observations.
        try (var lock = prepare(
                        c,
                        "SELECT 1 FROM clever_llm_model WHERE id=? AND version=? FOR UPDATE",
                        target.modelId(),
                        target.modelVersion());
                var locked = lock.executeQuery()) {
            if (!locked.next()) return false;
        }
        String sql =
                "SELECT 1 " + ELIGIBLE + " WHERE m.id=? AND m.version=? AND p.id=? AND p.version=? AND " + SELECTABLE;
        try (var verify = prepare(
                        c,
                        sql,
                        target.modelId(),
                        target.modelVersion(),
                        target.providerId(),
                        target.providerVersion(),
                        LlmRegistry.PLATFORM,
                        BACKGROUND_POLICY);
                var row = verify.executeQuery()) {
            return row.next();
        }
    }
}
