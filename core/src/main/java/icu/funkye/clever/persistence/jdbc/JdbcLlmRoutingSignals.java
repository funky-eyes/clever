package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmRoutingSignal;
import icu.funkye.clever.persistence.StableKeyHash;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class JdbcLlmRoutingSignals {
    private static final long FRESH_MS = 60_000;
    private static final String TARGET =
            """
            FROM clever_llm_usage WHERE team_id=? AND model_id=? AND provider_id=?
              AND route_provider_version=? AND route_model_key=?
            """;

    private JdbcLlmRoutingSignals() {}

    static Map<String, LlmRoutingSignal> read(
            DataSource db, List<LlmRegistry.Route> routes, LlmRoutingSignal.Kind kind, boolean streaming)
            throws SQLException {
        var strategy = routes.getFirst().strategy();
        try (var c = db.getConnection()) {
            c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            c.setAutoCommit(false);
            try {
                long now = strategy == LlmRegistry.RoutingStrategy.LEAST_COST ? 0 : JdbcLlmQuotaStore.now(c);
                var result = new HashMap<String, LlmRoutingSignal>();
                for (var route : routes) {
                    var signal =
                            switch (strategy) {
                                case LEAST_COST ->
                                    new LlmRoutingSignal(
                                            JdbcLlmSpendStore.pricing(
                                                    c,
                                                    route.providerId(),
                                                    StableKeyHash.sha256(route.providerModel()),
                                                    false),
                                            null,
                                            0);
                                case LEAST_LATENCY ->
                                    new LlmRoutingSignal(null, latency(c, route, kind, streaming, now), 0);
                                case LEAST_BUSY -> new LlmRoutingSignal(null, null, inFlight(c, route, kind, now));
                                default -> throw new IllegalArgumentException("Expected a metric-based strategy");
                            };
                    result.put(route.providerId(), signal);
                }
                c.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                c.rollback();
                throw e;
            }
        }
    }

    private static Double latency(
            Connection c, LlmRegistry.Route route, LlmRoutingSignal.Kind kind, boolean streaming, long now)
            throws SQLException {
        String column = streaming ? "first_content_ns" : "duration_ns";
        String sql = "SELECT " + column + " " + TARGET
                + " AND route_kind=? AND streaming=? AND outcome='SUCCESS' AND " + column + ">0"
                + " AND route_started_ms>=? AND route_started_ms<=?"
                + " ORDER BY route_started_ms DESC,request_id DESC,attempt_no DESC LIMIT 8";
        try (var s = c.prepareStatement(sql)) {
            bind(s, route);
            s.setString(6, kind.name());
            s.setBoolean(7, streaming);
            s.setLong(8, now - FRESH_MS);
            s.setLong(9, now);
            try (var r = s.executeQuery()) {
                double total = 0;
                int samples = 0;
                while (r.next()) {
                    total += r.getLong(1);
                    samples++;
                }
                return samples == 0 ? null : total / samples;
            }
        }
    }

    private static long inFlight(Connection c, LlmRegistry.Route route, LlmRoutingSignal.Kind kind, long now)
            throws SQLException {
        String operation =
                switch (kind) {
                    case DECISIONS, RERANK, REALTIME, PASSTHROUGH -> " AND route_kind='" + kind.name() + "'";
                    case SPEECH -> " AND route_kind='SPEECH'";
                    case IMAGE_GENERATION -> " AND route_kind='IMAGE_GENERATION'";
                    case IMAGE_EDITING -> " AND route_kind='IMAGE_EDITING'";
                    case TRANSCRIPTION -> " AND route_kind='TRANSCRIPTION'";
                    case TRANSLATION -> " AND route_kind='TRANSLATION'";
                    case VIDEO -> " AND route_kind='VIDEO'";
                    default ->
                        " AND (route_kind IS NULL OR route_kind NOT IN "
                                + "('DECISIONS','RERANK','SPEECH','IMAGE_GENERATION','IMAGE_EDITING','TRANSCRIPTION','TRANSLATION','VIDEO','REALTIME','PASSTHROUGH'))";
                };
        try (var s = c.prepareStatement(
                "SELECT COUNT(*) " + TARGET + " AND outcome='pending' AND route_expires_at_ms>?" + operation)) {
            bind(s, route);
            s.setLong(6, now);
            try (var r = s.executeQuery()) {
                r.next();
                return r.getLong(1);
            }
        }
    }

    private static void bind(PreparedStatement s, LlmRegistry.Route route) throws SQLException {
        s.setString(1, route.teamId());
        s.setString(2, route.modelId());
        s.setString(3, route.providerId());
        s.setLong(4, route.providerVersion());
        s.setString(5, StableKeyHash.sha256(route.providerModel()));
    }
}
