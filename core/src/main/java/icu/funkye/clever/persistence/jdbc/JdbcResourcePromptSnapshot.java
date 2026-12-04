package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.ResourceRecord;
import tools.jackson.databind.JsonNode;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;

/**
 * Resource/Prompt view loaded only inside a caller-owned consistent transaction.
 * Full lookup views reject noncanonical persisted hashes: SQL collation can match uppercase or padded values
 * that Java's exact map lookup would not. This conservative rejection is an intentional difference
 * from legacy reads and must be accepted and tested before production wiring. A list-only view
 * retains the original hashes for ordering and equality and prohibits all lookup methods.
 *
 * <p>This view is a storage snapshot, not an authorization boundary. Callers must check the current
 * request's identity, visibility and server associations. Returned collections are unmodifiable,
 * and records with mutable JSON are copied on every read.
 */
public final class JdbcResourcePromptSnapshot {
    private record Federated<T>(T value, String hash, boolean gatewayPresent, boolean gatewayEnabled) {}

    private record Local<T>(T value, String hash) {}

    private final List<Federated<ResourceRecord>> resources;
    private final List<Federated<PromptRecord>> prompts;
    private final List<Local<LocalResourceRecord>> localResources;
    private final List<Local<LocalPromptRecord>> localPrompts;
    private final Map<String, List<Federated<ResourceRecord>>> resourcesByHash;
    private final Map<String, List<Federated<PromptRecord>>> promptsByHash;
    private final Map<String, Local<LocalResourceRecord>> localResourcesByHash;
    private final Map<String, Local<LocalPromptRecord>> localPromptsByHash;
    private final Map<String, Federated<ResourceRecord>> resourcesById;
    private final Map<String, Federated<PromptRecord>> promptsById;
    private final Map<String, Local<LocalResourceRecord>> localResourcesById;
    private final Map<String, Local<LocalPromptRecord>> localPromptsById;
    private final boolean localCatalog;
    private final boolean lookupsAvailable;
    private final Map<String, Local<LocalPromptRecord>> localOnlyPrompts;
    private final Map<String, Local<LocalResourceRecord>> localOnlyResources;
    private final Map<String, Local<LocalPromptRecord>> canonicalLocalPrompts;
    private final Map<String, Local<LocalResourceRecord>> canonicalLocalResources;
    private final java.util.Set<String> federatedPromptHashes;
    private final java.util.Set<String> federatedResourceHashes;

    private JdbcResourcePromptSnapshot(
            List<Federated<ResourceRecord>> resources,
            List<Federated<PromptRecord>> prompts,
            List<Local<LocalResourceRecord>> localResources,
            List<Local<LocalPromptRecord>> localPrompts,
            List<String> resourceIdOrder,
            List<String> promptIdOrder,
            boolean localCatalog,
            boolean lookupsAvailable) {
        this.localCatalog = localCatalog;
        this.lookupsAvailable = lookupsAvailable;
        this.resources = List.copyOf(resources);
        this.prompts = List.copyOf(prompts);
        this.localResources = List.copyOf(localResources);
        this.localPrompts = List.copyOf(localPrompts);
        this.resourcesById = lookupsAvailable ? byId(resources, e -> e.value().id()) : Map.of();
        this.promptsById = lookupsAvailable ? byId(prompts, e -> e.value().id()) : Map.of();
        this.localResourcesById =
                lookupsAvailable ? byId(localResources, e -> e.value().id()) : Map.of();
        this.localPromptsById =
                lookupsAvailable ? byId(localPrompts, e -> e.value().id()) : Map.of();
        this.resourcesByHash = lookupsAvailable ? byHash(resourceIdOrder, resourcesById, Federated::hash) : Map.of();
        this.promptsByHash = lookupsAvailable ? byHash(promptIdOrder, promptsById, Federated::hash) : Map.of();
        this.localResourcesByHash = lookupsAvailable ? localByHash(localResources) : Map.of();
        this.localPromptsByHash = lookupsAvailable ? localByHash(localPrompts) : Map.of();
        // List snapshots must continue to accept historical noncanonical hashes. A
        // separate narrow lookup is safe only when there are no federated prompts
        // and every local hash is canonical and unique.
        this.canonicalLocalPrompts = !lookupsAvailable && localCatalog ? canonicalLocalEntries(localPrompts) : null;
        this.canonicalLocalResources = !lookupsAvailable && localCatalog ? canonicalLocalEntries(localResources) : null;
        this.localOnlyPrompts = prompts.isEmpty() ? canonicalLocalPrompts : null;
        this.localOnlyResources = resources.isEmpty() ? canonicalLocalResources : null;
        this.federatedPromptHashes = canonicalFederatedHashes(prompts);
        this.federatedResourceHashes = canonicalFederatedHashes(resources);
    }

    static JdbcResourcePromptSnapshot load(Connection connection, boolean localCatalog) throws Exception {
        return load(connection, localCatalog, true);
    }

    /** Lists retain database ordering without requiring hashes to be suitable for exact lookup. */
    static JdbcResourcePromptSnapshot loadLists(Connection connection, boolean localCatalog) throws Exception {
        return load(connection, localCatalog, false);
    }

    private static JdbcResourcePromptSnapshot load(
            Connection connection, boolean localCatalog, boolean lookupsAvailable) throws Exception {
        if (connection.getAutoCommit()) throw new IllegalArgumentException("Consistent transaction required");
        int minimum = "H2".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())
                ? Connection.TRANSACTION_SERIALIZABLE
                : Connection.TRANSACTION_REPEATABLE_READ;
        if (connection.getTransactionIsolation() < minimum)
            throw new IllegalArgumentException("Repeatable-read transaction required");
        var resources = new ArrayList<Federated<ResourceRecord>>();
        try (var s = connection.prepareStatement(
                        "SELECT r.*,g.id AS snapshot_gateway_id,g.enabled AS snapshot_gateway_enabled FROM clever_resource r LEFT JOIN clever_gateway g ON g.id=r.gateway_id ORDER BY r.uri,r.id");
                var rs = s.executeQuery()) {
            while (rs.next())
                resources.add(new Federated<>(
                        copy(JdbcRegistryStore.readResource(rs)),
                        storedHash(rs.getString("uri_hash"), lookupsAvailable),
                        rs.getString("snapshot_gateway_id") != null,
                        rs.getBoolean("snapshot_gateway_enabled")));
        }
        var prompts = new ArrayList<Federated<PromptRecord>>();
        try (var s = connection.prepareStatement(
                        "SELECT p.*,g.id AS snapshot_gateway_id,g.enabled AS snapshot_gateway_enabled FROM clever_prompt p LEFT JOIN clever_gateway g ON g.id=p.gateway_id ORDER BY p.name,p.id");
                var rs = s.executeQuery()) {
            while (rs.next())
                prompts.add(new Federated<>(
                        copy(JdbcRegistryStore.readPrompt(rs)),
                        storedHash(rs.getString("name_hash"), lookupsAvailable),
                        rs.getString("snapshot_gateway_id") != null,
                        rs.getBoolean("snapshot_gateway_enabled")));
        }
        var localResources = new ArrayList<Local<LocalResourceRecord>>();
        var localPrompts = new ArrayList<Local<LocalPromptRecord>>();
        if (localCatalog) {
            try (var s = connection.prepareStatement("SELECT * FROM clever_local_resource ORDER BY uri_hash,id");
                    var rs = s.executeQuery()) {
                while (rs.next())
                    localResources.add(new Local<>(
                            copy(JdbcLocalCatalogStore.readResource(rs)),
                            storedHash(rs.getString("uri_hash"), lookupsAvailable)));
            }
            try (var s = connection.prepareStatement("SELECT * FROM clever_local_prompt ORDER BY name,id");
                    var rs = s.executeQuery()) {
                while (rs.next())
                    localPrompts.add(new Local<>(
                            copy(JdbcLocalCatalogStore.readPrompt(rs)),
                            storedHash(rs.getString("name_hash"), lookupsAvailable)));
            }
        }
        return new JdbcResourcePromptSnapshot(
                resources,
                prompts,
                localResources,
                localPrompts,
                lookupsAvailable ? ids(connection, "SELECT id FROM clever_resource ORDER BY id") : List.of(),
                lookupsAvailable ? ids(connection, "SELECT id FROM clever_prompt ORDER BY id") : List.of(),
                localCatalog,
                lookupsAvailable);
    }

    public List<ResourceRecord> listResources(boolean includeInactive) {
        return resources.stream()
                .filter(e -> e.gatewayPresent()
                        && (includeInactive || (e.gatewayEnabled() && e.value().enabled())))
                .map(Federated::value)
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    public List<PromptRecord> listPrompts(boolean includeInactive) {
        return prompts.stream()
                .filter(e -> e.gatewayPresent()
                        && (includeInactive || (e.gatewayEnabled() && e.value().enabled())))
                .map(Federated::value)
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    public Optional<ResourceRecord> getResource(String id) {
        requireLookups();
        return Optional.ofNullable(resourcesById.get(id)).map(Federated::value).map(JdbcResourcePromptSnapshot::copy);
    }

    public Optional<PromptRecord> getPrompt(String id) {
        requireLookups();
        return Optional.ofNullable(promptsById.get(id)).map(Federated::value).map(JdbcResourcePromptSnapshot::copy);
    }

    public List<ResourceRecord> findResourcesByUri(String uri, boolean includeInactive) {
        requireLookups();
        return resourcesByHash.getOrDefault(StableKeyHash.sha256(uri), List.of()).stream()
                .filter(e -> e.value().uri().equals(uri))
                .filter(e -> includeInactive
                        || (e.gatewayPresent()
                                && e.gatewayEnabled()
                                && e.value().enabled()))
                .map(Federated::value)
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    public List<PromptRecord> findPromptsByName(String name) {
        requireLookups();
        return promptsByHash.getOrDefault(StableKeyHash.sha256(name), List.of()).stream()
                .filter(e -> e.gatewayPresent()
                        && e.gatewayEnabled()
                        && e.value().enabled()
                        && e.value().name().equals(name))
                .map(Federated::value)
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    /** Whether this list generation proves a local-only prompt lookup is SQL-compatible. */
    public boolean supportsLocalOnlyPromptGet() {
        return localOnlyPrompts != null;
    }

    /** A mixed catalog is eligible only when no federated hash can match the validated name. */
    public boolean supportsLocalOnlyPromptGet(String name) {
        if (supportsLocalOnlyPromptGet()) return true;
        var entries = canonicalLocalPrompts;
        if (entries == null || federatedPromptHashes == null || name == null) return false;
        String key = StableKeyHash.sha256(name);
        var local = entries.get(key);
        return local != null && local.value().name().equals(name) && !federatedPromptHashes.contains(key);
    }

    /** Restricted local-only lookup; the normal list snapshot lookup contract remains unchanged. */
    public Optional<LocalPromptRecord> findLocalOnlyPromptByName(String name) {
        if (!supportsLocalOnlyPromptGet(name)) throw new IllegalStateException("Local-only Prompt lookup unavailable");
        var entries = canonicalLocalPrompts;
        return Optional.ofNullable(entries.get(StableKeyHash.sha256(name)))
                .map(Local::value)
                .filter(value -> value.name().equals(name))
                .map(JdbcResourcePromptSnapshot::copy);
    }

    /** Whether this list generation proves a local-only Resource lookup is SQL-compatible. */
    public boolean supportsLocalOnlyResourceRead() {
        return localOnlyResources != null;
    }

    /** A mixed catalog is eligible only when no federated hash can match the validated URI. */
    public boolean supportsLocalOnlyResourceRead(String uri) {
        if (supportsLocalOnlyResourceRead()) return true;
        var entries = canonicalLocalResources;
        if (entries == null || federatedResourceHashes == null || uri == null) return false;
        String key = StableKeyHash.sha256(uri);
        var local = entries.get(key);
        return local != null && local.value().uri().equals(uri) && !federatedResourceHashes.contains(key);
    }

    /** Restricted local-only lookup; ordinary list snapshot lookups remain unavailable. */
    public Optional<LocalResourceRecord> findLocalOnlyResourceByUri(String uri) {
        if (!supportsLocalOnlyResourceRead(uri))
            throw new IllegalStateException("Local-only Resource lookup unavailable");
        var entries = canonicalLocalResources;
        return Optional.ofNullable(entries.get(StableKeyHash.sha256(uri)))
                .map(Local::value)
                .filter(value -> value.uri().equals(uri))
                .map(JdbcResourcePromptSnapshot::copy);
    }

    public List<LocalResourceRecord> listLocalResources(boolean includeInactive) {
        requireLocalCatalog();
        return localResources.stream()
                .map(Local::value)
                .filter(e -> includeInactive || e.enabled())
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    public List<LocalPromptRecord> listLocalPrompts(boolean includeInactive) {
        requireLocalCatalog();
        return localPrompts.stream()
                .map(Local::value)
                .filter(e -> includeInactive || e.enabled())
                .map(JdbcResourcePromptSnapshot::copy)
                .toList();
    }

    public Optional<LocalResourceRecord> findLocalResourceByUri(String uri) {
        requireLookups();
        requireLocalCatalog();
        return Optional.ofNullable(localResourcesByHash.get(StableKeyHash.sha256(uri)))
                .map(Local::value)
                .filter(e -> e.uri().equals(uri))
                .map(JdbcResourcePromptSnapshot::copy);
    }

    public Optional<LocalResourceRecord> getLocalResource(String id) {
        requireLookups();
        requireLocalCatalog();
        return Optional.ofNullable(localResourcesById.get(id)).map(Local::value).map(JdbcResourcePromptSnapshot::copy);
    }

    public Optional<LocalPromptRecord> findLocalPromptByName(String name) {
        requireLookups();
        requireLocalCatalog();
        return Optional.ofNullable(localPromptsByHash.get(StableKeyHash.sha256(name)))
                .map(Local::value)
                .filter(e -> e.name().equals(name))
                .map(JdbcResourcePromptSnapshot::copy);
    }

    public Optional<LocalPromptRecord> getLocalPrompt(String id) {
        requireLookups();
        requireLocalCatalog();
        return Optional.ofNullable(localPromptsById.get(id)).map(Local::value).map(JdbcResourcePromptSnapshot::copy);
    }

    /** Whether the verified storage domain included a supported local-catalog store. */
    public boolean hasLocalCatalog() {
        return localCatalog;
    }

    /** Exact, bounded comparison; never invoke record equality on a populated JSON field. */
    boolean sameData(JdbcResourcePromptSnapshot other) {
        if (other == null
                || localCatalog != other.localCatalog
                || lookupsAvailable != other.lookupsAvailable
                || resources.size() != other.resources.size()
                || prompts.size() != other.prompts.size()
                || localResources.size() != other.localResources.size()
                || localPrompts.size() != other.localPrompts.size()) return false;
        for (int i = 0; i < resources.size(); i++) {
            var a = resources.get(i);
            var b = other.resources.get(i);
            if (!sameEnvelope(a, b) || !resourceSame(a.value(), b.value())) return false;
        }
        for (int i = 0; i < prompts.size(); i++) {
            var a = prompts.get(i);
            var b = other.prompts.get(i);
            if (!sameEnvelope(a, b) || !promptSame(a.value(), b.value())) return false;
        }
        for (int i = 0; i < localResources.size(); i++) {
            var a = localResources.get(i);
            var b = other.localResources.get(i);
            if (!Objects.equals(a.hash(), b.hash()) || !localResourceSame(a.value(), b.value())) return false;
        }
        for (int i = 0; i < localPrompts.size(); i++) {
            var a = localPrompts.get(i);
            var b = other.localPrompts.get(i);
            if (!Objects.equals(a.hash(), b.hash()) || !localPromptSame(a.value(), b.value())) return false;
        }
        return sameIdOrder(
                        resourcesByHash, other.resourcesByHash, e -> e.value().id())
                && sameIdOrder(
                        promptsByHash, other.promptsByHash, e -> e.value().id());
    }

    private static boolean sameEnvelope(Federated<?> a, Federated<?> b) {
        return Objects.equals(a.hash(), b.hash())
                && a.gatewayPresent() == b.gatewayPresent()
                && a.gatewayEnabled() == b.gatewayEnabled();
    }

    private static <T> boolean sameIdOrder(Map<String, List<T>> a, Map<String, List<T>> b, Function<T, String> id) {
        if (!a.keySet().equals(b.keySet())) return false;
        for (String key : a.keySet()) {
            var left = a.get(key);
            var right = b.get(key);
            if (left.size() != right.size()) return false;
            for (int i = 0; i < left.size(); i++)
                if (!Objects.equals(id.apply(left.get(i)), id.apply(right.get(i)))) return false;
        }
        return true;
    }

    private static boolean resourceSame(ResourceRecord a, ResourceRecord b) {
        return scalar(a).equals(scalar(b))
                && ExactSnapshotJson.same(a.meta(), b.meta())
                && ExactSnapshotJson.same(a.descriptor(), b.descriptor());
    }

    private static boolean promptSame(PromptRecord a, PromptRecord b) {
        return scalar(a).equals(scalar(b))
                && ExactSnapshotJson.same(a.arguments(), b.arguments())
                && ExactSnapshotJson.same(a.meta(), b.meta())
                && ExactSnapshotJson.same(a.descriptor(), b.descriptor());
    }

    private static boolean localResourceSame(LocalResourceRecord a, LocalResourceRecord b) {
        return scalar(a).equals(scalar(b))
                && ExactSnapshotJson.same(a.extensionMetadata(), b.extensionMetadata())
                && ExactSnapshotJson.same(a.tags(), b.tags());
    }

    private static boolean localPromptSame(LocalPromptRecord a, LocalPromptRecord b) {
        return scalar(a).equals(scalar(b))
                && ExactSnapshotJson.same(a.arguments(), b.arguments())
                && ExactSnapshotJson.same(a.tags(), b.tags());
    }

    private static ResourceRecord scalar(ResourceRecord r) {
        return new ResourceRecord(
                r.id(),
                r.gatewayId(),
                r.uri(),
                r.name(),
                r.description(),
                r.mimeType(),
                null,
                null,
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static PromptRecord scalar(PromptRecord r) {
        return new PromptRecord(
                r.id(),
                r.gatewayId(),
                r.name(),
                r.description(),
                null,
                null,
                null,
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static LocalResourceRecord scalar(LocalResourceRecord r) {
        return new LocalResourceRecord(
                r.id(),
                r.uri(),
                r.name(),
                r.description(),
                r.mimeType(),
                r.content(),
                null,
                null,
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static LocalPromptRecord scalar(LocalPromptRecord r) {
        return new LocalPromptRecord(
                r.id(),
                r.name(),
                r.displayName(),
                r.description(),
                r.template(),
                null,
                null,
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static List<String> ids(Connection c, String sql) throws Exception {
        var ids = new ArrayList<String>();
        try (var s = c.prepareStatement(sql);
                var rs = s.executeQuery()) {
            while (rs.next()) ids.add(rs.getString(1));
        }
        return List.copyOf(ids);
    }

    private static String hash(String value) {
        if (value == null || value.length() != 64) throw new IllegalStateException("Noncanonical catalog hash");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')))
                throw new IllegalStateException("Noncanonical catalog hash");
        }
        return value;
    }

    private static String storedHash(String value, boolean lookupsAvailable) {
        return lookupsAvailable ? hash(value) : value;
    }

    private void requireLookups() {
        if (!lookupsAvailable) throw new IllegalStateException("Resource/Prompt snapshot lookup unavailable");
    }

    private void requireLocalCatalog() {
        if (!localCatalog) throw new IllegalStateException("Local catalog snapshot unavailable");
    }

    private static <T> Map<String, T> byId(List<T> entries, Function<T, String> id) {
        var result = new LinkedHashMap<String, T>();
        for (T entry : entries) result.put(id.apply(entry), entry);
        return Map.copyOf(result);
    }

    private static <T> Map<String, List<T>> byHash(List<String> ids, Map<String, T> entries, Function<T, String> hash) {
        var result = new LinkedHashMap<String, List<T>>();
        for (String id : ids) {
            T entry = Objects.requireNonNull(entries.get(id), "inconsistent snapshot id");
            result.computeIfAbsent(hash.apply(entry), ignored -> new ArrayList<>())
                    .add(entry);
        }
        result.replaceAll((key, value) -> List.copyOf(value));
        return Map.copyOf(result);
    }

    private static <T> Map<String, Local<T>> localByHash(List<Local<T>> entries) {
        var result = new LinkedHashMap<String, Local<T>>();
        for (Local<T> entry : entries) {
            if (result.putIfAbsent(entry.hash(), entry) != null)
                throw new IllegalStateException("Ambiguous local catalog hash");
        }
        return Map.copyOf(result);
    }

    private static <T> Map<String, Local<T>> canonicalLocalEntries(List<Local<T>> entries) {
        var result = new LinkedHashMap<String, Local<T>>();
        for (var entry : entries) {
            String value = entry.hash();
            if (value == null || value.length() != 64) return null;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
            }
            if (result.putIfAbsent(value, entry) != null) return null;
        }
        return Map.copyOf(result);
    }

    private static <T> java.util.Set<String> canonicalFederatedHashes(List<Federated<T>> entries) {
        var result = new java.util.HashSet<String>();
        for (var entry : entries) {
            String value = entry.hash();
            if (value == null || value.length() != 64) return null;
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return null;
            }
            result.add(value);
        }
        return java.util.Set.copyOf(result);
    }

    private static JsonNode copy(JsonNode node) {
        return node == null ? null : node.deepCopy();
    }

    private static ResourceRecord copy(ResourceRecord r) {
        return new ResourceRecord(
                r.id(),
                r.gatewayId(),
                r.uri(),
                r.name(),
                r.description(),
                r.mimeType(),
                copy(r.meta()),
                copy(r.descriptor()),
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static PromptRecord copy(PromptRecord r) {
        return new PromptRecord(
                r.id(),
                r.gatewayId(),
                r.name(),
                r.description(),
                copy(r.arguments()),
                copy(r.meta()),
                copy(r.descriptor()),
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static LocalResourceRecord copy(LocalResourceRecord r) {
        return new LocalResourceRecord(
                r.id(),
                r.uri(),
                r.name(),
                r.description(),
                r.mimeType(),
                r.content(),
                copy(r.extensionMetadata()),
                copy(r.tags()),
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }

    private static LocalPromptRecord copy(LocalPromptRecord r) {
        return new LocalPromptRecord(
                r.id(),
                r.name(),
                r.displayName(),
                r.description(),
                r.template(),
                copy(r.arguments()),
                copy(r.tags()),
                r.enabled(),
                r.visibility(),
                r.teamId(),
                r.ownerId(),
                r.createdAt(),
                r.updatedAt(),
                r.version());
    }
}
