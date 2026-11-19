package icu.funkye.clever.persistence;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/** Resolves the actual JDBC engine and optionally verifies an operator-supplied dialect hint. */
public final class DatabaseDialectResolver {
    private DatabaseDialectResolver() {}

    public static DatabaseDialect resolve(Connection connection, String configuredDialect) throws SQLException {
        DatabaseMetaData metadata = connection.getMetaData();
        List<DatabaseDialectProvider> providers = providers();
        DatabaseDialect detected = detect(metadata.getDatabaseProductName(), metadata.getURL(), providers);
        String configured =
                configuredDialect == null ? "auto" : configuredDialect.trim().toLowerCase(Locale.ROOT);
        if (configured.isBlank() || configured.equals("auto")) return detected;

        DatabaseDialect requested = resolveAlias(configured, providers);
        if (!requested.id().equals(detected.id())) {
            throw new SQLException("Configured database dialect '" + requested.id() + "' does not match JDBC product '"
                    + metadata.getDatabaseProductName() + "' (detected '" + detected.id() + "')");
        }
        return detected;
    }

    static DatabaseDialect detect(String productName, String jdbcUrl) throws SQLException {
        return detect(productName, jdbcUrl, providers());
    }

    private static DatabaseDialect detect(String productName, String jdbcUrl, List<DatabaseDialectProvider> providers)
            throws SQLException {
        DatabaseDialect match = null;
        for (DatabaseDialectProvider provider : providers) {
            if (!provider.matches(productName, jdbcUrl)) continue;
            if (match != null && !match.id().equals(provider.dialect().id())) {
                throw new SQLException(
                        "Ambiguous JDBC database dialect for product '" + productName + "', url=" + jdbcUrl + ": "
                                + match.id() + " and " + provider.dialect().id());
            }
            match = provider.dialect();
        }
        if (match != null) return match;
        throw new SQLException("Unsupported JDBC database product: " + productName + ", url=" + jdbcUrl
                + ". Install a DatabaseDialectProvider or use a supported PostgreSQL/MySQL/H2 driver");
    }

    private static DatabaseDialect resolveAlias(String alias, List<DatabaseDialectProvider> providers) {
        for (DatabaseDialectProvider provider : providers) {
            if (provider.aliases().contains(alias)) return provider.dialect();
        }
        throw new IllegalArgumentException(
                "Unsupported CLEVER_DB_DIALECT: " + alias + ". Available dialect aliases: " + aliases(providers));
    }

    static List<DatabaseDialectProvider> providers() {
        ArrayList<DatabaseDialectProvider> candidates = new ArrayList<>();
        for (StandardDatabaseDialectProvider provider : StandardDatabaseDialectProvider.values())
            candidates.add(provider);
        ServiceLoader.load(DatabaseDialectProvider.class).forEach(candidates::add);
        return normalizeProviders(candidates);
    }

    /** Validates provider IDs and aliases and returns providers in deterministic first-registration order. */
    static List<DatabaseDialectProvider> normalizeProviders(Iterable<DatabaseDialectProvider> candidates) {
        LinkedHashMap<String, DatabaseDialectProvider> byId = new LinkedHashMap<>();
        LinkedHashMap<String, String> aliasOwners = new LinkedHashMap<>();
        for (DatabaseDialectProvider provider : candidates) register(byId, aliasOwners, provider);
        return List.copyOf(byId.values());
    }

    private static void register(
            Map<String, DatabaseDialectProvider> byId,
            Map<String, String> aliasOwners,
            DatabaseDialectProvider provider) {
        if (provider == null || provider.dialect() == null) {
            throw new IllegalStateException("DatabaseDialectProvider and dialect must be non-null");
        }
        String id = normalize(provider.dialect().id());
        if (id.isBlank()) throw new IllegalStateException("DatabaseDialectProvider returned a blank dialect id");

        DatabaseDialectProvider previous = byId.putIfAbsent(id, provider);
        if (previous != null && previous.getClass() != provider.getClass()) {
            throw new IllegalStateException("Duplicate JDBC dialect provider id '" + id + "': "
                    + previous.getClass().getName() + " and "
                    + provider.getClass().getName());
        }
        // A duplicate instance of the same provider class contributes no new capability.
        if (previous != null) return;

        if (provider.aliases() == null || provider.aliases().isEmpty()) {
            throw new IllegalStateException("Database dialect provider '" + id + "' must expose at least one alias");
        }
        for (String aliasValue : provider.aliases()) {
            String alias = normalize(aliasValue);
            if (alias.isBlank() || !alias.equals(aliasValue)) {
                throw new IllegalStateException(
                        "Database dialect aliases must be non-blank normalized lower-case values: " + aliasValue);
            }
            String owner = aliasOwners.putIfAbsent(alias, id);
            if (owner != null && !owner.equals(id)) {
                throw new IllegalStateException("Duplicate JDBC dialect alias '" + alias + "' is owned by both '"
                        + owner + "' and '" + id + "'");
            }
        }
    }

    private static String normalize(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static String aliases(List<DatabaseDialectProvider> providers) {
        ArrayList<String> result = new ArrayList<>();
        for (DatabaseDialectProvider provider : providers) result.addAll(provider.aliases());
        result.sort(String::compareTo);
        return String.join(", ", result);
    }
}
