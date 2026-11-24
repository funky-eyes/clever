package icu.funkye.clever.persistence;

import icu.funkye.clever.localcatalog.LocalCatalogBatchStore;
import icu.funkye.clever.localcatalog.LocalPromptRecord;
import icu.funkye.clever.localcatalog.LocalResourceRecord;
import icu.funkye.clever.localcatalog.LocalToolRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLocalCatalogStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.security.SecretCipher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcLocalCatalogStoreTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void localCatalogUsesIndependentMigrationModuleExactHashesAndEncryptedSecrets() throws Exception {
        DataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:local_catalog;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new LocalCatalogJdbcModule())).migrate();
        SecretCipher cipher =
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        JdbcLocalCatalogStore store = new JdbcLocalCatalogStore(ds, cipher);

        var headers = JSON.createObjectNode().put("X-API-Key", "secret-header");
        var auth = JSON.createObjectNode().put("token", "secret-token");
        var toolExtensions = JSON.createObjectNode();
        toolExtensions
                .putObject("io.modelcontextprotocol/ui")
                .putArray("audience")
                .add("app");
        long now = 10L;
        LocalToolRecord upper = new LocalToolRecord(
                "t1",
                "CaseTool",
                "Case Tool",
                "https://example.test/tool/{id}",
                "POST",
                "local",
                headers,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                toolExtensions,
                null,
                JSON.createArrayNode(),
                "bearer",
                auth,
                null,
                5_000L,
                "https://example.test",
                "/tool/{id}",
                JSON.createObjectNode().put("q", "query"),
                JSON.createObjectNode().put("requestId", "X-Request-Id"),
                JSON.createObjectNode().put("session", "sid"),
                "json",
                "body",
                "application/json",
                true,
                JSON.createArrayNode().add("example.test"),
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now,
                0L);
        LocalToolRecord lower = new LocalToolRecord(
                "t2",
                "casetool",
                null,
                "https://example.test/tool2",
                "POST",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                null,
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now,
                0L);
        store.createTool(upper);
        store.createTool(lower);

        assertThat(store.findToolByName("CaseTool"))
                .get()
                .extracting(LocalToolRecord::id)
                .isEqualTo("t1");
        assertThat(store.findToolByName("casetool"))
                .get()
                .extracting(LocalToolRecord::id)
                .isEqualTo("t2");
        assertThat(store.findToolByName("CASETOOL")).isEmpty();
        LocalToolRecord loaded = store.getTool("t1").orElseThrow();
        assertThat(loaded.headers().path("X-API-Key").asText()).isEqualTo("secret-header");
        assertThat(loaded.baseUrl()).isEqualTo("https://example.test");
        assertThat(loaded.pathTemplate()).isEqualTo("/tool/{id}");
        assertThat(loaded.queryMapping().path("q").asText()).isEqualTo("query");
        assertThat(loaded.headerMapping().path("requestId").asText()).isEqualTo("X-Request-Id");
        assertThat(loaded.cookieMapping().path("session").asText()).isEqualTo("sid");
        assertThat(loaded.bodyMode()).isEqualTo("json");
        assertThat(loaded.bodyArgument()).isEqualTo("body");
        assertThat(loaded.bodyContentType()).isEqualTo("application/json");
        assertThat(loaded.allowlist().get(0).asText()).isEqualTo("example.test");
        assertThat(loaded.exposePassthrough()).isTrue();
        assertThat(loaded.extensionMetadata()
                        .at("/io.modelcontextprotocol~1ui/audience/0")
                        .asText())
                .isEqualTo("app");

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs =
                        s.executeQuery("SELECT headers_enc,auth_config_enc FROM clever_local_tool WHERE id='t1'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString(1)).startsWith("v2:").doesNotContain("secret-header");
            assertThat(rs.getString(2)).startsWith("v2:").doesNotContain("secret-token");
        }

        LocalToolRecord changed = new LocalToolRecord(
                "t1",
                "CaseTool",
                "Changed",
                upper.url(),
                upper.requestType(),
                upper.description(),
                upper.headers(),
                upper.inputSchema(),
                upper.outputSchema(),
                upper.annotations(),
                upper.extensionMetadata(),
                upper.jsonPathFilter(),
                upper.tags(),
                upper.authType(),
                upper.authConfig(),
                upper.rateLimit(),
                upper.timeoutMs(),
                upper.baseUrl(),
                upper.pathTemplate(),
                upper.queryMapping(),
                upper.headerMapping(),
                upper.cookieMapping(),
                upper.bodyMode(),
                upper.bodyArgument(),
                upper.bodyContentType(),
                upper.exposePassthrough(),
                upper.allowlist(),
                upper.pluginChainPre(),
                upper.pluginChainPost(),
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now + 1,
                0L);
        assertThat(store.updateTool(changed, 0L).version()).isEqualTo(1L);
        assertThatThrownBy(() -> store.updateTool(changed, 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("version conflict");

        LocalToolRecord atomicFirst = simpleTool("t3", "AtomicFirst", now);
        LocalToolRecord duplicateName = simpleTool("t4", "CaseTool", now);
        assertThatThrownBy(() -> store.writeToolsAtomically(List.of(
                        LocalCatalogBatchStore.ToolWrite.create(atomicFirst),
                        LocalCatalogBatchStore.ToolWrite.create(duplicateName))))
                .isInstanceOf(Exception.class);
        assertThat(store.getTool("t3")).isEmpty();
        assertThat(store.getTool("t4")).isEmpty();
        assertThat(store.findToolByName("CaseTool"))
                .get()
                .extracting(LocalToolRecord::id)
                .isEqualTo("t1");

        String longUri = "https://example.test/resource/" + "x".repeat(5_000);
        var resourceExtensions = JSON.createObjectNode();
        resourceExtensions
                .putObject("io.modelcontextprotocol/ui")
                .putObject("csp")
                .putArray("resourceDomains")
                .add("https://cdn.example.test");
        LocalResourceRecord resource = new LocalResourceRecord(
                "r1",
                longUri,
                "Long",
                null,
                "text/plain",
                "hello",
                resourceExtensions,
                JSON.createArrayNode(),
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now,
                0L);
        store.createResource(resource);
        assertThat(store.findResourceByUri(longUri))
                .get()
                .extracting(LocalResourceRecord::id)
                .isEqualTo("r1");
        assertThat(store.getResource("r1")
                        .orElseThrow()
                        .extensionMetadata()
                        .at("/io.modelcontextprotocol~1ui/csp/resourceDomains/0")
                        .asText())
                .isEqualTo("https://cdn.example.test");

        LocalPromptRecord prompt = new LocalPromptRecord(
                "p1",
                "PromptA",
                "Prompt A",
                null,
                "Hello {{name}}",
                JSON.createArrayNode(),
                JSON.createArrayNode(),
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now,
                0L);
        store.createPrompt(prompt);
        assertThat(store.findPromptByName("PromptA"))
                .get()
                .extracting(LocalPromptRecord::id)
                .isEqualTo("p1");

        try (Connection c = ds.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT COUNT(*) FROM clever_schema_migration WHERE module_id='local_catalog'")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isEqualTo(4);
        }
    }

    private static LocalToolRecord simpleTool(String id, String name, long now) {
        return new LocalToolRecord(
                id,
                name,
                null,
                "https://example.test/" + id,
                "GET",
                null,
                null,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                JSON.createArrayNode(),
                null,
                null,
                null,
                null,
                true,
                Visibility.PRIVATE,
                null,
                "u1",
                now,
                now,
                0L);
    }

    private record DriverManagerDataSource(String url) implements DataSource {
        @Override
        public Connection getConnection() throws SQLException {
            return DriverManager.getConnection(url, "sa", "");
        }

        @Override
        public Connection getConnection(String username, String password) throws SQLException {
            return DriverManager.getConnection(url, username, password);
        }

        @Override
        public PrintWriter getLogWriter() {
            return DriverManager.getLogWriter();
        }

        @Override
        public void setLogWriter(PrintWriter out) {
            DriverManager.setLogWriter(out);
        }

        @Override
        public void setLoginTimeout(int seconds) {
            DriverManager.setLoginTimeout(seconds);
        }

        @Override
        public int getLoginTimeout() {
            return DriverManager.getLoginTimeout();
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }

        @Override
        public <T> T unwrap(Class<T> iface) throws SQLException {
            throw new SQLException("not a wrapper");
        }

        @Override
        public boolean isWrapperFor(Class<?> iface) {
            return false;
        }
    }
}
