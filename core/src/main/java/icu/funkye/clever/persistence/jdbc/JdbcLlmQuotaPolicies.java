package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore.Scope;
import icu.funkye.clever.llm.LlmRegistry;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;

final class JdbcLlmQuotaPolicies {
    private static final String COLUMNS = "SELECT id,version,definition FROM clever_llm_rate_policy WHERE team_id=?";
    private static final LlmQuotaPolicy.Match UNFILTERED = new LlmQuotaPolicy.Match(null, null, null);
    private final DataSource db;

    JdbcLlmQuotaPolicies(DataSource db) {
        this.db = db;
    }

    List<LlmQuotaPolicy> list(String team) throws SQLException {
        try (var connection = db.getConnection()) {
            return list(connection, team, false);
        }
    }

    LlmQuotaPolicy get(String team, String id) throws SQLException {
        try (var connection = db.getConnection()) {
            return get(connection, team, id);
        }
    }

    LlmQuotaPolicy create(String team, LlmQuotaPolicy.Definition definition) throws SQLException {
        return write(team, connection -> {
            try (var statement =
                    connection.prepareStatement("SELECT COUNT(*) FROM clever_llm_rate_policy WHERE team_id=?")) {
                statement.setString(1, team);
                try (var rows = statement.executeQuery()) {
                    rows.next();
                    if (rows.getInt(1) >= LlmQuotaPolicy.MAX_POLICIES_PER_SCOPE) throw new LlmRegistry.Conflict();
                }
            }
            checkSelectors(connection, team, null, definition);
            String id = UUID.randomUUID().toString();
            try (var statement = connection.prepareStatement(
                    """
                    INSERT INTO clever_llm_rate_policy(id,team_id,version,enabled,definition) VALUES(?,?,0,?,?)
                    """)) {
                statement.setString(1, id);
                statement.setString(2, team);
                statement.setBoolean(3, definition.enabled());
                statement.setString(4, definition.toJson().toString());
                statement.executeUpdate();
            }
            return new LlmQuotaPolicy(id, 0, definition);
        });
    }

    LlmQuotaPolicy replace(String team, String id, long expected, LlmQuotaPolicy.Definition definition)
            throws SQLException {
        return write(team, connection -> {
            var current = get(connection, team, id);
            if (current.version() != expected) throw new LlmRegistry.Conflict();
            checkSelectors(connection, team, current.definition(), definition);
            try (var statement = connection.prepareStatement(
                    """
                    UPDATE clever_llm_rate_policy SET version=version+1, enabled=?, definition=?
                    WHERE team_id=? AND id=? AND version=?
                    """)) {
                statement.setBoolean(1, definition.enabled());
                statement.setString(2, definition.toJson().toString());
                statement.setString(3, team);
                statement.setString(4, id);
                statement.setLong(5, expected);
                if (statement.executeUpdate() != 1) throw new LlmRegistry.Conflict();
            }
            // The counters are cleared only after the version-checked update, in the same transaction. A
            // reservation that read the old definition must then fail its version check or see the committed change,
            // so it can no longer reinsert a counter for the old window after the delete.
            if (!current.definition().group().equals(definition.group())
                    || current.definition().sliding() != definition.sliding()
                    || current.definition().window() != definition.window()) {
                try (var statement =
                        connection.prepareStatement("DELETE FROM clever_llm_rate_counter WHERE policy_id=?")) {
                    statement.setString(1, id);
                    statement.executeUpdate();
                }
            }
            return new LlmQuotaPolicy(id, expected + 1, definition);
        });
    }

    void delete(String team, String id, long expected) throws SQLException {
        write(team, connection -> {
            if (get(connection, team, id).version() != expected) throw new LlmRegistry.Conflict();
            try (var statement = connection.prepareStatement(
                    "DELETE FROM clever_llm_rate_policy WHERE team_id=? AND id=? AND version=?")) {
                statement.setString(1, team);
                statement.setString(2, id);
                statement.setLong(3, expected);
                if (statement.executeUpdate() != 1) throw new LlmRegistry.Conflict();
            }
            return null;
        });
    }

    private <T> T write(String team, Mutation<T> mutation) throws SQLException {
        try (var connection = db.getConnection()) {
            JdbcLlmQuotaStore.transaction(connection);
            try {
                JdbcLlmQuotaStore.prepareQuotaScope(connection, team);
                lockScope(connection, team);
                T result = mutation.apply(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                connection.rollback();
                throw failure;
            }
        }
    }

    private static void checkSelectors(
            Connection connection, String team, LlmQuotaPolicy.Definition current, LlmQuotaPolicy.Definition definition)
            throws SQLException {
        var previous = current == null ? UNFILTERED : current.match();
        var next = definition.match();
        checkSelector(connection, team, Scope.CALLER, previous.callerId(), next.callerId());
        checkSelector(connection, team, Scope.MODEL, previous.modelId(), next.modelId());
        checkSelector(connection, team, Scope.TARGET, previous.providerId(), next.providerId());
        var members = new TreeSet<String>();
        String member = definition.memberId();
        if (member != null && (current == null || !member.equals(current.memberId()))) members.add(member);
        for (var reference : definition.conditions().references()) {
            if (current != null && current.conditions().references().contains(reference)) continue;
            var id = reference.id();
            switch (reference.dimension()) {
                case "caller" -> checkSelector(connection, team, Scope.CALLER, null, id);
                case "model" -> checkSelector(connection, team, Scope.MODEL, null, id);
                case "provider" -> checkSelector(connection, team, Scope.TARGET, null, id);
                case "member" -> members.add(id);
                case "team" -> {
                    if (!team.equals(id)) throw new NoSuchElementException();
                }
                default -> throw new NoSuchElementException();
            }
        }
        if (members.isEmpty()) return;
        if (LlmRegistry.PLATFORM.equals(team)) throw new NoSuchElementException();
        // Lock newly selected memberships through commit, in the same order as admin transfers.
        try (var statement = connection.prepareStatement(
                "SELECT user_id FROM clever_team_member WHERE team_id=? AND user_id=? FOR UPDATE")) {
            statement.setString(1, team);
            for (var id : members) {
                statement.setString(2, id);
                try (var rows = statement.executeQuery()) {
                    if (!rows.next() || !id.equals(rows.getString(1))) throw new NoSuchElementException();
                }
            }
        }
    }

    private static void checkSelector(Connection connection, String team, Scope scope, String previous, String next)
            throws SQLException {
        // Resource deletion can leave an inert selector. Retain it during edits and validate new identifiers.
        if (next != null
                && !Objects.equals(previous, next)
                && !next.equals(JdbcLlmQuotaStore.checkTarget(connection, team, scope, next, false))) {
            throw new NoSuchElementException();
        }
    }

    private static LlmQuotaPolicy get(Connection connection, String team, String id) throws SQLException {
        try (var statement = connection.prepareStatement(COLUMNS + " AND id=?")) {
            statement.setString(1, team);
            statement.setString(2, id);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !id.equals(rows.getString(1))) throw new NoSuchElementException();
                return policy(rows);
            }
        }
    }

    private static List<LlmQuotaPolicy> list(Connection connection, String team, boolean enabled) throws SQLException {
        String sql = COLUMNS + (enabled ? " AND enabled=TRUE" : "") + " ORDER BY id";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setString(1, team);
            try (var rows = statement.executeQuery()) {
                var result = new ArrayList<LlmQuotaPolicy>();
                while (rows.next()) result.add(policy(rows));
                return List.copyOf(result);
            }
        }
    }

    private static LlmQuotaPolicy policy(ResultSet rows) throws SQLException {
        return new LlmQuotaPolicy(rows.getString(1), rows.getLong(2), LlmQuotaPolicy.fromJson(rows.getString(3)));
    }

    private static void lockScope(Connection connection, String team) throws SQLException {
        try (var statement =
                connection.prepareStatement("SELECT id,team_id FROM clever_llm_scope WHERE id=? FOR UPDATE")) {
            statement.setString(1, team);
            try (var rows = statement.executeQuery()) {
                if (!rows.next() || !team.equals(rows.getString(1))) throw new SQLException("Missing LLM quota scope");
                String owner = LlmRegistry.PLATFORM.equals(team) ? null : team;
                if (!Objects.equals(owner, rows.getString(2))) throw new NoSuchElementException();
            }
        }
    }

    static List<LlmQuotaPolicy> lockEnabled(Connection connection, String team) throws SQLException {
        // Keep the common metered path free from per-team locks until the team enables a policy.
        try (var statement = connection.prepareStatement(
                "SELECT 1 FROM clever_llm_rate_policy WHERE team_id=? AND enabled=TRUE LIMIT 1")) {
            statement.setString(1, team);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return List.of();
            }
        }
        lockScope(connection, team);
        return list(connection, team, true);
    }

    /** Persist a locally accepted conditional reservation only for its original live window. */
    static void reserveDeferred(Connection connection, JdbcLlmQuotaSnapshot.DeferredRate rate, long now)
            throws SQLException {
        if (rate.window().slot(now) != rate.slot()) return;
        try (var statement = connection.prepareStatement(
                "SELECT version,enabled FROM clever_llm_rate_policy WHERE id=? FOR UPDATE")) {
            statement.setString(1, rate.policy());
            try (var row = statement.executeQuery()) {
                if (!row.next() || row.getLong(1) != rate.version() || !row.getBoolean(2)) return;
            }
        }
        boolean exists;
        long used;
        try (var statement = connection.prepareStatement(
                "SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=? FOR UPDATE")) {
            statement.setString(1, rate.policy());
            statement.setString(2, rate.bucket());
            try (var row = statement.executeQuery()) {
                exists = row.next();
                if (exists && row.getLong(1) > rate.slot()) return;
                used = exists && row.getLong(1) == rate.slot() ? row.getLong(2) : 0;
            }
        }
        new Counter(rate.policy(), rate.bucket(), rate.slot(), used, exists).reserve(connection);
    }

    record Reservations(List<Counter> counters, long callerWait, long targetWait) {
        private static final Reservations NONE = new Reservations(List.of(), -1, -1);

        void reserve(Connection connection) throws SQLException {
            for (var counter : counters) counter.reserve(connection);
        }
    }

    static Reservations evaluate(
            Connection connection, List<LlmQuotaPolicy> policies, String credential, LlmRegistry.Model model, long now)
            throws SQLException {
        if (policies.isEmpty()) return Reservations.NONE;
        model = JdbcLlmBudgetTags.resolve(connection, credential, model);
        var when = Instant.ofEpochMilli(now);
        var counters = new ArrayList<Counter>();
        long callerWait = -1;
        long targetWait = -1;
        for (var policy : policies) {
            var definition = policy.definition();
            var bucket = definition.bucket(credential, model, when);
            if (bucket == null) continue;
            // The production strategies both reserve these rates locally. A legacy direct JDBC caller
            // cannot replace a rolling or combined limit with a shared fixed counter.
            if (!definition.persistentWindow()) throw new SQLException("This quota requires per-gateway admission");
            var counter = counter(connection, policy, bucket, now);
            if (counter.used() < definition.maxRequests()) {
                counters.add(counter);
            } else if (definition.targetOnly(credential, model)) {
                targetWait = Math.max(targetWait, definition.window().retryAfter(now));
            } else {
                callerWait = Math.max(callerWait, definition.window().retryAfter(now));
            }
        }
        return new Reservations(List.copyOf(counters), callerWait, targetWait);
    }

    private static Counter counter(Connection connection, LlmQuotaPolicy policy, String bucket, long now)
            throws SQLException {
        var definition = policy.definition();
        long slot = definition.window().slot(now);
        try (var statement = connection.prepareStatement(
                """
                SELECT window_slot,requests_used FROM clever_llm_rate_counter WHERE policy_id=? AND bucket_id=?
                """)) {
            statement.setString(1, policy.id());
            statement.setString(2, bucket);
            try (var rows = statement.executeQuery()) {
                boolean exists = rows.next();
                // A stored slot ahead of the clock is never read as an unused window.
                if (exists && rows.getLong(1) > slot) throw new JdbcLlmQuotaStore.ClockRegression();
                long used = exists && rows.getLong(1) == slot ? rows.getLong(2) : 0;
                return new Counter(policy.id(), bucket, slot, used, exists);
            }
        }
    }

    private record Counter(String policy, String bucket, long slot, long used, boolean exists) {
        void reserve(Connection connection) throws SQLException {
            String sql = exists
                    ? "UPDATE clever_llm_rate_counter SET window_slot=?,requests_used=? WHERE policy_id=? AND bucket_id=?"
                    : "INSERT INTO clever_llm_rate_counter(window_slot,requests_used,policy_id,bucket_id) VALUES(?,?,?,?)";
            try (var statement = connection.prepareStatement(sql)) {
                statement.setLong(1, slot);
                statement.setLong(2, used + 1);
                statement.setString(3, policy);
                statement.setString(4, bucket);
                if (statement.executeUpdate() != 1)
                    throw new SQLException("LLM quota counter changed during admission");
            }
        }
    }

    @FunctionalInterface
    private interface Mutation<T> {
        T apply(Connection connection) throws SQLException;
    }
}
