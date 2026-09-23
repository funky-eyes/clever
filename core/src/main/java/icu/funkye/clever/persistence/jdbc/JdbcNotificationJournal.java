package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.subscriptions.NotificationEvent;
import icu.funkye.clever.subscriptions.NotificationEventDraft;
import icu.funkye.clever.subscriptions.NotificationEventType;
import icu.funkye.clever.subscriptions.NotificationJournal;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;

/** JDBC-backed ordered event journal suitable for multi-replica notification fan-out. */
public final class JdbcNotificationJournal implements NotificationJournal {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final DataSource dataSource;
    private final SecretCipher secretCipher;

    public JdbcNotificationJournal(DataSource dataSource, SecretCipher secretCipher) {
        this.dataSource = dataSource;
        this.secretCipher = secretCipher;
    }

    @Override
    public long publish(NotificationEventDraft value) throws Exception {
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                lockPublishFence(c);
                long sequence = insertEvent(c, secretCipher, value);
                c.commit();
                return sequence;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    /**
     * Enqueue an event on the caller's transaction. The caller owns commit/rollback, allowing the business mutation
     * and its durable invalidation to become visible atomically.
     */
    static void enqueueOutbox(Connection c, SecretCipher secretCipher, NotificationEventDraft value) throws Exception {
        String sql = """
                INSERT INTO clever_notification_outbox
                (event_type,required_permission,visibility,team_id,owner_id,subject_id,gateway_id,entity_id,
                 entity_key_enc,server_ids_json,payload_enc,created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql)) {
            bindDraft(ps, secretCipher, value);
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("notification outbox insert did not affect one row");
            }
        }
    }

    /**
     * Atomically promote pending outbox rows into the ordered journal. The publish fence is held in the same
     * transaction as row locking, journal inserts and outbox deletes, so concurrent replicas cannot duplicate a row
     * and a crash cannot leave a deleted outbox row without its journal event.
     */
    @Override
    public int dispatchPending(int limit) throws Exception {
        if (limit <= 0) return 0;
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                // Avoid taking the global publication fence on every idle scheduler tick. Missing a row that commits
                // immediately after this probe is harmless: it remains durable and the next dispatch cycle observes it.
                if (!hasPendingOutbox(c)) {
                    c.commit();
                    return 0;
                }
                lockPublishFence(c);
                List<OutboxEntry> pending = readOutboxForUpdate(c, limit);
                if (pending.isEmpty()) {
                    c.commit();
                    return 0;
                }
                try (PreparedStatement delete = c.prepareStatement(
                        "DELETE FROM clever_notification_outbox WHERE id=?")) {
                    for (OutboxEntry entry : pending) {
                        insertEvent(c, secretCipher, entry.event());
                        delete.setLong(1, entry.id());
                        if (delete.executeUpdate() != 1) {
                            throw new IllegalStateException(
                                    "notification outbox row disappeared while dispatching: " + entry.id());
                        }
                    }
                }
                c.commit();
                return pending.size();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private static boolean hasPendingOutbox(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT 1 FROM clever_notification_outbox")) {
            ps.setMaxRows(1);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    @Override
    public NotificationOutboxStatus outboxStatus() throws Exception {
        try (Connection c = dataSource.getConnection(); Statement statement = c.createStatement();
             ResultSet rs = statement.executeQuery(
                     "SELECT COUNT(*),MIN(created_at) FROM clever_notification_outbox")) {
            if (!rs.next()) throw new IllegalStateException("notification outbox status returned no row");
            long pending = rs.getLong(1);
            long oldest = rs.getLong(2);
            return new NotificationOutboxStatus(pending, rs.wasNull() ? null : oldest);
        }
    }

    private List<OutboxEntry> readOutboxForUpdate(Connection c, int limit) throws Exception {
        List<OutboxEntry> result = new ArrayList<>(Math.min(limit, 256));
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM clever_notification_outbox ORDER BY id FOR UPDATE")) {
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new OutboxEntry(rs.getLong("id"), readDraft(rs)));
                }
            }
        }
        return List.copyOf(result);
    }

    private NotificationEventDraft readDraft(ResultSet rs) throws Exception {
        String payloadEnc = rs.getString("payload_enc");
        JsonNode payload = payloadEnc == null ? null : JSON.readTree(secretCipher.decrypt(payloadEnc));
        return new NotificationEventDraft(
                NotificationEventType.parse(rs.getString("event_type")),
                rs.getString("required_permission"),
                Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"),
                rs.getString("owner_id"),
                rs.getString("subject_id"),
                rs.getString("gateway_id"),
                rs.getString("entity_id"),
                decryptNullable(rs.getString("entity_key_enc")),
                parseServerIds(rs.getString("server_ids_json")),
                payload,
                rs.getLong("created_at"));
    }

    private static long insertEvent(Connection c, SecretCipher secretCipher, NotificationEventDraft value)
            throws Exception {
        String sql = """
                INSERT INTO clever_notification_event
                (event_type,required_permission,visibility,team_id,owner_id,subject_id,gateway_id,entity_id,
                 entity_key_enc,server_ids_json,payload_enc,created_at,published_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                """;
        try (PreparedStatement ps = c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            bindDraft(ps, secretCipher, value);
            ps.setLong(13, System.currentTimeMillis());
            if (ps.executeUpdate() != 1) {
                throw new IllegalStateException("notification event insert did not affect one row");
            }
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) {
                    throw new IllegalStateException("database did not return notification sequence");
                }
                return keys.getLong(1);
            }
        }
    }

    private static void bindDraft(PreparedStatement ps, SecretCipher secretCipher, NotificationEventDraft value)
            throws Exception {
        int i = 1;
        ps.setString(i++, value.type().name());
        ps.setString(i++, value.requiredPermission());
        ps.setString(i++, value.visibility().wireValue());
        nullable(ps, i++, value.teamId());
        nullable(ps, i++, value.ownerId());
        nullable(ps, i++, value.subjectId());
        nullable(ps, i++, value.gatewayId());
        nullable(ps, i++, value.entityId());
        // list_changed notifications never consume entityKey. Persisting Tool names / Resource URIs / Prompt names
        // here only creates an unnecessary encryption-key dependency for durable invalidation.
        String persistedEntityKey = isListChange(value.type()) ? null : value.entityKey();
        nullable(ps, i++, encryptNullable(secretCipher, persistedEntityKey));
        ps.setString(i++, JSON.writeValueAsString(value.serverIds()));
        nullable(ps, i++, value.payload() == null
                ? null : secretCipher.encrypt(JSON.writeValueAsString(value.payload())));
        ps.setLong(i, value.createdAt());
    }

    /**
     * Serialize sequence allocation through one database row. Identity/sequence values are allocated before commit
     * on PostgreSQL/MySQL/H2, so concurrent publishers can otherwise commit sequence N+1 before N. A reader that
     * advances its cursor to N+1 would then permanently skip the later-committed N row.
     */
    static void lockPublishFence(Connection c) throws Exception {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT id FROM clever_notification_publish_fence WHERE id=1 FOR UPDATE");
             ResultSet rs = ps.executeQuery()) {
            if (!rs.next()) {
                throw new IllegalStateException("notification publish fence row is missing");
            }
        }
    }

    @Override
    public List<NotificationEvent> readAfter(long sequence, int limit) throws Exception {
        if (limit <= 0) return List.of();
        String sql = "SELECT * FROM clever_notification_event WHERE sequence>? ORDER BY sequence";
        List<NotificationEvent> result = new ArrayList<>(Math.min(limit, 256));
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setLong(1, sequence);
            ps.setMaxRows(limit);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(read(rs));
            }
        }
        return List.copyOf(result);
    }

    @Override
    public long latestSequence() throws Exception {
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(sequence),0) FROM clever_notification_event")) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    @Override
    public int deleteOlderThan(long publishedAtExclusive) throws Exception {
        try (Connection c = dataSource.getConnection();
             PreparedStatement ps = c.prepareStatement(
                     "DELETE FROM clever_notification_event WHERE published_at<?")) {
            ps.setLong(1, publishedAtExclusive);
            return ps.executeUpdate();
        }
    }

    @Override
    public int deleteOlderThan(long publishedAtExclusive, int limit) throws Exception {
        if (limit <= 0) return 0;
        try (Connection c = dataSource.getConnection()) {
            boolean previousAutoCommit = c.getAutoCommit();
            c.setAutoCommit(false);
            try {
                ArrayList<Long> sequences = new ArrayList<>(Math.min(limit, 512));
                try (PreparedStatement select = c.prepareStatement(
                        "SELECT sequence FROM clever_notification_event "
                                + "WHERE published_at<? ORDER BY sequence")) {
                    select.setLong(1, publishedAtExclusive);
                    select.setMaxRows(limit);
                    try (ResultSet rs = select.executeQuery()) {
                        while (rs.next()) sequences.add(rs.getLong(1));
                    }
                }
                if (sequences.isEmpty()) {
                    c.commit();
                    return 0;
                }

                int deleted = 0;
                try (PreparedStatement remove = c.prepareStatement(
                        "DELETE FROM clever_notification_event WHERE sequence=? AND published_at<?")) {
                    for (Long sequence : sequences) {
                        remove.setLong(1, sequence);
                        remove.setLong(2, publishedAtExclusive);
                        deleted += remove.executeUpdate();
                    }
                }
                c.commit();
                return deleted;
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(previousAutoCommit);
            }
        }
    }

    private NotificationEvent read(ResultSet rs) throws Exception {
        String payloadEnc = rs.getString("payload_enc");
        JsonNode payload = payloadEnc == null ? null : JSON.readTree(secretCipher.decrypt(payloadEnc));
        return new NotificationEvent(
                rs.getLong("sequence"), NotificationEventType.parse(rs.getString("event_type")),
                rs.getString("required_permission"), Visibility.parse(rs.getString("visibility")),
                rs.getString("team_id"), rs.getString("owner_id"), rs.getString("subject_id"),
                rs.getString("gateway_id"), rs.getString("entity_id"), decryptNullable(rs.getString("entity_key_enc")),
                parseServerIds(rs.getString("server_ids_json")), payload, rs.getLong("created_at"));
    }

    private static boolean isListChange(NotificationEventType type) {
        return type == NotificationEventType.TOOLS_LIST_CHANGED
                || type == NotificationEventType.RESOURCES_LIST_CHANGED
                || type == NotificationEventType.PROMPTS_LIST_CHANGED;
    }

    private static Set<String> parseServerIds(String json) throws Exception {
        if (json == null || json.isBlank()) return Set.of();
        JsonNode node = JSON.readTree(json);
        if (!node.isArray()) throw new IllegalStateException("invalid server_ids_json in notification journal");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode value : node) if (value.isTextual() && !value.asText().isBlank()) result.add(value.asText());
        return Set.copyOf(result);
    }

    private static String encryptNullable(SecretCipher secretCipher, String value) {
        return value == null || value.isBlank() ? null : secretCipher.encrypt(value);
    }

    private String decryptNullable(String value) {
        return value == null || value.isBlank() ? null : secretCipher.decrypt(value);
    }

    private static void nullable(PreparedStatement ps, int index, String value) throws Exception {
        if (value == null) ps.setNull(index, Types.VARCHAR); else ps.setString(index, value);
    }

    private record OutboxEntry(long id, NotificationEventDraft event) {}
}
