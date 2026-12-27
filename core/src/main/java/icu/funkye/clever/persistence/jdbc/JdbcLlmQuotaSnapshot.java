package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmQuotaPolicy;
import icu.funkye.clever.llm.LlmQuotaStore;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Quota definitions and existing counters captured in the same transaction as routes and prices. */
public record JdbcLlmQuotaSnapshot(
        Map<Key, Window> limits, Map<String, List<LlmQuotaPolicy>> policies, Map<CounterKey, Counter> counters) {
    public record Key(String team, LlmQuotaStore.Scope scope, String target) {}

    public record CounterKey(String policy, String bucket) {}

    public record Counter(long slot, long used) {}

    public record DeferredRate(String policy, long version, String bucket, LlmQuotaPolicy.Window window, long slot) {}

    public record Window(
            long version,
            LlmQuotaStore.Limits limits,
            long minute,
            long day,
            long requests,
            BigDecimal minuteTokens,
            BigDecimal dayTokens) {}

    public JdbcLlmQuotaSnapshot {
        limits = Map.copyOf(limits);
        var copied = new HashMap<String, List<LlmQuotaPolicy>>();
        policies.forEach((team, entries) -> copied.put(team, List.copyOf(entries)));
        policies = Map.copyOf(copied);
        counters = Map.copyOf(counters);
    }

    boolean sameConfiguration(JdbcLlmQuotaSnapshot other) {
        if (other == null
                || !policies.equals(other.policies)
                || !limits.keySet().equals(other.limits.keySet())) return false;
        return limits.entrySet().stream().allMatch(entry -> {
            var previous = other.limits.get(entry.getKey());
            return entry.getValue().version() == previous.version()
                    && entry.getValue().limits().equals(previous.limits());
        });
    }

    static JdbcLlmQuotaSnapshot load(Connection connection) throws SQLException {
        return load(connection, System.currentTimeMillis());
    }

    static JdbcLlmQuotaSnapshot load(Connection connection, long startedAt) throws SQLException {
        var limits = new HashMap<Key, Window>();
        try (var statement = connection.prepareStatement(
                        """
                SELECT team_id,scope_kind,target_id,version,rpm,concurrency_limit,tpm,daily_tokens,
                       minute_slot,day_slot,requests_used,minute_used,day_used
                  FROM clever_llm_quota WHERE enabled=TRUE
                """);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                var key = new Key(rows.getString(1), LlmQuotaStore.Scope.valueOf(rows.getString(2)), rows.getString(3));
                var policy = new LlmQuotaStore.Limits(
                        rows.getObject(5, Long.class),
                        rows.getObject(6, Long.class),
                        rows.getObject(7, Long.class),
                        rows.getObject(8, Long.class));
                limits.put(
                        key,
                        new Window(
                                rows.getLong(4),
                                policy,
                                rows.getLong(9),
                                rows.getLong(10),
                                rows.getLong(11),
                                rows.getBigDecimal(12),
                                rows.getBigDecimal(13)));
            }
        }
        var policies = new HashMap<String, List<LlmQuotaPolicy>>();
        var firstSlots = new HashMap<String, Long>();
        try (var statement = connection.prepareStatement(
                        "SELECT team_id,id,version,definition FROM clever_llm_rate_policy WHERE enabled=TRUE");
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                var rule = new LlmQuotaPolicy(
                        rows.getString(2), rows.getLong(3), LlmQuotaPolicy.fromJson(rows.getString(4)));
                if (rule.definition().persistentWindow())
                    firstSlots.put(rule.id(), rule.definition().window().slot(startedAt));
                policies.computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>())
                        .add(rule);
            }
        }
        policies.values().forEach(list -> list.sort(java.util.Comparator.comparing(LlmQuotaPolicy::id)));
        var counters = new HashMap<CounterKey, Counter>();
        try (var statement = connection.prepareStatement(
                        """
                SELECT c.policy_id,c.bucket_id,c.window_slot,c.requests_used
                  FROM clever_llm_rate_counter c JOIN clever_llm_rate_policy p ON p.id=c.policy_id
                 WHERE p.enabled=TRUE
                """);
                var rows = statement.executeQuery()) {
            while (rows.next()) {
                // No new local reservation can use a window already expired when this load began.
                String policy = rows.getString(1);
                long slot = rows.getLong(3);
                Long first = firstSlots.get(policy);
                if (first == null || slot < first) continue;
                counters.put(new CounterKey(policy, rows.getString(2)), new Counter(slot, rows.getLong(4)));
            }
        }
        return new JdbcLlmQuotaSnapshot(limits, policies, counters);
    }
}
