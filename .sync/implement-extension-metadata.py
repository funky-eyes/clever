from pathlib import Path

ROOT = Path('.')


def require_replace(path: str, old: str, new: str, count: int = 1) -> None:
    target = ROOT / path
    text = target.read_text(encoding='utf-8')
    if text.count(old) < count:
        raise SystemExit(f'missing replacement anchor in {path}: {old[:80]!r}')
    target.write_text(text.replace(old, new, count), encoding='utf-8')


def write(path: str, content: str) -> None:
    target = ROOT / path
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_text(content, encoding='utf-8')


write('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolRecord.java', '''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

/** Locally authored REST-backed tool configuration. Secrets are plaintext only in memory and encrypted by the store. */
public record LocalToolRecord(
        String id,
        String name,
        String displayName,
        String url,
        String requestType,
        String description,
        JsonNode headers,
        JsonNode inputSchema,
        JsonNode outputSchema,
        JsonNode annotations,
        JsonNode extensionMetadata,
        String jsonPathFilter,
        JsonNode tags,
        String authType,
        JsonNode authConfig,
        Integer rateLimit,
        Long timeoutMs,
        String baseUrl,
        String pathTemplate,
        JsonNode queryMapping,
        JsonNode headerMapping,
        JsonNode cookieMapping,
        String bodyMode,
        String bodyArgument,
        String bodyContentType,
        boolean exposePassthrough,
        JsonNode allowlist,
        JsonNode pluginChainPre,
        JsonNode pluginChainPost,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {

    /** Compatibility constructor for callers created before extension metadata support. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, String baseUrl, String pathTemplate, JsonNode queryMapping, JsonNode headerMapping,
            JsonNode cookieMapping, String bodyMode, String bodyArgument, String bodyContentType,
            boolean exposePassthrough, JsonNode allowlist, JsonNode pluginChainPre, JsonNode pluginChainPost,
            boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,
                bodyMode, bodyArgument, bodyContentType, exposePassthrough, allowlist, pluginChainPre, pluginChainPost,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }

    /** Compatibility constructor for callers created before OpenAPI request-body/cookie mapping support. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, String baseUrl, String pathTemplate, JsonNode queryMapping, JsonNode headerMapping,
            boolean exposePassthrough, JsonNode allowlist, JsonNode pluginChainPre, JsonNode pluginChainPost,
            boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                baseUrl, pathTemplate, queryMapping, headerMapping,
                null, null, null, null,
                exposePassthrough, allowlist, pluginChainPre, pluginChainPost,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }

    /** Compatibility constructor for pre-passthrough callers and persisted imports. */
    public LocalToolRecord(
            String id, String name, String displayName, String url, String requestType, String description,
            JsonNode headers, JsonNode inputSchema, JsonNode outputSchema, JsonNode annotations,
            String jsonPathFilter, JsonNode tags, String authType, JsonNode authConfig, Integer rateLimit,
            Long timeoutMs, boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, name, displayName, url, requestType, description, headers, inputSchema, outputSchema, annotations,
                null, jsonPathFilter, tags, authType, authConfig, rateLimit, timeoutMs,
                null, null, null, null, null, null, null, null,
                true, null, null, null,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }
}
''')

write('core/src/main/java/icu/funkye/clever/localcatalog/LocalResourceRecord.java', '''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import icu.funkye.clever.registry.Visibility;

/** Locally authored MCP resource. */
public record LocalResourceRecord(
        String id,
        String uri,
        String name,
        String description,
        String mimeType,
        String content,
        JsonNode extensionMetadata,
        JsonNode tags,
        boolean enabled,
        Visibility visibility,
        String teamId,
        String ownerId,
        long createdAt,
        long updatedAt,
        long version) {

    /** Compatibility constructor for callers created before extension metadata support. */
    public LocalResourceRecord(
            String id, String uri, String name, String description, String mimeType, String content,
            JsonNode tags, boolean enabled, Visibility visibility, String teamId, String ownerId,
            long createdAt, long updatedAt, long version) {
        this(id, uri, name, description, mimeType, content, null, tags,
                enabled, visibility, teamId, ownerId, createdAt, updatedAt, version);
    }
}
''')

module = 'core/src/main/java/icu/funkye/clever/persistence/LocalCatalogJdbcModule.java'
require_replace(module,
'''                new JdbcMigration(2, "ContextForge REST passthrough fields", LocalCatalogJdbcModule::addRestPassthroughFields),
                new JdbcMigration(3, "OpenAPI REST request mapping fields", LocalCatalogJdbcModule::addOpenApiRequestFields));''',
'''                new JdbcMigration(2, "ContextForge REST passthrough fields", LocalCatalogJdbcModule::addRestPassthroughFields),
                new JdbcMigration(3, "OpenAPI REST request mapping fields", LocalCatalogJdbcModule::addOpenApiRequestFields),
                new JdbcMigration(4, "extension metadata for MCP Apps and protocol extensions",
                        LocalCatalogJdbcModule::addExtensionMetadataFields));''')
require_replace(module,
'''    private static void addOpenApiRequestFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "cookie_mapping_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "body_mode", "VARCHAR(32)");
        addColumnIfMissing(connection, "clever_local_tool", "body_argument", "VARCHAR(255)");
        addColumnIfMissing(connection, "clever_local_tool", "body_content_type", "VARCHAR(255)");
    }
''',
'''    private static void addOpenApiRequestFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "cookie_mapping_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_tool", "body_mode", "VARCHAR(32)");
        addColumnIfMissing(connection, "clever_local_tool", "body_argument", "VARCHAR(255)");
        addColumnIfMissing(connection, "clever_local_tool", "body_content_type", "VARCHAR(255)");
    }

    private static void addExtensionMetadataFields(Connection connection) throws java.sql.SQLException {
        addColumnIfMissing(connection, "clever_local_tool", "extension_metadata_json", "TEXT");
        addColumnIfMissing(connection, "clever_local_resource", "extension_metadata_json", "TEXT");
    }
''')

store = 'core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLocalCatalogStore.java'
require_replace(store,
'             annotations_json,jsonpath_filter,tags_json,auth_type,auth_config_enc,rate_limit,timeout_ms,',
'             annotations_json,extension_metadata_json,jsonpath_filter,tags_json,auth_type,auth_config_enc,rate_limit,timeout_ms,')
require_replace(store,
'            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)',
'            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)')
require_replace(store,
'            output_schema=?,annotations_json=?,jsonpath_filter=?,tags_json=?,auth_type=?,auth_config_enc=?,',
'            output_schema=?,annotations_json=?,extension_metadata_json=?,jsonpath_filter=?,tags_json=?,auth_type=?,auth_config_enc=?,')
require_replace(store,
'        ps.setString(i++, json(tool.annotations())); ps.setString(i++, tool.jsonPathFilter());',
'        ps.setString(i++, json(tool.annotations())); ps.setString(i++, json(tool.extensionMetadata()));\n        ps.setString(i++, tool.jsonPathFilter());')
require_replace(store,
'                parseJson(rs.getString("output_schema")), parseJson(rs.getString("annotations_json")),\n                rs.getString("jsonpath_filter")',
'                parseJson(rs.getString("output_schema")), parseJson(rs.getString("annotations_json")),\n                parseJson(rs.getString("extension_metadata_json")), rs.getString("jsonpath_filter")')
require_replace(store,
'''                (id,uri,uri_hash,name,description,mime_type,content,tags_json,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)''',
'''                (id,uri,uri_hash,name,description,mime_type,content,extension_metadata_json,tags_json,enabled,visibility,team_id,owner_id,
                 created_at,updated_at,version) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)''')
require_replace(store,
'''                UPDATE clever_local_resource SET uri=?,uri_hash=?,name=?,description=?,mime_type=?,content=?,tags_json=?,
                enabled=?,visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?''',
'''                UPDATE clever_local_resource SET uri=?,uri_hash=?,name=?,description=?,mime_type=?,content=?,extension_metadata_json=?,tags_json=?,
                enabled=?,visibility=?,team_id=?,owner_id=?,updated_at=?,version=version+1 WHERE id=? AND version=?''')
require_replace(store,
'            ps.setString(i++, resource.content()); ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags())); ps.setBoolean(i++, resource.enabled());',
'            ps.setString(i++, resource.content()); ps.setString(i++, json(resource.extensionMetadata()));\n            ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags())); ps.setBoolean(i++, resource.enabled());')
require_replace(store,
'        ps.setString(i++, resource.content()); ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags())); ps.setBoolean(i++, resource.enabled());',
'        ps.setString(i++, resource.content()); ps.setString(i++, json(resource.extensionMetadata()));\n        ps.setString(i++, resource.tags() == null ? "[]" : json(resource.tags())); ps.setBoolean(i++, resource.enabled());')
require_replace(store,
'                rs.getString("description"), rs.getString("mime_type"), rs.getString("content"), parseJson(rs.getString("tags_json")),',
'                rs.getString("description"), rs.getString("mime_type"), rs.getString("content"),\n                parseJson(rs.getString("extension_metadata_json")), parseJson(rs.getString("tags_json")),')

# Extend the existing JDBC store regression test with explicit tool/resource extension metadata round-trips.
test = 'core/src/test/java/icu/funkye/clever/persistence/JdbcLocalCatalogStoreTest.java'
require_replace(test,
'''        var auth = JSON.createObjectNode().put("token", "secret-token");
        long now = 10L;''',
'''        var auth = JSON.createObjectNode().put("token", "secret-token");
        var toolExtensions = JSON.createObjectNode();
        toolExtensions.putObject("io.modelcontextprotocol/ui")
                .putArray("audience").add("app");
        long now = 10L;''')
require_replace(test,
'''                "POST", "local", headers, JSON.createObjectNode().put("type", "object"), null, null, null,
                JSON.createArrayNode(), "bearer", auth, null, 5_000L,''',
'''                "POST", "local", headers, JSON.createObjectNode().put("type", "object"), null, null, toolExtensions, null,
                JSON.createArrayNode(), "bearer", auth, null, 5_000L,''')
require_replace(test,
'''        assertThat(loaded.exposePassthrough()).isTrue();''',
'''        assertThat(loaded.exposePassthrough()).isTrue();
        assertThat(loaded.extensionMetadata().at("/io.modelcontextprotocol~1ui/audience/0").asText()).isEqualTo("app");''')
require_replace(test,
'''                upper.description(), upper.headers(), upper.inputSchema(), upper.outputSchema(), upper.annotations(),
                upper.jsonPathFilter(), upper.tags(),''',
'''                upper.description(), upper.headers(), upper.inputSchema(), upper.outputSchema(), upper.annotations(),
                upper.extensionMetadata(), upper.jsonPathFilter(), upper.tags(),''')
require_replace(test,
'''        LocalResourceRecord resource = new LocalResourceRecord("r1", longUri, "Long", null, "text/plain", "hello",
                JSON.createArrayNode(), true, Visibility.PRIVATE, null, "u1", now, now, 0L);''',
'''        var resourceExtensions = JSON.createObjectNode();
        resourceExtensions.putObject("io.modelcontextprotocol/ui")
                .putObject("csp").putArray("resourceDomains").add("https://cdn.example.test");
        LocalResourceRecord resource = new LocalResourceRecord("r1", longUri, "Long", null, "text/plain", "hello",
                resourceExtensions, JSON.createArrayNode(), true, Visibility.PRIVATE, null, "u1", now, now, 0L);''')
require_replace(test,
'''        assertThat(store.findResourceByUri(longUri)).get().extracting(LocalResourceRecord::id).isEqualTo("r1");''',
'''        assertThat(store.findResourceByUri(longUri)).get().extracting(LocalResourceRecord::id).isEqualTo("r1");
        assertThat(store.getResource("r1").orElseThrow().extensionMetadata()
                .at("/io.modelcontextprotocol~1ui/csp/resourceDomains/0").asText())
                .isEqualTo("https://cdn.example.test");''')
require_replace(test,
'''            assertThat(rs.getInt(1)).isEqualTo(3);''',
'''            assertThat(rs.getInt(1)).isEqualTo(4);''')
