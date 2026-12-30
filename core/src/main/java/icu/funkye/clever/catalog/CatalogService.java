package icu.funkye.clever.catalog;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/** Local YAML catalog loader with process-local mtime/size caching; deliberately no Redis. */
public final class CatalogService {
    private final ReentrantLock lock = new ReentrantLock();

    private static final long MAX_CATALOG_BYTES = 4L * 1024 * 1024;
    private static final ObjectMapper YAML = new tools.jackson.dataformat.yaml.YAMLMapper();
    private final Path path;
    private volatile Cache cache;

    public CatalogService(Path path) {
        this.path = path.toAbsolutePath().normalize();
    }

    public CatalogSnapshot snapshot() throws IOException {
        if (!Files.exists(path)) return CatalogSnapshot.empty();
        BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class);
        if (!attrs.isRegularFile()) throw new IOException("Catalog path is not a regular file: " + path);
        if (attrs.size() > MAX_CATALOG_BYTES) throw new IOException("Catalog exceeds " + MAX_CATALOG_BYTES + " bytes");
        long modified = attrs.lastModifiedTime().toMillis();
        Cache current = cache;
        if (current != null && current.modified == modified && current.size == attrs.size()) return current.snapshot;
        lock.lock();
        try {
            current = cache;
            if (current != null && current.modified == modified && current.size == attrs.size())
                return current.snapshot;
            JsonNode root = YAML.readTree(path.toFile());
            CatalogSnapshot loaded = parse(root);
            cache = new Cache(modified, attrs.size(), loaded);
            return loaded;
        } finally {
            lock.unlock();
        }
    }

    public java.util.Optional<ObjectNode> findServer(String id) throws IOException {
        if (id == null || id.isBlank()) return java.util.Optional.empty();
        for (ObjectNode server : snapshot().servers()) {
            JsonNode value = server.get("id");
            if (value != null && value.isTextual() && id.equals(value.asText())) {
                return java.util.Optional.of(server.deepCopy());
            }
        }
        return java.util.Optional.empty();
    }

    private static CatalogSnapshot parse(JsonNode root) throws IOException {
        if (root == null || root.isNull()) return CatalogSnapshot.empty();
        if (!root.isObject()) throw new IOException("Catalog root must be an object");
        JsonNode values = root.path("catalog_servers");
        if (values.isMissingNode()) return CatalogSnapshot.empty();
        if (!values.isArray()) throw new IOException("catalog_servers must be an array");
        List<ObjectNode> servers = new ArrayList<>();
        for (JsonNode value : values) {
            if (!(value instanceof ObjectNode server)) throw new IOException("catalog_servers must contain objects");
            requireText(server, "id");
            requireText(server, "name");
            requireText(server, "url");
            ObjectNode copy = server.deepCopy();
            normalizeArray(copy, "tags");
            servers.add(copy);
        }
        return new CatalogSnapshot(List.copyOf(servers));
    }

    private static void normalizeArray(ObjectNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            node.set(field, node.arrayNode());
            return;
        }
        if (!(value instanceof ArrayNode array)) throw new IOException(field + " must be an array");
        for (JsonNode item : array) if (!item.isTextual()) throw new IOException(field + " must contain strings");
    }

    private static String requireText(ObjectNode node, String field) throws IOException {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IOException("Catalog server " + field + " must be a non-empty string");
        }
        return value.asText();
    }

    private record Cache(long modified, long size, CatalogSnapshot snapshot) {}

    public record CatalogSnapshot(List<ObjectNode> servers) {
        public CatalogSnapshot {
            servers = List.copyOf(servers);
        }

        public static CatalogSnapshot empty() {
            return new CatalogSnapshot(List.of());
        }
    }
}
