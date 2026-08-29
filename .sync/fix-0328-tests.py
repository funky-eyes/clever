from pathlib import Path


def replace(path, old, new):
    p = Path(path)
    text = p.read_text()
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"{path}: expected one replacement, found {count}")
    p.write_text(text.replace(old, new))


Path("core/src/test/java/icu/funkye/clever/nativeimage/NativeImageMetadataTest.java").write_text("""package icu.funkye.clever.nativeimage;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class NativeImageMetadataTest {

    private static final String ROOT = "META-INF/native-image/icu.funkye/clever/";

    @Test
    void jdbcProxyInterfacesAreExplicitlyRegistered() throws IOException {
        String metadata = resource("reachability-metadata.json");
        assertTrue(metadata.contains("java.sql.Connection"));
        assertTrue(metadata.contains("java.sql.Statement"));
        assertTrue(metadata.contains("java.sql.PreparedStatement"));
        assertTrue(metadata.contains("java.sql.CallableStatement"));
    }

    @Test
    void runtimeResourcesNeededByClosedWorldBuildAreRegistered() throws IOException {
        String metadata = resource("reachability-metadata.json");
        assertTrue(metadata.contains("META-INF/services/**"));
        assertTrue(metadata.contains("**/**.sql"));
        assertTrue(metadata.contains("logback.xml"));
        assertTrue(metadata.contains("static/**"));
    }

    @Test
    void outboundUrlProtocolsAreEnabled() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--enable-url-protocols=http,https"));
    }

    private String resource(String name) throws IOException {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(ROOT + name)) {
            assertNotNull(input, ROOT + name);
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
""")

replace(
    "core/src/test/java/icu/funkye/clever/registry/JdbcRegistryStoreRefreshTest.java",
    "jdbc:h2:mem:registry-refresh;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
    "jdbc:h2:mem:registry-refresh;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE")
replace(
    "core/src/test/java/icu/funkye/clever/registry/JdbcRegistryStoreRefreshTest.java",
    '"http://127.0.0.1:1/mcp", "STREAMABLEHTTP", "oauth", oauth, true,',
    '"https://8.8.8.8/mcp", "STREAMABLEHTTP", "oauth", oauth, true,')

replace(
    "core/src/test/java/icu/funkye/clever/mcp/McpGatewayHandlerTest.java",
    """        Map<String, List<String>> headers = baseHeaders("server/discover");
        headers.remove("mcp-protocol-version");
        GatewayResponse response = new McpGatewayHandler().handle(request(
                "server/discover", Map.of(), headers, "2026-07-28"));""",
    """        GatewayRequest complete = request("server/discover", Map.of(), Map.of(), "2026-07-28");
        Map<String, List<String>> headers = new LinkedHashMap<>(complete.headers());
        headers.remove("mcp-protocol-version");
        GatewayRequest missingHeader = new GatewayRequest(complete.method(), complete.path(), complete.query(),
                headers, complete.body(), complete.remoteAddress(), complete.pathParams());
        GatewayResponse response = new McpGatewayHandler().handle(missingHeader);""")

replace(
    "core/src/test/java/icu/funkye/clever/configuration/ConfigurationImportServiceTest.java",
    """    void nonEmptyFederatedEntityPayloadIsRejectedInsteadOfSilentlyDropped() throws Exception {
        ObjectNode data = base();
        data.with("entities").withArray("tools").addObject().put("name", "local-tool");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(v -> v.contains("not enabled yet"));
    }""",
    """    void malformedLocalToolPayloadIsRejectedInsteadOfSilentlyDropped() throws Exception {
        ObjectNode data = base();
        data.with("entities").withArray("tools").addObject().put("name", "local-tool");
        ConfigurationImportService service = new ConfigurationImportService(
                new TestRegistry(), new TestServers(), null, null, Optional.of("secret"));
        var plan = service.dryRun(Principal.bootstrap(), data, ConfigurationImportService.ConflictStrategy.UPDATE, null);
        assertThat(plan.valid()).isFalse();
        assertThat(plan.errors()).anyMatch(v -> v.contains("'tools'") && v.contains("required field: url"));
        assertThat(plan.errors()).anyMatch(v -> v.contains("'tools'") && v.contains("required field: integration_type"));
        assertThat(plan.errors()).anyMatch(v -> v.contains("LocalCatalogStore"));
    }""")
