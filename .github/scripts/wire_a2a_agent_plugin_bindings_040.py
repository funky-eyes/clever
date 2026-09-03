from pathlib import Path


def write(path, content):
    p = Path(path)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content)


def replace_once(path, old, new):
    p = Path(path)
    text = p.read_text()
    if text.count(old) != 1:
        raise SystemExit(f"anchor changed in {path}: {old[:160]!r}")
    p.write_text(text.replace(old, new, 1))


write("core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingStore.java", r'''package icu.funkye.clever.plugins;

import java.util.List;
import java.util.Optional;

/** Durable per-team/per-A2A-agent plugin policy bindings resolved on every invocation. */
public interface A2AAgentPluginBindingStore {
    record Binding(
            String id,
            String teamId,
            String agentName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String onError,
            String bindingReferenceId,
            long createdAt,
            String createdBy,
            long updatedAt,
            String updatedBy,
            long version) { }

    record Seed(
            String teamId,
            String agentName,
            String pluginId,
            PluginMode mode,
            int priority,
            String configJson,
            String onError,
            String bindingReferenceId) { }

    Binding upsert(Seed seed, String actor) throws Exception;
    List<Binding> list(String teamId, String bindingReferenceId) throws Exception;
    /** Exact agent rows override wildcard rows for the same plugin, including explicit DISABLED rows. */
    List<Binding> resolve(String teamId, String agentName) throws Exception;
    Optional<Binding> findById(String id) throws Exception;
    Optional<Binding> deleteById(String id) throws Exception;
    List<Binding> deleteByReference(String bindingReferenceId) throws Exception;
    Optional<Binding> disableById(String id, String actor) throws Exception;
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/A2AAgentPluginBindingJdbcModule.java", r'''package icu.funkye.clever.persistence;

import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;

/** Durable ContextForge-compatible per-team/per-A2A-agent plugin binding storage. */
public final class A2AAgentPluginBindingJdbcModule implements JdbcStoreModule, JdbcMigrationModule {
    @Override public String id() { return "a2a-agent-plugin-binding"; }

    @Override
    public void register(StoreRegistry.Builder stores, JdbcStoreContext context) {
        stores.add(A2AAgentPluginBindingStore.class, new JdbcA2AAgentPluginBindingStore(context.dataSource()));
    }

    @Override
    public List<JdbcMigration> migrations(DatabaseDialect dialect) {
        return List.of(new JdbcMigration(1, "a2a agent plugin bindings", A2AAgentPluginBindingJdbcModule::createSchema));
    }

    private static void createSchema(Connection connection) throws java.sql.SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE IF NOT EXISTS clever_a2a_agent_plugin_binding (
                      id VARCHAR(64) NOT NULL PRIMARY KEY,
                      team_id VARCHAR(128) NOT NULL,
                      agent_name VARCHAR(512) NOT NULL,
                      plugin_id VARCHAR(255) NOT NULL,
                      mode VARCHAR(32) NOT NULL,
                      priority INTEGER NOT NULL,
                      config_json TEXT NOT NULL,
                      on_error VARCHAR(32) NOT NULL,
                      binding_reference_id VARCHAR(255),
                      created_at BIGINT NOT NULL,
                      created_by VARCHAR(255) NOT NULL,
                      updated_at BIGINT NOT NULL,
                      updated_by VARCHAR(255) NOT NULL,
                      version BIGINT NOT NULL,
                      CONSTRAINT clever_a2a_agent_plugin_binding_identity UNIQUE (team_id, agent_name, plugin_id)
                    )
                    """);
            statement.execute("CREATE INDEX IF NOT EXISTS clever_a2a_agent_plugin_binding_ref_idx ON clever_a2a_agent_plugin_binding(binding_reference_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS clever_a2a_agent_plugin_binding_resolve_idx ON clever_a2a_agent_plugin_binding(team_id,agent_name,priority)");
        }
    }
}
''')

write("core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcA2AAgentPluginBindingStore.java", r'''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** Portable JDBC A2A binding store with exact-over-wildcard resolution. */
public final class JdbcA2AAgentPluginBindingStore implements A2AAgentPluginBindingStore {
    private static final Pattern REFERENCE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_.-]*$");
    private final DataSource dataSource;

    public JdbcA2AAgentPluginBindingStore(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    @Override
    public Binding upsert(Seed raw, String rawActor) throws Exception {
        Seed seed = normalize(raw);
        String actor = required(rawActor, "actor", 255);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readByIdentity(connection, seed.teamId(), seed.agentName(), seed.pluginId(), true);
                long now = System.currentTimeMillis();
                Binding saved;
                if (current == null) {
                    saved = new Binding(UUID.randomUUID().toString(), seed.teamId(), seed.agentName(), seed.pluginId(),
                            seed.mode(), seed.priority(), seed.configJson(), seed.onError(), seed.bindingReferenceId(),
                            now, actor, now, actor, 1L);
                    try (PreparedStatement statement = connection.prepareStatement("""
                            INSERT INTO clever_a2a_agent_plugin_binding
                              (id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,
                               created_at,created_by,updated_at,updated_by,version)
                            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                            """)) {
                        bind(statement, saved);
                        statement.executeUpdate();
                    }
                } else {
                    saved = new Binding(current.id(), seed.teamId(), seed.agentName(), seed.pluginId(), seed.mode(),
                            seed.priority(), seed.configJson(), seed.onError(), seed.bindingReferenceId(),
                            current.createdAt(), current.createdBy(), now, actor, current.version() + 1L);
                    try (PreparedStatement statement = connection.prepareStatement("""
                            UPDATE clever_a2a_agent_plugin_binding SET mode=?,priority=?,config_json=?,on_error=?,
                              binding_reference_id=?,updated_at=?,updated_by=?,version=? WHERE id=? AND version=?
                            """)) {
                        statement.setString(1, saved.mode().wireName());
                        statement.setInt(2, saved.priority());
                        statement.setString(3, saved.configJson());
                        statement.setString(4, saved.onError());
                        nullable(statement, 5, saved.bindingReferenceId());
                        statement.setLong(6, saved.updatedAt());
                        statement.setString(7, saved.updatedBy());
                        statement.setLong(8, saved.version());
                        statement.setString(9, saved.id());
                        statement.setLong(10, current.version());
                        if (statement.executeUpdate() != 1) throw new SQLException("A2A plugin binding was modified concurrently");
                    }
                }
                connection.commit();
                return saved;
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public List<Binding> list(String rawTeamId, String rawReference) throws Exception {
        String teamId = optional(rawTeamId, "team id", 128);
        String reference = normalizeReference(rawReference);
        StringBuilder sql = new StringBuilder("SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_a2a_agent_plugin_binding WHERE 1=1");
        List<String> args = new ArrayList<>();
        if (teamId != null) { sql.append(" AND team_id=?"); args.add(teamId); }
        if (reference != null) { sql.append(" AND binding_reference_id=?"); args.add(reference); }
        sql.append(" ORDER BY team_id,priority,agent_name,plugin_id,id");
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < args.size(); i++) statement.setString(i + 1, args.get(i));
            try (ResultSet rows = statement.executeQuery()) { return readAll(rows); }
        }
    }

    @Override
    public List<Binding> resolve(String rawTeamId, String rawAgentName) throws Exception {
        String teamId = required(rawTeamId, "team id", 128);
        String agentName = required(rawAgentName, "agent name", 512);
        String sql = "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                + "FROM clever_a2a_agent_plugin_binding WHERE team_id=? AND (agent_name='*' OR agent_name=?) "
                + "ORDER BY priority, CASE WHEN agent_name=? THEN 0 ELSE 1 END, plugin_id,id";
        LinkedHashMap<String, Binding> wildcard = new LinkedHashMap<>();
        LinkedHashMap<String, Binding> exact = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, teamId);
            statement.setString(2, agentName);
            statement.setString(3, agentName);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Binding binding = read(rows);
                    String key = binding.pluginId().toLowerCase(Locale.ROOT);
                    if (binding.agentName().equals(agentName)) exact.put(key, binding);
                    else wildcard.put(key, binding);
                }
            }
        }
        wildcard.putAll(exact);
        return wildcard.values().stream()
                .sorted(java.util.Comparator.comparingInt(Binding::priority).thenComparing(Binding::pluginId))
                .toList();
    }

    @Override
    public Optional<Binding> findById(String rawId) throws Exception {
        String id = required(rawId, "binding id", 64);
        try (Connection connection = dataSource.getConnection()) {
            return Optional.ofNullable(readById(connection, id, false));
        }
    }

    @Override
    public Optional<Binding> deleteById(String rawId) throws Exception {
        String id = required(rawId, "binding id", 64);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readById(connection, id, true);
                if (current == null) { connection.commit(); return Optional.empty(); }
                try (PreparedStatement statement = connection.prepareStatement("DELETE FROM clever_a2a_agent_plugin_binding WHERE id=?")) {
                    statement.setString(1, id);
                    statement.executeUpdate();
                }
                connection.commit();
                return Optional.of(current);
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public List<Binding> deleteByReference(String rawReference) throws Exception {
        String reference = normalizeReference(rawReference);
        if (reference == null) throw new IllegalArgumentException("binding_reference_id is required");
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<Binding> current;
                try (PreparedStatement statement = connection.prepareStatement(
                        "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version FROM clever_a2a_agent_plugin_binding WHERE binding_reference_id=? FOR UPDATE")) {
                    statement.setString(1, reference);
                    try (ResultSet rows = statement.executeQuery()) { current = readAll(rows); }
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "DELETE FROM clever_a2a_agent_plugin_binding WHERE binding_reference_id=?")) {
                    statement.setString(1, reference);
                    statement.executeUpdate();
                }
                connection.commit();
                return current;
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    @Override
    public Optional<Binding> disableById(String rawId, String rawActor) throws Exception {
        String id = required(rawId, "binding id", 64);
        String actor = required(rawActor, "actor", 255);
        try (Connection connection = dataSource.getConnection()) {
            boolean oldAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Binding current = readById(connection, id, true);
                if (current == null) { connection.commit(); return Optional.empty(); }
                long now = System.currentTimeMillis();
                Binding disabled = new Binding(current.id(), current.teamId(), current.agentName(), current.pluginId(),
                        PluginMode.DISABLED, current.priority(), current.configJson(), current.onError(), current.bindingReferenceId(),
                        current.createdAt(), current.createdBy(), now, actor, current.version() + 1L);
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE clever_a2a_agent_plugin_binding SET mode=?,updated_at=?,updated_by=?,version=? WHERE id=? AND version=?")) {
                    statement.setString(1, PluginMode.DISABLED.wireName());
                    statement.setLong(2, now);
                    statement.setString(3, actor);
                    statement.setLong(4, disabled.version());
                    statement.setString(5, id);
                    statement.setLong(6, current.version());
                    if (statement.executeUpdate() != 1) throw new SQLException("A2A plugin binding was modified concurrently");
                }
                connection.commit();
                return Optional.of(disabled);
            } catch (Exception failure) {
                connection.rollback();
                throw failure;
            } finally {
                connection.setAutoCommit(oldAutoCommit);
            }
        }
    }

    private static Binding readByIdentity(Connection connection, String teamId, String agentName, String pluginId, boolean lock)
            throws SQLException {
        String sql = "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                + "FROM clever_a2a_agent_plugin_binding WHERE team_id=? AND agent_name=? AND plugin_id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, teamId); statement.setString(2, agentName); statement.setString(3, pluginId);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? read(rows) : null; }
        }
    }

    private static Binding readById(Connection connection, String id, boolean lock) throws SQLException {
        String sql = "SELECT id,team_id,agent_name,plugin_id,mode,priority,config_json,on_error,binding_reference_id,created_at,created_by,updated_at,updated_by,version "
                + "FROM clever_a2a_agent_plugin_binding WHERE id=?" + (lock ? " FOR UPDATE" : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) { return rows.next() ? read(rows) : null; }
        }
    }

    private static List<Binding> readAll(ResultSet rows) throws SQLException {
        List<Binding> values = new ArrayList<>();
        while (rows.next()) values.add(read(rows));
        return List.copyOf(values);
    }

    private static Binding read(ResultSet row) throws SQLException {
        return new Binding(row.getString("id"), row.getString("team_id"), row.getString("agent_name"),
                row.getString("plugin_id"), PluginMode.parse(row.getString("mode")), row.getInt("priority"),
                row.getString("config_json"), row.getString("on_error"), row.getString("binding_reference_id"),
                row.getLong("created_at"), row.getString("created_by"), row.getLong("updated_at"),
                row.getString("updated_by"), row.getLong("version"));
    }

    private static void bind(PreparedStatement statement, Binding value) throws SQLException {
        statement.setString(1, value.id()); statement.setString(2, value.teamId()); statement.setString(3, value.agentName());
        statement.setString(4, value.pluginId()); statement.setString(5, value.mode().wireName()); statement.setInt(6, value.priority());
        statement.setString(7, value.configJson()); statement.setString(8, value.onError()); nullable(statement, 9, value.bindingReferenceId());
        statement.setLong(10, value.createdAt()); statement.setString(11, value.createdBy()); statement.setLong(12, value.updatedAt());
        statement.setString(13, value.updatedBy()); statement.setLong(14, value.version());
    }

    private static Seed normalize(Seed seed) {
        if (seed == null) throw new IllegalArgumentException("A2A plugin binding seed is required");
        String team = required(seed.teamId(), "team id", 128);
        String agent = required(seed.agentName(), "agent name", 512);
        String plugin = required(seed.pluginId(), "plugin id", 255);
        PluginMode mode = seed.mode() == null ? PluginMode.ENFORCE : seed.mode();
        if (seed.priority() < 1 || seed.priority() > 1000) throw new IllegalArgumentException("priority must be between 1 and 1000");
        String config = seed.configJson() == null || seed.configJson().isBlank() ? "{}" : seed.configJson();
        if (config.length() > 65_000) throw new IllegalArgumentException("plugin config exceeds 65000 characters");
        String onError = normalizeOnError(seed.onError());
        return new Seed(team, agent, plugin, mode, seed.priority(), config, onError, normalizeReference(seed.bindingReferenceId()));
    }

    private static String normalizeOnError(String value) {
        String normalized = value == null || value.isBlank() ? "fail" : value.trim().toLowerCase(Locale.ROOT);
        if (!normalized.equals("fail") && !normalized.equals("ignore") && !normalized.equals("disable")) {
            throw new IllegalArgumentException("on_error must be fail, ignore, or disable");
        }
        return normalized;
    }

    private static String normalizeReference(String value) {
        String normalized = optional(value, "binding_reference_id", 255);
        if (normalized == null) return null;
        if (!REFERENCE.matcher(normalized).matches()) throw new IllegalArgumentException("invalid binding_reference_id");
        return normalized;
    }

    private static void nullable(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR); else statement.setString(index, value);
    }

    private static String required(String value, String field, int max) {
        String normalized = optional(value, field, max);
        if (normalized == null) throw new IllegalArgumentException(field + " is required");
        return normalized;
    }

    private static String optional(String value, String field, int max) {
        if (value == null || value.isBlank()) return null;
        String normalized = value.trim();
        if (normalized.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters");
        return normalized;
    }
}
''')

write("core/src/main/java/icu/funkye/clever/plugins/A2AAgentPluginBindingApi.java", r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.IdentityStore;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** ContextForge-shaped per-agent/per-team A2A plugin binding control plane. */
public final class A2AAgentPluginBindingApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final AuthService auth;
    private final IdentityStore identities;
    private final PluginRegistry plugins;
    private final A2AAgentPluginBindingStore store;
    private final AuditTrailService audit;

    public A2AAgentPluginBindingApi(AuthService auth, IdentityStore identities, PluginRegistry plugins,
                                    A2AAgentPluginBindingStore store, AuditTrailService audit) {
        this.auth = java.util.Objects.requireNonNull(auth, "auth");
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.plugins = java.util.Objects.requireNonNull(plugins, "plugins");
        this.store = java.util.Objects.requireNonNull(store, "store");
        this.audit = audit;
    }

    public void register(Router router) {
        router.post("/v1/a2a-agents/plugin-bindings", secure(this::upsert));
        router.get("/v1/a2a-agents/plugin-bindings", secure(this::listAll));
        router.delete("/v1/a2a-agents/plugin-bindings", secure(this::deleteReference));
        router.get("/v1/a2a-agents/plugin-bindings/{team_id}", secure(this::listTeam));
        router.delete("/v1/a2a-agents/plugin-bindings/{binding_id}", secure(this::deleteOne));
    }

    private GatewayResponse upsert(GatewayRequest request) throws Exception {
        String teamId = required(request.queryParam("team_id"), "team_id", 128);
        requireKnownTeam(teamId);
        requireTeamPermission(request.principal(), "tools.manage_plugins", teamId);
        ObjectNode body = objectBody(request);
        String agentName = requiredText(body, "agent_name", 512);
        String pluginId = requiredText(body, "plugin_id", 255);
        if (!plugins.supportsAgentBinding(pluginId)) {
            throw new IllegalArgumentException("Unknown or non-A2A plugin: " + pluginId);
        }
        PluginMode mode = bindingMode(nullableText(body, "mode"));
        int priority = intValue(body, "priority", 50, 1, 1000);
        JsonNode config = body.get("config");
        if (config == null || !config.isObject()) throw new IllegalArgumentException("config must be a JSON object");
        List<String> errors = plugins.validateAgentBindingConfig(pluginId, config);
        if (!errors.isEmpty()) throw new IllegalArgumentException("Invalid " + pluginId + " config: " + String.join("; ", errors));
        String onError = onError(nullableText(body, "on_error"));
        String reference = nullableText(body, "binding_reference_id");
        A2AAgentPluginBindingStore.Binding saved = store.upsert(new A2AAgentPluginBindingStore.Seed(
                teamId, agentName, pluginId, mode, priority, JSON.writeValueAsString(config), onError, reference),
                actor(request.principal()));
        GatewayResponse response = GatewayResponse.json(200, bindingJson(saved).toString());
        ManagementAuditSupport.record(audit, request, AuditAction.UPDATE, "a2a_agent_plugin_binding",
                "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse listAll(GatewayRequest request) throws Exception {
        Principal principal = request.principal();
        if (!principal.adminBypass() && !principal.hasPermission("tools.read")) return error(403, "Platform-level tools.read permission required");
        List<A2AAgentPluginBindingStore.Binding> values = store.list(null, request.queryParam("binding_reference_id"));
        if (!principal.adminBypass()) for (var binding : values) requireTeamPermission(principal, "tools.read", binding.teamId());
        return bindingsResponse(values);
    }

    private GatewayResponse listTeam(GatewayRequest request) throws Exception {
        String teamId = required(request.pathParam("team_id"), "team_id", 128);
        requireKnownTeam(teamId);
        requireTeamPermission(request.principal(), "tools.read", teamId);
        String reference = request.queryParam("binding_reference_id");
        if (reference != null && !reference.isBlank()) {
            List<A2AAgentPluginBindingStore.Binding> values = store.list(null, reference);
            for (var binding : values) requireTeamPermission(request.principal(), "tools.read", binding.teamId());
            return bindingsResponse(values);
        }
        return bindingsResponse(store.list(teamId, null));
    }

    private GatewayResponse deleteReference(GatewayRequest request) throws Exception {
        String reference = required(request.queryParam("binding_reference_id"), "binding_reference_id", 255);
        List<A2AAgentPluginBindingStore.Binding> values = store.list(null, reference);
        for (var binding : values) requireTeamPermission(request.principal(), "tools.manage_plugins", binding.teamId());
        List<A2AAgentPluginBindingStore.Binding> deleted = store.deleteByReference(reference);
        GatewayResponse response = bindingsResponse(deleted);
        ManagementAuditSupport.record(audit, request, AuditAction.DELETE, "a2a_agent_plugin_binding",
                "tools.manage_plugins", response);
        return response;
    }

    private GatewayResponse deleteOne(GatewayRequest request) throws Exception {
        String id = required(request.pathParam("binding_id"), "binding_id", 64);
        A2AAgentPluginBindingStore.Binding current = store.findById(id).orElse(null);
        if (current == null) return error(404, "Plugin binding not found");
        requireTeamPermission(request.principal(), "tools.manage_plugins", current.teamId());
        A2AAgentPluginBindingStore.Binding deleted = store.deleteById(id).orElse(null);
        if (deleted == null) return error(404, "Plugin binding not found");
        GatewayResponse response = GatewayResponse.json(200, bindingJson(deleted).toString());
        ManagementAuditSupport.record(audit, request, AuditAction.DELETE, "a2a_agent_plugin_binding",
                "tools.manage_plugins", response);
        return response;
    }

    private GatewayHandler secure(GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try { principal = auth.authenticate(request); }
            catch (AuthenticationException e) { return unauthorized(e.getMessage()); }
            if (principal == null || !principal.authenticated()) return unauthorized("Authentication required");
            try { return delegate.handle(request.withPrincipal(principal)); }
            catch (SecurityException denied) { return error(403, denied.getMessage()); }
            catch (IllegalArgumentException invalid) { return error(400, invalid.getMessage()); }
        };
    }

    private void requireKnownTeam(String teamId) throws Exception {
        if (identities.findTeam(teamId).isEmpty()) throw new IllegalArgumentException("Unknown team: " + teamId);
    }

    private static void requireTeamPermission(Principal principal, String permission, String teamId) {
        if (principal.adminBypass()) return;
        if (principal.teams() == null || !principal.teams().contains(teamId) || !principal.hasPermission(permission, teamId)) {
            throw new SecurityException("Missing " + permission + " permission for team " + teamId);
        }
    }

    private static String actor(Principal principal) {
        return principal.subject() == null || principal.subject().isBlank() ? "system" : principal.subject();
    }

    private static String onError(String raw) {
        String value = raw == null ? "fail" : raw.trim().toLowerCase(Locale.ROOT);
        if (!value.equals("fail") && !value.equals("ignore") && !value.equals("disable")) {
            throw new IllegalArgumentException("on_error must be fail, ignore, or disable");
        }
        return value;
    }

    private static PluginMode bindingMode(String raw) {
        PluginMode mode = raw == null ? PluginMode.ENFORCE : PluginMode.parse(raw);
        if (mode == PluginMode.ENFORCE_IGNORE_ERROR) throw new IllegalArgumentException("binding mode must be enforce, permissive, or disabled");
        return mode;
    }

    private static GatewayResponse bindingsResponse(List<A2AAgentPluginBindingStore.Binding> values) {
        ObjectNode body = JSON.createObjectNode();
        ArrayNode bindings = body.putArray("bindings");
        values.forEach(value -> bindings.add(bindingJson(value)));
        body.put("total", values.size());
        return GatewayResponse.json(200, body.toString());
    }

    private static ObjectNode bindingJson(A2AAgentPluginBindingStore.Binding binding) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", binding.id()); node.put("team_id", binding.teamId()); node.put("agent_name", binding.agentName());
        node.put("plugin_id", binding.pluginId()); node.put("mode", binding.mode().wireName()); node.put("priority", binding.priority());
        try { node.set("config", JSON.readTree(binding.configJson())); } catch (Exception ignored) { node.set("config", JSON.createObjectNode()); }
        node.put("on_error", binding.onError());
        if (binding.bindingReferenceId() == null) node.putNull("binding_reference_id"); else node.put("binding_reference_id", binding.bindingReferenceId());
        node.put("created_at", Instant.ofEpochMilli(binding.createdAt()).toString()); node.put("created_by", binding.createdBy());
        node.put("updated_at", Instant.ofEpochMilli(binding.updatedAt()).toString()); node.put("updated_by", binding.updatedBy());
        node.put("version", binding.version());
        return node;
    }

    private static ObjectNode objectBody(GatewayRequest request) throws Exception {
        JsonNode node = JSON.readTree(request.body());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON object body required");
        return (ObjectNode) node;
    }
    private static String requiredText(JsonNode node, String field, int max) { return required(nullableText(node, field), field, max); }
    private static String nullableText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String text = value.asText().trim(); return text.isEmpty() ? null : text;
    }
    private static int intValue(JsonNode node, String field, int fallback, int min, int max) {
        JsonNode value = node.get(field); if (value == null || value.isNull()) return fallback;
        if (!value.canConvertToInt()) throw new IllegalArgumentException(field + " must be an integer");
        int parsed = value.intValue(); if (parsed < min || parsed > max) throw new IllegalArgumentException(field + " must be between " + min + " and " + max); return parsed;
    }
    private static String required(String raw, String field, int max) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException(field + " is required");
        String value = raw.trim(); if (value.length() > max) throw new IllegalArgumentException(field + " exceeds " + max + " characters"); return value;
    }
    private static GatewayResponse unauthorized(String detail) {
        return new GatewayResponse(401, Map.of("content-type", "application/json; charset=utf-8", "www-authenticate", "Bearer realm=\"clever-management\""), errorBytes(detail));
    }
    private static GatewayResponse error(int status, String detail) { return GatewayResponse.json(status, new String(errorBytes(detail), StandardCharsets.UTF_8)); }
    private static byte[] errorBytes(String detail) { return JSON.createObjectNode().put("detail", detail == null ? "error" : detail).toString().getBytes(StandardCharsets.UTF_8); }
}
''')

replace_once("core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java",
'''    /** Per-team/per-tool binding entry point. Existing plugins remain source-compatible. */
    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        return onToolPostInvoke(context);
    }
''',
'''    /** Per-team/per-tool binding entry point. Existing plugins remain source-compatible. */
    default PluginDecision onToolPostInvoke(ToolPostInvokeContext context, JsonNode config) {
        return onToolPostInvoke(context);
    }

    /** Per-team/per-agent binding validation. Default keeps existing plugin validators source-compatible. */
    default List<String> validateAgentBindingConfig(JsonNode config) {
        return validateToolBindingConfig(config);
    }
''')
replace_once("core/src/main/java/icu/funkye/clever/plugins/CleverPlugin.java",
'''    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
        return PluginDecision.allow(context.mutablePayload());
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }
''',
'''    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context) {
        return PluginDecision.allow(context.mutablePayload());
    }

    default PluginDecision onAgentPreInvoke(AgentPreInvokeContext context, JsonNode config) {
        return onAgentPreInvoke(context);
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context) {
        return PluginDecision.allow(context.response());
    }

    default PluginDecision onAgentPostInvoke(AgentPostInvokeContext context, JsonNode config) {
        return onAgentPostInvoke(context);
    }
''')

replace_once("core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java",
'''    public List<String> validateToolBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateToolBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }
''',
'''    public List<String> validateToolBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateToolBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }

    public boolean supportsAgentBinding(String pluginId) {
        return installedRuntime(pluginId).map(runtime -> runtime.hooks().contains(PluginHook.AGENT_PRE_INVOKE)
                || runtime.hooks().contains(PluginHook.AGENT_POST_INVOKE)).orElse(false);
    }

    public List<String> validateAgentBindingConfig(String pluginId, JsonNode config) {
        RuntimePlugin runtime = installedRuntime(pluginId)
                .orElseThrow(() -> new IllegalArgumentException("Unknown installed plugin: " + pluginId));
        List<String> errors = runtime.plugin().validateAgentBindingConfig(config);
        return errors == null ? List.of("plugin returned null validation result") : List.copyOf(errors);
    }
''')

replace_once("core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java",
'''    private final ToolPluginBindingStore toolBindings;

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {
        this(registry, settings, null);
    }

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings,
                          ToolPluginBindingStore toolBindings) {
        this.registry = Objects.requireNonNull(registry, "registry");
        PluginExecutionSettings resolved = Objects.requireNonNull(settings, "settings");
        this.timeout = resolved.timeout();
        this.stageTimeout = resolved.stageTimeout();
        this.toolBindings = toolBindings;
''',
'''    private final ToolPluginBindingStore toolBindings;
    private final A2AAgentPluginBindingStore agentBindings;

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings) {
        this(registry, settings, null, null);
    }

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings,
                          ToolPluginBindingStore toolBindings) {
        this(registry, settings, toolBindings, null);
    }

    public PluginPipeline(PluginRegistry registry, PluginExecutionSettings settings,
                          ToolPluginBindingStore toolBindings, A2AAgentPluginBindingStore agentBindings) {
        this.registry = Objects.requireNonNull(registry, "registry");
        PluginExecutionSettings resolved = Objects.requireNonNull(settings, "settings");
        this.timeout = resolved.timeout();
        this.stageTimeout = resolved.stageTimeout();
        this.toolBindings = toolBindings;
        this.agentBindings = agentBindings;
''')

pipeline = Path("core/src/main/java/icu/funkye/clever/plugins/PluginPipeline.java")
text = pipeline.read_text()
start = text.index('    public AgentInvocationInput beforeAgent(String agentId, JsonNode parameters, JsonNode headers,')
end = text.index('    private PluginDecision invoke(PluginRegistry.RuntimePlugin runtime,', start)
agent_block = r'''    public AgentInvocationInput beforeAgent(String agentId, JsonNode parameters, JsonNode headers,
                                            Principal principal, String serverId, String audience)
            throws PluginExecutionException {
        return beforeAgent(agentId, null, null, parameters, headers, principal, serverId, audience);
    }

    public AgentInvocationInput beforeAgent(String agentId, String agentName, String activeTeamId,
                                            JsonNode parameters, JsonNode headers, Principal principal,
                                            String serverId, String audience) throws PluginExecutionException {
        JsonNode currentParameters = requireObject(parameters == null ? null : parameters.deepCopy(), "agent parameters");
        JsonNode currentHeaders = requireObject(headers == null ? null : headers.deepCopy(), "agent headers");
        if (executor == null) return new AgentInvocationInput(currentParameters, currentHeaders);
        long stageDeadline = deadlineAfter(stageTimeout);
        for (AgentExecution execution : agentExecutions(PluginHook.AGENT_PRE_INVOKE, activeTeamId, agentName)) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            try {
                AgentPreInvokeContext context = AgentPreInvokeContext.of(agentId, currentParameters, currentHeaders, principal, serverId, audience);
                PluginDecision decision = invoke(runtime, stageDeadline, () -> execution.bound()
                        ? runtime.plugin().onAgentPreInvoke(context, execution.config())
                        : runtime.plugin().onAgentPreInvoke(context));
                if (decision == null) continue;
                if (!decision.allowed()) {
                    if (runtime.mode() == PluginMode.PERMISSIVE) {
                        LOG.warn("Permissive plugin {} denied agent invocation; continuing", runtime.name());
                        continue;
                    }
                    throw new PluginExecutionException(PluginExecutionException.Kind.DENIED,
                            safeReason(decision.reason(), "Agent invocation blocked by plugin policy"));
                }
                if (decision.value() == null || !decision.value().isObject()) {
                    handleInvalid(runtime, "agent pre-invoke plugin returned non-object payload");
                    continue;
                }
                JsonNode nextParameters = decision.value().get("parameters");
                JsonNode nextHeaders = decision.value().get("headers");
                if (nextParameters == null || !nextParameters.isObject() || nextHeaders == null || !nextHeaders.isObject()) {
                    handleInvalid(runtime, "agent pre-invoke plugin returned invalid parameters/headers");
                    continue;
                }
                currentParameters = nextParameters.deepCopy();
                currentHeaders = nextHeaders.deepCopy();
            } catch (PluginExecutionException failure) {
                if (!handleAgentBindingFailure(execution, failure, principal)) throw failure;
            }
        }
        return new AgentInvocationInput(currentParameters, currentHeaders);
    }

    /** A2A post hooks remain observational and can never overturn a completed agent response. */
    public void observeAgentPost(String agentId, JsonNode response, boolean success, Principal principal,
                                 String serverId, String audience) {
        observeAgentPost(agentId, null, null, response, success, principal, serverId, audience);
    }

    public void observeAgentPost(String agentId, String agentName, String activeTeamId, JsonNode response,
                                 boolean success, Principal principal, String serverId, String audience) {
        if (executor == null) return;
        long stageDeadline = deadlineAfter(stageTimeout);
        List<AgentExecution> executions;
        try {
            executions = agentExecutions(PluginHook.AGENT_POST_INVOKE, activeTeamId, agentName);
        } catch (PluginExecutionException failure) {
            LOG.warn("A2A post-invoke binding resolution failed; preserving agent result");
            return;
        }
        for (AgentExecution execution : executions) {
            PluginRegistry.RuntimePlugin runtime = execution.runtime();
            AgentPostInvokeContext context = AgentPostInvokeContext.of(agentId, response, success, principal, serverId, audience);
            try {
                invoke(runtime, stageDeadline, () -> execution.bound()
                        ? runtime.plugin().onAgentPostInvoke(context, execution.config())
                        : runtime.plugin().onAgentPostInvoke(context));
            } catch (PluginExecutionException failure) {
                if (execution.bound() && "disable".equals(execution.onError()) && failure.kind() != PluginExecutionException.Kind.DENIED) {
                    try { disableAgentBinding(execution, principal); }
                    catch (PluginExecutionException ignored) { LOG.warn("Unable to disable failed A2A post binding; preserving agent result"); }
                }
                LOG.warn("Agent post-invoke plugin {} failed; preserving A2A result", runtime.name());
            }
        }
    }

    private List<AgentExecution> agentExecutions(PluginHook hook, String activeTeamId, String agentName)
            throws PluginExecutionException {
        if (!registry.globallyEnabled()) return List.of();
        List<PluginRegistry.RuntimePlugin> globals = registry.runtimePlugins(hook);
        if (agentBindings == null || activeTeamId == null || activeTeamId.isBlank()
                || agentName == null || agentName.isBlank()) {
            return globals.stream().map(runtime -> new AgentExecution(runtime, null, false, null, "fail")).toList();
        }
        List<A2AAgentPluginBindingStore.Binding> bindings;
        try { bindings = agentBindings.resolve(activeTeamId, agentName); }
        catch (Exception failure) {
            LOG.warn("A2A plugin binding resolution failed; causeType={}", failure.getClass().getName());
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "A2A plugin binding policy unavailable");
        }
        Map<String, A2AAgentPluginBindingStore.Binding> selected = new LinkedHashMap<>();
        for (A2AAgentPluginBindingStore.Binding binding : bindings) {
            PluginRegistry.RuntimePlugin installed = registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null) {
                if (binding.mode() == PluginMode.ENFORCE) throw new PluginExecutionException(
                        PluginExecutionException.Kind.FAILURE, "Bound A2A plugin is unavailable");
                LOG.warn("Bound A2A plugin {} is unavailable; skipping", binding.pluginId());
                continue;
            }
            selected.put(installed.name().toLowerCase(Locale.ROOT), binding);
        }
        List<AgentExecution> result = new ArrayList<>();
        for (PluginRegistry.RuntimePlugin runtime : globals) {
            if (!selected.containsKey(runtime.name().toLowerCase(Locale.ROOT))) {
                result.add(new AgentExecution(runtime, null, false, null, "fail"));
            }
        }
        for (A2AAgentPluginBindingStore.Binding binding : selected.values()) {
            PluginRegistry.RuntimePlugin installed = registry.installedRuntime(binding.pluginId()).orElse(null);
            if (installed == null || binding.mode() == PluginMode.DISABLED || !installed.hooks().contains(hook)) continue;
            JsonNode config;
            try {
                config = JSON.readTree(binding.configJson());
                if (config == null || !config.isObject()) throw new IllegalArgumentException("binding config must be object");
            } catch (Exception invalid) {
                if (binding.mode() == PluginMode.ENFORCE) throw new PluginExecutionException(
                        PluginExecutionException.Kind.FAILURE, "Bound A2A plugin configuration is invalid");
                continue;
            }
            result.add(new AgentExecution(registry.boundRuntime(installed, binding.mode(), binding.priority()),
                    config.deepCopy(), true, binding.id(), binding.onError()));
        }
        result.sort(java.util.Comparator.<AgentExecution>comparingInt(value -> value.runtime().priority())
                .thenComparing(value -> value.runtime().name()));
        return List.copyOf(result);
    }

    private boolean handleAgentBindingFailure(AgentExecution execution, PluginExecutionException failure, Principal principal)
            throws PluginExecutionException {
        if (!execution.bound() || failure.kind() == PluginExecutionException.Kind.DENIED || "fail".equals(execution.onError())) return false;
        if ("disable".equals(execution.onError())) disableAgentBinding(execution, principal);
        LOG.warn("A2A plugin binding {} failed with {}; on_error={} continues", execution.bindingId(),
                failure.kind().name().toLowerCase(Locale.ROOT), execution.onError());
        return true;
    }

    private void disableAgentBinding(AgentExecution execution, Principal principal) throws PluginExecutionException {
        try {
            String actor = principal == null || principal.subject() == null || principal.subject().isBlank()
                    ? "system" : principal.subject();
            if (agentBindings.disableById(execution.bindingId(), actor).isEmpty()) {
                throw new IllegalStateException("binding disappeared");
            }
        } catch (Exception failure) {
            LOG.warn("Failed to disable A2A plugin binding; causeType={}", failure.getClass().getName());
            throw new PluginExecutionException(PluginExecutionException.Kind.FAILURE, "A2A plugin binding policy unavailable");
        }
    }

    private record AgentExecution(PluginRegistry.RuntimePlugin runtime, JsonNode config, boolean bound,
                                  String bindingId, String onError) {}

'''
text = text[:start] + agent_block + text[end:]
pipeline.write_text(text)

replace_once("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
'''                agentInput = plugins.beforeAgent(agent.id(), agentParams, pluginHeaders, request.principal(), serverScopeId(), audienceName);
''',
'''                agentInput = plugins.beforeAgent(agent.id(), agent.name(), agent.teamId(), agentParams, pluginHeaders,
                        request.principal(), serverScopeId(), audienceName);
''')
replace_once("core/src/main/java/icu/funkye/clever/mcp/RegistryMcpGatewayService.java",
'''                plugins.observeAgentPost(agent.id(), observed, agentSuccess, request.principal(), serverScopeId(), audienceName);
''',
'''                plugins.observeAgentPost(agent.id(), agent.name(), agent.teamId(), observed, agentSuccess,
                        request.principal(), serverScopeId(), audienceName);
''')

replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.ToolPluginBindingApi;
''',
'''import icu.funkye.clever.plugins.PluginRuntimeStore;
import icu.funkye.clever.plugins.A2AAgentPluginBindingApi;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.ToolPluginBindingApi;
''')
replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''        ToolPluginBindingStore toolPluginBindings = stores.find(ToolPluginBindingStore.class).orElse(null);
        PluginPipeline pluginPipeline = new PluginPipeline(
                plugins, PluginExecutionSettings.fromSystem(), toolPluginBindings);
''',
'''        ToolPluginBindingStore toolPluginBindings = stores.find(ToolPluginBindingStore.class).orElse(null);
        A2AAgentPluginBindingStore a2aPluginBindings = stores.find(A2AAgentPluginBindingStore.class).orElse(null);
        PluginPipeline pluginPipeline = new PluginPipeline(
                plugins, PluginExecutionSettings.fromSystem(), toolPluginBindings, a2aPluginBindings);
''')
replace_once("core/src/main/java/icu/funkye/clever/CleverApplication.java",
'''        if (toolPluginBindings != null) {
            new ToolPluginBindingApi(auth, identities, plugins, toolPluginBindings, audit).register(router);
        }
''',
'''        if (toolPluginBindings != null) {
            new ToolPluginBindingApi(auth, identities, plugins, toolPluginBindings, audit).register(router);
        }
        if (a2aPluginBindings != null) {
            new A2AAgentPluginBindingApi(auth, identities, plugins, a2aPluginBindings, audit).register(router);
        }
''')

for service_file in [
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcStoreModule",
    "core/src/main/resources/META-INF/services/icu.funkye.clever.persistence.JdbcMigrationModule",
]:
    p = Path(service_file)
    text = p.read_text()
    line = "icu.funkye.clever.persistence.A2AAgentPluginBindingJdbcModule\n"
    if line not in text:
        p.write_text(text + ("" if text.endswith("\n") else "\n") + line)

write("core/src/test/java/icu/funkye/clever/persistence/JdbcA2AAgentPluginBindingStoreTest.java", r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.persistence.jdbc.JdbcA2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.A2AAgentPluginBindingStore;
import icu.funkye.clever.plugins.PluginMode;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.List;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcA2AAgentPluginBindingStoreTest {
    @Test
    void exactBindingOverridesWildcardAndPreservesDisabled() throws Exception {
        DataSource ds = dataSource("a2a_binding_specificity"); migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        store.upsert(seed("team-a", "*", "Guard", PluginMode.ENFORCE, "fail", "wild"), "alice");
        var exact = store.upsert(seed("team-a", "finance-agent", "Guard", PluginMode.DISABLED, "ignore", "exact"), "alice");
        var resolved = store.resolve("team-a", "finance-agent");
        assertThat(resolved).hasSize(1);
        assertThat(resolved.getFirst().id()).isEqualTo(exact.id());
        assertThat(resolved.getFirst().mode()).isEqualTo(PluginMode.DISABLED);
        assertThat(resolved.getFirst().bindingReferenceId()).isEqualTo("exact");
    }

    @Test
    void upsertPreservesIdentityAndDisableIncrementsVersion() throws Exception {
        DataSource ds = dataSource("a2a_binding_version"); migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        var first = store.upsert(seed("team-a", "agent", "Guard", PluginMode.ENFORCE, "disable", "ref"), "alice");
        var second = store.upsert(seed("team-a", "agent", "Guard", PluginMode.PERMISSIVE, "disable", "ref"), "bob");
        assertThat(second.id()).isEqualTo(first.id());
        assertThat(second.createdBy()).isEqualTo("alice");
        assertThat(second.version()).isEqualTo(2);
        var disabled = store.disableById(second.id(), "system").orElseThrow();
        assertThat(disabled.mode()).isEqualTo(PluginMode.DISABLED);
        assertThat(disabled.version()).isEqualTo(3);
        assertThat(disabled.updatedBy()).isEqualTo("system");
    }

    @Test
    void referenceDeleteReturnsDeletedRows() throws Exception {
        DataSource ds = dataSource("a2a_binding_delete"); migrate(ds);
        A2AAgentPluginBindingStore store = new JdbcA2AAgentPluginBindingStore(ds);
        store.upsert(seed("team-a", "one", "Guard", PluginMode.ENFORCE, "fail", "batch"), "alice");
        store.upsert(seed("team-a", "two", "Guard", PluginMode.ENFORCE, "fail", "batch"), "alice");
        assertThat(store.deleteByReference("batch")).hasSize(2);
        assertThat(store.list(null, "batch")).isEmpty();
    }

    private static A2AAgentPluginBindingStore.Seed seed(String team, String agent, String plugin,
                                                         PluginMode mode, String onError, String reference) {
        return new A2AAgentPluginBindingStore.Seed(team, agent, plugin, mode, 50, "{}", onError, reference);
    }
    private static void migrate(DataSource ds) throws Exception {
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.MYSQL, List.of(new A2AAgentPluginBindingJdbcModule())).migrate();
    }
    private static DataSource dataSource(String name) {
        return new DriverManagerDataSource("jdbc:h2:mem:" + name + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
    }
    private record DriverManagerDataSource(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }
        @Override public Connection getConnection(String username, String password) throws SQLException { return DriverManager.getConnection(url, username, password); }
        @Override public PrintWriter getLogWriter() { return DriverManager.getLogWriter(); }
        @Override public void setLogWriter(PrintWriter out) { DriverManager.setLogWriter(out); }
        @Override public void setLoginTimeout(int seconds) { DriverManager.setLoginTimeout(seconds); }
        @Override public int getLoginTimeout() { return DriverManager.getLoginTimeout(); }
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException { throw new SQLFeatureNotSupportedException(); }
        @Override public <T> T unwrap(Class<T> iface) throws SQLException { throw new SQLException("not a wrapper"); }
        @Override public boolean isWrapperFor(Class<?> iface) { return false; }
    }
}
''')

write("core/src/test/java/icu/funkye/clever/plugins/PluginPipelineAgentBindingTest.java", r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.auth.Principal;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class PluginPipelineAgentBindingTest {
    @Test
    void bindingActivatesDisabledPluginAndPassesConfig() throws Exception {
        BoundPlugin plugin = new BoundPlugin(false);
        FakeStore store = new FakeStore(binding(PluginMode.ENFORCE, "fail", "{\"tag\":\"bound\"}"));
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofSeconds(1)), null, store)) {
            ObjectNode params = JsonNodeFactory.instance.objectNode().put("input", "x");
            AgentInvocationInput result = pipeline.beforeAgent("id-1", "finance-agent", "team-a", params,
                    JsonNodeFactory.instance.objectNode(), Principal.bootstrap(), "server", "model");
            assertThat(result.parameters().path("tag").asText()).isEqualTo("bound");
        }
    }

    @Test
    void exactDisabledBindingSuppressesGlobalPlugin() throws Exception {
        BoundPlugin global = new BoundPlugin(true);
        FakeStore store = new FakeStore(binding(PluginMode.DISABLED, "fail", "{}"));
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(global)),
                new PluginExecutionSettings(Duration.ofSeconds(1)), null, store)) {
            AgentInvocationInput result = pipeline.beforeAgent("id-1", "finance-agent", "team-a",
                    JsonNodeFactory.instance.objectNode(), JsonNodeFactory.instance.objectNode(),
                    Principal.bootstrap(), "server", "model");
            assertThat(result.parameters().has("global")).isFalse();
        }
    }

    @Test
    void disableOnErrorPersistsDisableAndContinues() throws Exception {
        BoundPlugin plugin = new BoundPlugin(false, true);
        FakeStore store = new FakeStore(binding(PluginMode.ENFORCE, "disable", "{}"));
        try (PluginPipeline pipeline = new PluginPipeline(new PluginRegistry(true, List.of(plugin)),
                new PluginExecutionSettings(Duration.ofSeconds(1)), null, store)) {
            pipeline.beforeAgent("id-1", "finance-agent", "team-a", JsonNodeFactory.instance.objectNode(),
                    JsonNodeFactory.instance.objectNode(), Principal.bootstrap(), "server", "model");
            assertThat(store.disabled.get()).isTrue();
        }
    }

    private static A2AAgentPluginBindingStore.Binding binding(PluginMode mode, String onError, String config) {
        return new A2AAgentPluginBindingStore.Binding("binding-1", "team-a", "finance-agent", "BoundAgentPlugin",
                mode, 25, config, onError, null, 1, "a", 1, "a", 1);
    }

    private static final class BoundPlugin implements CleverPlugin {
        private final boolean globallyEnabled;
        private final boolean fail;
        private BoundPlugin(boolean globallyEnabled) { this(globallyEnabled, false); }
        private BoundPlugin(boolean globallyEnabled, boolean fail) { this.globallyEnabled = globallyEnabled; this.fail = fail; }
        @Override public String name() { return "BoundAgentPlugin"; }
        @Override public Set<PluginHook> hooks() { return Set.of(PluginHook.AGENT_PRE_INVOKE); }
        @Override public PluginMode mode() { return globallyEnabled ? PluginMode.ENFORCE : PluginMode.DISABLED; }
        @Override public PluginDecision onAgentPreInvoke(AgentPreInvokeContext context, JsonNode config) {
            if (fail) throw new IllegalStateException("secret failure");
            ObjectNode payload = context.mutablePayload();
            if (globallyEnabled) ((ObjectNode) payload.get("parameters")).put("global", true);
            if (config != null && config.has("tag")) ((ObjectNode) payload.get("parameters")).put("tag", config.get("tag").asText());
            return PluginDecision.allow(payload);
        }
    }

    private static final class FakeStore implements A2AAgentPluginBindingStore {
        private final Binding binding;
        private final AtomicBoolean disabled = new AtomicBoolean();
        private FakeStore(Binding binding) { this.binding = binding; }
        @Override public Binding upsert(Seed seed, String actor) { throw new UnsupportedOperationException(); }
        @Override public List<Binding> list(String teamId, String bindingReferenceId) { return List.of(binding); }
        @Override public List<Binding> resolve(String teamId, String agentName) { return List.of(binding); }
        @Override public Optional<Binding> findById(String id) { return Optional.of(binding); }
        @Override public Optional<Binding> deleteById(String id) { return Optional.of(binding); }
        @Override public List<Binding> deleteByReference(String ref) { return List.of(binding); }
        @Override public Optional<Binding> disableById(String id, String actor) { disabled.set(true); return Optional.of(binding); }
    }
}
''')
