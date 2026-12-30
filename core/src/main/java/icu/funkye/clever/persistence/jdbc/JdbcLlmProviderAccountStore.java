package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.llm.LlmProviderAccountStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.LlmResourceTags;
import icu.funkye.clever.security.SecretCipher;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.UUID;

/** The provider row serializes account administration and observations against provider edits. */
public final class JdbcLlmProviderAccountStore implements LlmProviderAccountStore {
    static final String SNAPSHOT_JOINS = " "
            + """
            LEFT JOIN clever_llm_provider_account a ON a.provider_id=p.id
            LEFT JOIN clever_llm_provider_account_limit lp
              ON lp.provider_id=p.id AND lp.account_id=p.id AND lp.version=p.version
            LEFT JOIN clever_llm_provider_account_limit ls
              ON ls.provider_id=p.id AND ls.account_id=a.id AND ls.version=a.version
            """;
    private static final long USAGE_WINDOW_MILLIS = 86_400_000;
    private final DataSource db;
    private final SecretCipher cipher;

    public JdbcLlmProviderAccountStore(DataSource db, SecretCipher cipher) {
        this.db = db;
        this.cipher = cipher;
    }

    boolean usesDataSource(DataSource candidate) {
        return db == candidate;
    }

    boolean usesCipher(SecretCipher candidate) {
        return cipher == candidate;
    }

    @Override
    public Plan plan(LlmRegistry.Route route) throws SQLException {
        if (!LlmProviderAccountStore.supports(route.adapter())) return new Plan(false, List.of());
        try (var c = db.getConnection()) {
            var current = snapshot(c, route.providerId());
            if (!matches(current, route)) throw new Unavailable();
            if (!current.platform()) return new Plan(false, List.of());
            boolean pooled = current.pooled();
            var primary = new Selection(
                    current.id(),
                    current.version(),
                    true,
                    pooled ? remaining(current.primaryLimit(), current.now()) : 0);
            return pooled
                    ? new Plan(
                            true,
                            List.of(
                                    primary,
                                    new Selection(
                                            current.secondary().id(),
                                            current.secondary().version(),
                                            false,
                                            remaining(current.secondaryLimit(), current.now()))))
                    : new Plan(false, List.of(primary));
        }
    }

    @Override
    public String secret(LlmRegistry.Route route, Selection selection, String primarySecret) throws SQLException {
        try (var c = db.getConnection()) {
            String verified = checkedSecret(snapshot(c, route.providerId()), route, selection, cipher);
            if (selection.primary() && !Objects.equals(verified, primarySecret)) throw new Unavailable();
            return verified;
        }
    }

    record VerifiedCredential(String secret, Map<String, String> tags) {}

    static VerifiedCredential readCredential(
            ResultSet rows, int first, LlmRegistry.Route route, Selection selection, SecretCipher cipher)
            throws SQLException {
        var current = readSnapshot(rows, first);
        var secret = checkedSecret(current, route, selection, cipher);
        var tags = selection.primary()
                ? current.primaryTags()
                : current.secondary().tags();
        return new VerifiedCredential(secret, tags);
    }

    private static String checkedSecret(
            Snapshot current, LlmRegistry.Route route, Selection selection, SecretCipher cipher) {
        if (!matches(current, route) || !current.platform() || !validSelection(current, selection))
            throw new Unavailable();
        var limit = selection.primary() ? current.primaryLimit() : current.secondaryLimit();
        if (current.pooled() && remaining(limit, current.now()) != 0) throw new Unavailable();
        String verified = cipher.decrypt(
                selection.primary()
                        ? current.primarySecret()
                        : current.secondary().secret());
        if (verified == null) throw new Unavailable();
        return verified;
    }

    @Override
    public void limited(LlmRegistry.Route route, Selection selection, long cooldownMillis, String reason)
            throws SQLException {
        if (!LlmProviderAccountStore.supports(route.adapter())) return;
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (lock(c, route.providerId())) {
                    var current = snapshot(c, route.providerId());
                    if (matches(current, route) && current.platform() && validSelection(current, selection)) {
                        var previous = selection.primary() ? current.primaryLimit() : current.secondaryLimit();
                        long delay = Math.clamp(cooldownMillis, 0, MAX_COOLDOWN_MILLIS);
                        long expires = Math.max(previous == null ? 0 : previous.expires(), current.now() + delay);
                        long count = previous == null
                                ? 1
                                : previous.count() == Long.MAX_VALUE ? Long.MAX_VALUE : previous.count() + 1;
                        String safeReason =
                                "quota_exhausted".equals(reason) || "upstream_quota_exhausted".equals(reason)
                                        ? "quota_exhausted"
                                        : "rate_limited";
                        saveLimit(c, route.providerId(), selection, expires, current.now(), count, safeReason);
                    }
                }
                c.commit();
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    @Override
    public Settings settings(String providerId) throws SQLException {
        try (var c = db.getConnection()) {
            return settings(c, platformSnapshot(c, providerId));
        }
    }

    @Override
    public Settings replacePrimaryTags(String providerId, long providerVersion, Map<String, String> requested)
            throws SQLException {
        var tags = LlmResourceTags.immutable(requested);
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (!lock(c, providerId)) throw new NoSuchElementException();
                var current = platformSnapshot(c, providerId);
                if (!LlmProviderAccountStore.supports(current.adapter())) throw new IllegalArgumentException();
                if (current.version() != providerVersion || providerVersion == Long.MAX_VALUE)
                    throw new LlmRegistry.Conflict();
                if (!current.primaryTags().equals(tags)) {
                    try (var update = c.prepareStatement(
                            """
                            UPDATE clever_llm_provider SET primary_account_tags=?,version=version+1
                            WHERE id=? AND version=?
                            """)) {
                        update.setString(1, LlmResourceTags.toStorage(tags));
                        update.setString(2, providerId);
                        update.setLong(3, providerVersion);
                        if (update.executeUpdate() != 1) throw new LlmRegistry.Conflict();
                    }
                }
                var result = settings(c, platformSnapshot(c, providerId));
                c.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    @Override
    public Settings replaceSecondary(
            String providerId,
            long providerVersion,
            long version,
            boolean enabled,
            boolean replaceSecret,
            String secret)
            throws SQLException {
        return replaceSecondary(providerId, providerVersion, version, enabled, replaceSecret, secret, null);
    }

    @Override
    public Settings replaceSecondary(
            String providerId,
            long providerVersion,
            long version,
            boolean enabled,
            boolean replaceSecret,
            String secret,
            Map<String, String> requestedTags)
            throws SQLException {
        var tags = requestedTags == null ? null : LlmResourceTags.immutable(requestedTags);
        try (var c = db.getConnection()) {
            c.setAutoCommit(false);
            try {
                if (!lock(c, providerId)) throw new NoSuchElementException();
                var current = platformSnapshot(c, providerId);
                if (!LlmProviderAccountStore.supports(current.adapter())) throw new IllegalArgumentException();
                var secondary = current.secondary();
                if (current.version() != providerVersion || (secondary == null ? 0 : secondary.version()) != version)
                    throw new LlmRegistry.Conflict();
                String storedTags = LlmResourceTags.toStorage(
                        tags == null ? secondary == null ? Map.of() : secondary.tags() : tags);
                String encrypted =
                        replaceSecret ? cipher.encrypt(secret) : secondary == null ? null : secondary.secret();
                String adapter = replaceSecret
                        ? encrypted == null ? null : current.adapter()
                        : secondary == null ? null : secondary.adapter();
                String baseUrl = replaceSecret
                        ? encrypted == null ? null : current.baseUrl()
                        : secondary == null ? null : secondary.baseUrl();
                if (enabled
                        && (encrypted == null
                                || !Objects.equals(current.adapter(), adapter)
                                || !Objects.equals(current.baseUrl(), baseUrl))) throw new IllegalArgumentException();
                if (secondary == null) {
                    try (var insert = c.prepareStatement(
                            """
                            INSERT INTO clever_llm_provider_account
                            (id,provider_id,version,enabled,secret_enc,bound_adapter,bound_base_url,tags) VALUES (?,?,1,?,?,?,?,?)
                            """)) {
                        insert.setString(1, UUID.randomUUID().toString());
                        insert.setString(2, providerId);
                        insert.setBoolean(3, enabled);
                        insert.setString(4, encrypted);
                        insert.setString(5, adapter);
                        insert.setString(6, baseUrl);
                        insert.setString(7, storedTags);
                        insert.executeUpdate();
                    }
                } else {
                    try (var update = c.prepareStatement(
                            """
                            UPDATE clever_llm_provider_account SET version=version+1,enabled=?,
                              secret_enc=?,bound_adapter=?,bound_base_url=?,tags=? WHERE provider_id=? AND version=?
                            """)) {
                        update.setBoolean(1, enabled);
                        update.setString(2, encrypted);
                        update.setString(3, adapter);
                        update.setString(4, baseUrl);
                        update.setString(5, storedTags);
                        update.setString(6, providerId);
                        update.setLong(7, version);
                        if (update.executeUpdate() != 1) throw new LlmRegistry.Conflict();
                    }
                }
                var settings = settings(c, platformSnapshot(c, providerId));
                c.commit();
                return settings;
            } catch (SQLException | RuntimeException failure) {
                c.rollback();
                throw failure;
            }
        }
    }

    private static Settings settings(Connection c, Snapshot current) throws SQLException {
        if (!LlmProviderAccountStore.supports(current.adapter()))
            return new Settings(current.id(), current.version(), List.of());
        var usage = usage(c, current.id(), current.now());
        var primaryUsage = usage.getOrDefault(current.id(), Usage.EMPTY);
        var primary = new Account(
                current.id(),
                true,
                current.version(),
                current.enabled(),
                current.primarySecret() != null,
                false,
                until(current.primaryLimit()),
                last(current.primaryLimit()),
                count(current.primaryLimit()),
                primaryUsage.attempts(),
                primaryUsage.input(),
                primaryUsage.output(),
                reason(current.primaryLimit()),
                current.primaryTags());
        var secondary = current.secondary();
        var secondaryUsage = secondary == null ? Usage.EMPTY : usage.getOrDefault(secondary.id(), Usage.EMPTY);
        var backup = new Account(
                secondary == null ? null : secondary.id(),
                false,
                secondary == null ? 0 : secondary.version(),
                secondary != null && secondary.enabled(),
                secondary != null && secondary.secret() != null,
                secondary != null && current.needsRotation(),
                until(current.secondaryLimit()),
                last(current.secondaryLimit()),
                count(current.secondaryLimit()),
                secondaryUsage.attempts(),
                secondaryUsage.input(),
                secondaryUsage.output(),
                reason(current.secondaryLimit()),
                secondary == null ? Map.of() : secondary.tags());
        return new Settings(current.id(), current.version(), List.of(primary, backup));
    }

    private static Map<String, Usage> usage(Connection c, String providerId, long now) throws SQLException {
        try (var select = c.prepareStatement(
                """
                SELECT account_id,COUNT(*),
                  SUM(CASE WHEN usage_state IN ('provider_reported','incomplete') THEN CAST(input_tokens AS DECIMAL(38,0)) END),
                  SUM(CASE WHEN usage_state IN ('provider_reported','incomplete') THEN CAST(output_tokens AS DECIMAL(38,0)) END)
                FROM clever_llm_usage
                WHERE provider_id=? AND account_id IS NOT NULL AND started_ms>=? GROUP BY account_id
                """)) {
            select.setString(1, providerId);
            select.setLong(2, now - USAGE_WINDOW_MILLIS);
            try (var rows = select.executeQuery()) {
                var result = new HashMap<String, Usage>();
                while (rows.next())
                    result.put(
                            rows.getString(1),
                            new Usage(rows.getLong(2), rows.getBigDecimal(3), rows.getBigDecimal(4)));
                return result;
            }
        }
    }

    private static Snapshot platformSnapshot(Connection c, String providerId) throws SQLException {
        var current = snapshot(c, providerId);
        if (current == null || !current.platform()) throw new NoSuchElementException();
        return current;
    }

    static String snapshotColumns(Connection c) throws SQLException {
        return """
                p.id,p.team_id,p.version,p.adapter,p.base_url,p.enabled,p.secret_enc,
                a.id,a.version,a.enabled,a.secret_enc,a.bound_adapter,a.bound_base_url,
                lp.cooldown_until_ms,lp.last_rate_limit_at_ms,lp.rate_limit_count,lp.last_reason,
                ls.cooldown_until_ms,ls.last_rate_limit_at_ms,ls.rate_limit_count,ls.last_reason,%s,p.primary_account_tags,a.tags
                """
                .formatted(JdbcLlmQuotaStore.clockMillis(c));
    }

    static final class AccountState {
        private final Snapshot snapshot;
        private final SecretCipher cipher;
        private final long capturedNanos;

        private AccountState(Snapshot snapshot, SecretCipher cipher) {
            this.snapshot = snapshot;
            this.cipher = cipher;
            this.capturedNanos = System.nanoTime();
        }

        LlmProviderAccountStore.Plan plan(LlmRegistry.Route route) {
            var current = current();
            if (!matches(current, route)) throw new LlmProviderAccountStore.Unavailable();
            boolean pooled = current.pooled();
            var primary = new Selection(
                    current.id(),
                    current.version(),
                    true,
                    pooled ? remaining(current.primaryLimit(), current.now()) : 0);
            return pooled
                    ? new Plan(
                            true,
                            List.of(
                                    primary,
                                    new Selection(
                                            current.secondary().id(),
                                            current.secondary().version(),
                                            false,
                                            remaining(current.secondaryLimit(), current.now()))))
                    : new Plan(false, List.of(primary));
        }

        VerifiedCredential credential(LlmRegistry.Route route, Selection selection) {
            var current = current();
            String secret = checkedSecret(current, route, selection, cipher);
            var tags = selection.primary()
                    ? current.primaryTags()
                    : current.secondary().tags();
            return new VerifiedCredential(secret, tags);
        }

        private Snapshot current() {
            long elapsed =
                    Math.max(0, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - capturedNanos));
            return new Snapshot(
                    snapshot.id(),
                    snapshot.team(),
                    snapshot.version(),
                    snapshot.adapter(),
                    snapshot.baseUrl(),
                    snapshot.enabled(),
                    snapshot.primarySecret(),
                    snapshot.secondary(),
                    snapshot.primaryLimit(),
                    snapshot.secondaryLimit(),
                    Math.addExact(snapshot.now(), elapsed),
                    snapshot.primaryTags());
        }

        boolean sameData(AccountState other) {
            return sameConfiguration(other)
                    && Objects.equals(snapshot.primaryLimit(), other.snapshot.primaryLimit())
                    && Objects.equals(snapshot.secondaryLimit(), other.snapshot.secondaryLimit());
        }

        /** Credential and selection configuration, excluding operational cooldown observations. */
        boolean sameConfiguration(AccountState other) {
            if (other == null) return false;
            var a = snapshot;
            var b = other.snapshot;
            return a.id().equals(b.id())
                    && a.team().equals(b.team())
                    && a.version() == b.version()
                    && a.adapter().equals(b.adapter())
                    && a.baseUrl().equals(b.baseUrl())
                    && a.enabled() == b.enabled()
                    && Objects.equals(a.primarySecret(), b.primarySecret())
                    && Objects.equals(a.secondary(), b.secondary())
                    && a.primaryTags().equals(b.primaryTags());
        }

        boolean sameCredential(AccountState other) {
            if (other == null) return false;
            var a = snapshot;
            var b = other.snapshot;
            return a.id().equals(b.id())
                    && a.team().equals(b.team())
                    && a.version() == b.version()
                    && a.adapter().equals(b.adapter())
                    && a.baseUrl().equals(b.baseUrl())
                    && a.enabled() == b.enabled()
                    && Objects.equals(a.primarySecret(), b.primarySecret())
                    && Objects.equals(a.secondary(), b.secondary());
        }
    }

    static AccountState capture(Connection connection, LlmRegistry.Route route, SecretCipher cipher)
            throws SQLException {
        if (!LlmProviderAccountStore.supports(route.adapter())) return null;
        var current = snapshot(connection, route.providerId());
        if (!matches(current, route)) throw new LlmProviderAccountStore.Unavailable();
        return current.platform() ? new AccountState(current, cipher) : null;
    }

    /** One account query for the distinct providers in a bounded model batch. */
    static Map<String, AccountState> captureBatch(
            Connection c, Map<String, LlmRegistry.Route> providers, SecretCipher cipher) throws SQLException {
        if (providers.isEmpty()) return Map.of();
        var accounts = new HashMap<String, AccountState>();
        String query = "SELECT " + snapshotColumns(c) + " FROM clever_llm_provider p" + SNAPSHOT_JOINS
                + " WHERE p.id IN (" + String.join(",", java.util.Collections.nCopies(providers.size(), "?")) + ")";
        try (var s = JdbcLlmRegistry.prepare(c, query, providers.keySet().toArray());
                var r = s.executeQuery()) {
            var remaining = new HashMap<>(providers);
            while (r.next()) {
                var current = readSnapshot(r, 1);
                var route = remaining.remove(current.id());
                if (route == null || !matches(current, route)) throw new LlmProviderAccountStore.Unavailable();
                if (current.platform()) accounts.put(current.id(), new AccountState(current, cipher));
            }
            if (!remaining.isEmpty()) throw new LlmProviderAccountStore.Unavailable();
        }
        return accounts;
    }

    private static Snapshot snapshot(Connection c, String id) throws SQLException {
        try (var s = c.prepareStatement(
                "SELECT " + snapshotColumns(c) + " FROM clever_llm_provider p" + SNAPSHOT_JOINS + " WHERE p.id=?")) {
            s.setString(1, id);
            try (var r = s.executeQuery()) {
                return r.next() ? readSnapshot(r, 1) : null;
            }
        }
    }

    private static Snapshot readSnapshot(ResultSet rows, int first) throws SQLException {
        String secondaryId = rows.getString(first + 7);
        var secondary = secondaryId == null
                ? null
                : new Secondary(
                        secondaryId,
                        rows.getLong(first + 8),
                        rows.getBoolean(first + 9),
                        rows.getString(first + 10),
                        rows.getString(first + 11),
                        rows.getString(first + 12),
                        LlmResourceTags.fromStorage(rows.getString(first + 23)));
        return new Snapshot(
                rows.getString(first),
                rows.getString(first + 1),
                rows.getLong(first + 2),
                rows.getString(first + 3),
                rows.getString(first + 4),
                rows.getBoolean(first + 5),
                rows.getString(first + 6),
                secondary,
                limit(rows, first + 13),
                limit(rows, first + 17),
                rows.getLong(first + 21),
                LlmResourceTags.fromStorage(rows.getString(first + 22)));
    }

    private static Limit limit(ResultSet rows, int column) throws SQLException {
        long expires = rows.getLong(column);
        if (rows.wasNull()) return null;
        return new Limit(expires, rows.getLong(column + 1), rows.getLong(column + 2), rows.getString(column + 3));
    }

    private static boolean matches(Snapshot current, LlmRegistry.Route route) {
        return current != null
                && current.enabled()
                && current.primarySecret() != null
                && current.version() == route.providerVersion()
                && current.adapter().equals(route.adapter())
                && current.baseUrl().equals(route.baseUrl());
    }

    private static boolean validSelection(Snapshot current, Selection selection) {
        return selection.primary()
                ? current.id().equals(selection.id()) && current.version() == selection.version()
                : current.pooled()
                        && current.secondary().id().equals(selection.id())
                        && current.secondary().version() == selection.version();
    }

    private static boolean lock(Connection c, String id) throws SQLException {
        try (var s = c.prepareStatement("SELECT id FROM clever_llm_provider WHERE id=? FOR UPDATE")) {
            s.setString(1, id);
            try (var rows = s.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void saveLimit(
            Connection c, String providerId, Selection selection, long expires, long last, long count, String reason)
            throws SQLException {
        try (var update = c.prepareStatement(
                """
                UPDATE clever_llm_provider_account_limit SET version=?,cooldown_until_ms=?,last_rate_limit_at_ms=?,
                  rate_limit_count=?,last_reason=? WHERE provider_id=? AND account_id=?
                """)) {
            bindLimit(update, providerId, selection, expires, last, count, reason);
            if (update.executeUpdate() == 1) return;
        }
        try (var insert = c.prepareStatement(
                """
                INSERT INTO clever_llm_provider_account_limit
                  (version,cooldown_until_ms,last_rate_limit_at_ms,rate_limit_count,last_reason,provider_id,account_id)
                VALUES (?,?,?,?,?,?,?)
                """)) {
            bindLimit(insert, providerId, selection, expires, last, count, reason);
            insert.executeUpdate();
        }
    }

    private static void bindLimit(
            PreparedStatement s,
            String providerId,
            Selection selection,
            long expires,
            long last,
            long count,
            String reason)
            throws SQLException {
        s.setLong(1, selection.version());
        s.setLong(2, expires);
        s.setLong(3, last);
        s.setLong(4, count);
        s.setString(5, reason);
        s.setString(6, providerId);
        s.setString(7, selection.id());
    }

    private static long remaining(Limit limit, long now) {
        return limit == null ? 0 : Math.max(0, limit.expires() - now);
    }

    private static Long until(Limit limit) {
        return limit == null ? null : limit.expires();
    }

    private static Long last(Limit limit) {
        return limit == null ? null : limit.at();
    }

    private static long count(Limit limit) {
        return limit == null ? 0 : limit.count();
    }

    private static String reason(Limit limit) {
        return limit == null ? null : limit.reason();
    }

    private record Limit(long expires, long at, long count, String reason) {}

    private record Usage(long attempts, BigDecimal input, BigDecimal output) {
        private static final Usage EMPTY = new Usage(0, null, null);
    }

    private record Secondary(
            String id,
            long version,
            boolean enabled,
            String secret,
            String adapter,
            String baseUrl,
            Map<String, String> tags) {}

    private record Snapshot(
            String id,
            String team,
            long version,
            String adapter,
            String baseUrl,
            boolean enabled,
            String primarySecret,
            Secondary secondary,
            Limit primaryLimit,
            Limit secondaryLimit,
            long now,
            Map<String, String> primaryTags) {
        boolean platform() {
            return LlmRegistry.PLATFORM.equals(team);
        }

        boolean pooled() {
            return secondary != null && secondary.enabled() && secondary.secret() != null && !needsRotation();
        }

        boolean needsRotation() {
            return secondary != null
                    && secondary.secret() != null
                    && (!adapter.equals(secondary.adapter()) || !baseUrl.equals(secondary.baseUrl()));
        }
    }
}
