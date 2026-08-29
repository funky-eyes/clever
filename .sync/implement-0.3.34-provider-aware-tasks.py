from pathlib import Path

# TaskBinding: add provider identity while preserving the complete old constructor signature.
path = Path('core/src/main/java/icu/funkye/clever/tasks/TaskBinding.java')
text = path.read_text()
old = '''package icu.funkye.clever.tasks;\n\nimport icu.funkye.clever.registry.Visibility;\n\n/** Durable local capability handle for an upstream Tasks-extension task. */\npublic record TaskBinding(\n        String id,\n        String gatewayId,\n        String upstreamTaskId,\n        String creatorSubject,\n        String sourceMethod,\n        String sourceName,\n        String sourceEntityId,\n        String requiredPermission,\n        Visibility visibility,\n        String teamId,\n        String ownerId,\n        String serverId,\n        long createdAt,\n        Long expiresAt,\n        long updatedAt,\n        Long pollIntervalMs,\n        Long nextPollAt,\n        String statusFingerprint,\n        String pollLeaseOwner,\n        Long pollLeaseUntil) {\n}\n'''
new = '''package icu.funkye.clever.tasks;\n\nimport icu.funkye.clever.registry.Visibility;\nimport java.util.Locale;\nimport java.util.Set;\n\n/** Durable local capability handle for an asynchronous provider task. */\npublic record TaskBinding(\n        String id,\n        String providerType,\n        String gatewayId,\n        String upstreamTaskId,\n        String creatorSubject,\n        String sourceMethod,\n        String sourceName,\n        String sourceEntityId,\n        String requiredPermission,\n        Visibility visibility,\n        String teamId,\n        String ownerId,\n        String serverId,\n        long createdAt,\n        Long expiresAt,\n        long updatedAt,\n        Long pollIntervalMs,\n        Long nextPollAt,\n        String statusFingerprint,\n        String pollLeaseOwner,\n        Long pollLeaseUntil) {\n    public static final String PROVIDER_MCP_GATEWAY = "mcp_gateway";\n    public static final String PROVIDER_GRPC = "grpc";\n    private static final Set<String> PROVIDERS = Set.of(PROVIDER_MCP_GATEWAY, PROVIDER_GRPC);\n\n    public TaskBinding {\n        if (id == null || id.isBlank()) throw new IllegalArgumentException("Task id is required");\n        providerType = providerType == null || providerType.isBlank()\n                ? PROVIDER_MCP_GATEWAY : providerType.trim().toLowerCase(Locale.ROOT);\n        if (!PROVIDERS.contains(providerType)) {\n            throw new IllegalArgumentException("Unsupported task provider type: " + providerType);\n        }\n        if (gatewayId == null || gatewayId.isBlank()) throw new IllegalArgumentException("Task provider id is required");\n        if (upstreamTaskId == null || upstreamTaskId.isBlank()) throw new IllegalArgumentException("Provider task id is required");\n        if (requiredPermission == null || requiredPermission.isBlank()) {\n            throw new IllegalArgumentException("Task required permission is required");\n        }\n        if (visibility == null) throw new IllegalArgumentException("Task visibility is required");\n    }\n\n    /** Backward-compatible constructor for the existing MCP gateway Tasks extension. */\n    public TaskBinding(String id, String gatewayId, String upstreamTaskId, String creatorSubject,\n                       String sourceMethod, String sourceName, String sourceEntityId, String requiredPermission,\n                       Visibility visibility, String teamId, String ownerId, String serverId, long createdAt,\n                       Long expiresAt, long updatedAt, Long pollIntervalMs, Long nextPollAt,\n                       String statusFingerprint, String pollLeaseOwner, Long pollLeaseUntil) {\n        this(id, PROVIDER_MCP_GATEWAY, gatewayId, upstreamTaskId, creatorSubject, sourceMethod, sourceName,\n                sourceEntityId, requiredPermission, visibility, teamId, ownerId, serverId, createdAt, expiresAt,\n                updatedAt, pollIntervalMs, nextPollAt, statusFingerprint, pollLeaseOwner, pollLeaseUntil);\n    }\n\n    /** Provider-neutral aliases; legacy component names remain for source/storage compatibility. */\n    public String providerId() { return gatewayId; }\n    public String providerTaskId() { return upstreamTaskId; }\n}\n'''
if text != old:
    raise SystemExit('TaskBinding baseline mismatch')
path.write_text(new)

# JDBC store: persist provider identity, but fail closed for non-MCP tasks until provider-neutral persistence lands.
path = Path('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcTaskStore.java')
text = path.read_text()
old = '''    public TaskBinding create(TaskBinding value) throws Exception {\n        String sql = """\n                INSERT INTO clever_task_binding\n                (id,gateway_id,upstream_task_id_enc,creator_subject,source_method,source_name,source_entity_id,\n                 required_permission,visibility,team_id,owner_id,server_id,created_at,expires_at,updated_at,\n                 poll_interval_ms,next_poll_at,status_fingerprint,poll_lease_owner,poll_lease_until)\n                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)\n                """;\n'''
new = '''    public TaskBinding create(TaskBinding value) throws Exception {\n        if (!TaskBinding.PROVIDER_MCP_GATEWAY.equals(value.providerType())) {\n            throw new IllegalArgumentException(\n                    "Legacy clever_task_binding routing columns only support mcp_gateway tasks");\n        }\n        String sql = """\n                INSERT INTO clever_task_binding\n                (id,provider_type,gateway_id,upstream_task_id_enc,creator_subject,source_method,source_name,source_entity_id,\n                 required_permission,visibility,team_id,owner_id,server_id,created_at,expires_at,updated_at,\n                 poll_interval_ms,next_poll_at,status_fingerprint,poll_lease_owner,poll_lease_until)\n                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)\n                """;\n'''
if old not in text:
    raise SystemExit('JdbcTaskStore create anchor mismatch')
text = text.replace(old, new, 1)
old = '''            ps.setString(i++, value.id());\n            ps.setString(i++, value.gatewayId());\n            ps.setString(i++, secretCipher.encrypt(value.upstreamTaskId()));\n'''
new = '''            ps.setString(i++, value.id());\n            ps.setString(i++, value.providerType());\n            ps.setString(i++, value.gatewayId());\n            ps.setString(i++, secretCipher.encrypt(value.upstreamTaskId()));\n'''
if old not in text:
    raise SystemExit('JdbcTaskStore bind anchor mismatch')
text = text.replace(old, new, 1)
old = '''        return new TaskBinding(\n                rs.getString("id"), rs.getString("gateway_id"),\n                secretCipher.decrypt(rs.getString("upstream_task_id_enc")),\n'''
new = '''        return new TaskBinding(\n                rs.getString("id"), rs.getString("provider_type"), rs.getString("gateway_id"),\n                secretCipher.decrypt(rs.getString("upstream_task_id_enc")),\n'''
if old not in text:
    raise SystemExit('JdbcTaskStore read anchor mismatch')
text = text.replace(old, new, 1)
path.write_text(text)

# Existing MCP Task proxy must never route a future provider task as a gateway task.
path = Path('core/src/main/java/icu/funkye/clever/tasks/TaskProxyService.java')
text = path.read_text()
old = '''        TaskBinding binding = tasks.get(idNode.asText())\n                .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));\n        if (!Objects.equals(binding.serverId(), serverId)) {\n'''
new = '''        TaskBinding binding = tasks.get(idNode.asText())\n                .orElseThrow(() -> new McpServiceException(-32602, "Task not found"));\n        if (!TaskBinding.PROVIDER_MCP_GATEWAY.equals(binding.providerType())) {\n            // Provider-owned tasks must be dispatched by their provider runtime. Never reinterpret a\n            // gRPC/local task routing id as an MCP Gateway id.\n            throw new McpServiceException(-32602, "Task not found");\n        }\n        if (!Objects.equals(binding.serverId(), serverId)) {\n'''
if old not in text:
    raise SystemExit('TaskProxyService authorization anchor mismatch')
text = text.replace(old, new, 1)
path.write_text(text)

# Portable migration: existing rows default to mcp_gateway; new installations get the column in base DDL too.
path = Path('core/src/main/java/icu/funkye/clever/persistence/JdbcSchemaMigrator.java')
text = path.read_text()
old = '''                        new JdbcMigration(5, "durable audit archive receipts",\n                                JdbcSchemaMigrator.this::createAuditArchiveReceiptTable));\n'''
new = '''                        new JdbcMigration(5, "durable audit archive receipts",\n                                JdbcSchemaMigrator.this::createAuditArchiveReceiptTable),\n                        new JdbcMigration(6, "provider-aware task bindings", connection ->\n                                ensureColumn(connection, "clever_task_binding", "provider_type",\n                                        "VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway'")));\n'''
if old not in text:
    raise SystemExit('migration list anchor mismatch')
text = text.replace(old, new, 1)
old = '''                CREATE TABLE IF NOT EXISTS clever_task_binding (\n                  id VARCHAR(36) PRIMARY KEY,\n                  gateway_id VARCHAR(36) NOT NULL,\n'''
new = '''                CREATE TABLE IF NOT EXISTS clever_task_binding (\n                  id VARCHAR(36) PRIMARY KEY,\n                  provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',\n                  gateway_id VARCHAR(36) NOT NULL,\n'''
if old not in text:
    raise SystemExit('task DDL anchor mismatch')
text = text.replace(old, new, 1)
path.write_text(text)

# JDBC task tests: old constructor defaults correctly; non-MCP writes fail closed under legacy FK-backed storage.
path = Path('core/src/test/java/icu/funkye/clever/tasks/JdbcTaskStoreLeaseTest.java')
text = path.read_text()
text = text.replace('import static org.assertj.core.api.Assertions.assertThat;\n',
                    'import static org.assertj.core.api.Assertions.assertThat;\nimport static org.assertj.core.api.Assertions.assertThatThrownBy;\n', 1)
old = '''                    CREATE TABLE clever_task_binding (\n                      id VARCHAR(36) PRIMARY KEY, gateway_id VARCHAR(36) NOT NULL, upstream_task_id_enc TEXT NOT NULL,\n'''
new = '''                    CREATE TABLE clever_task_binding (\n                      id VARCHAR(36) PRIMARY KEY, provider_type VARCHAR(32) NOT NULL DEFAULT 'mcp_gateway',\n                      gateway_id VARCHAR(36) NOT NULL, upstream_task_id_enc TEXT NOT NULL,\n'''
if old not in text:
    raise SystemExit('JdbcTaskStoreLeaseTest DDL anchor mismatch')
text = text.replace(old, new, 1)
anchor = '''    @Test\n    void failedPollReleasesOnlyOwnedLeaseAndSchedulesRetry() throws Exception {\n'''
insert = '''    @Test\n    void providerIdentityDefaultsToMcpAndLegacyStorageRejectsGrpcTasks() throws Exception {\n        TaskBinding existing = store.get("task-1").orElseThrow();\n        assertThat(existing.providerType()).isEqualTo(TaskBinding.PROVIDER_MCP_GATEWAY);\n        assertThat(existing.providerId()).isEqualTo("gateway-1");\n        assertThat(existing.providerTaskId()).isEqualTo("upstream-1");\n\n        TaskBinding grpc = new TaskBinding("task-2", TaskBinding.PROVIDER_GRPC, "grpc-service-1", "stream-1",\n                "user-1", "tools/call", "streaming-demo", "grpc-service-1", "grpc.invoke",\n                Visibility.PRIVATE, null, "user-1", null, 100, null, 100, null, null, null, null, null);\n        assertThatThrownBy(() -> store.create(grpc))\n                .isInstanceOf(IllegalArgumentException.class)\n                .hasMessageContaining("only support mcp_gateway tasks");\n    }\n\n'''
if anchor not in text:
    raise SystemExit('JdbcTaskStoreLeaseTest method anchor mismatch')
text = text.replace(anchor, insert + anchor, 1)
path.write_text(text)

# Schema tests: verify column exists on both dialect paths and migration history advances to v6.
path = Path('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
text = path.read_text()
old = '''        assertAuditArchiveReceiptSchema(ds);\n        assertMigrationHistory(ds);\n'''
new = '''        assertAuditArchiveReceiptSchema(ds);\n        assertProviderAwareTaskBinding(ds);\n        assertMigrationHistory(ds);\n'''
if text.count(old) != 2:
    raise SystemExit(f'expected two dialect assertion anchors, found {text.count(old)}')
text = text.replace(old, new)
old = '''            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(5);\n            assertThat(rs.next()).isFalse();\n'''
new = '''            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(5);\n            assertThat(rs.next()).isTrue();\n            assertThat(rs.getInt(1)).isEqualTo(6);\n            assertThat(rs.next()).isFalse();\n'''
if old not in text:
    raise SystemExit('migration history anchor mismatch')
text = text.replace(old, new, 1)
anchor = '''    private static void assertAuditArchiveReceiptSchema(DataSource ds) throws Exception {\n'''
insert = '''    private static void assertProviderAwareTaskBinding(DataSource ds) throws Exception {\n        try (Connection c = ds.getConnection(); Statement s = c.createStatement();\n             ResultSet rs = s.executeQuery("SELECT provider_type FROM clever_task_binding WHERE 1=0")) {\n            assertThat(rs.getMetaData().getColumnCount()).isEqualTo(1);\n        }\n    }\n\n'''
if anchor not in text:
    raise SystemExit('schema helper anchor mismatch')
text = text.replace(anchor, insert + anchor, 1)
path.write_text(text)
