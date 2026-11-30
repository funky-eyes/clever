package icu.funkye.clever.registry;

import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.mcp.McpServiceException;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JdbcRegistryStoreRefreshTest {
    @Test
    void staticCredentialIsEncryptedAtRestAndRoundTripsOnlyThroughStore() throws Exception {
        String secret = "catalog-super-secret-token";
        GatewayRecord gateway = new GatewayRecord(
                "credential-gateway",
                "credential-gateway",
                "https://8.8.8.8/mcp",
                "streamable-http",
                "static-bearer",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "owner-1",
                Map.of("Authorization", "Bearer " + secret),
                List.of(),
                10,
                10,
                0,
                0,
                0,
                0);
        store.createGateway(gateway);

        String raw;
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement("SELECT add_headers_enc FROM clever_gateway WHERE id=?")) {
            ps.setString(1, gateway.id());
            try (ResultSet rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                raw = rs.getString(1);
            }
        }
        assertThat(raw).isNotBlank().doesNotContain(secret).doesNotContain("Bearer " + secret);
        GatewayRecord loaded = store.getGateway(gateway.id()).orElseThrow();
        assertThat(loaded.authType()).isEqualTo("static-bearer");
        assertThat(loaded.addHeaders()).containsEntry("Authorization", "Bearer " + secret);
    }

    @Test
    void previewGatewayMetadataNeverDecryptsUpstreamCredentialsOrHeaders() throws Exception {
        GatewayRecord gateway = new GatewayRecord(
                "preview-secret-projection",
                "preview-secret",
                "https://private.example.test/mcp",
                "streamable-http",
                "static-bearer",
                null,
                true,
                Visibility.PRIVATE,
                null,
                "owner-1",
                Map.of("Authorization", "Bearer secret-value"),
                List.of(),
                10L,
                10L,
                0L,
                0,
                0,
                0);
        store.createGateway(gateway);

        // Deliberately make both encrypted fields unreadable. A full Gateway
        // hydration fails; the metadata-only Preview SQL must not touch either.
        try (Connection c = dataSource.getConnection();
                var ps = c.prepareStatement(
                        "UPDATE clever_gateway SET oauth_config_enc=?,add_headers_enc=? WHERE id=?")) {
            ps.setString(1, "invalid-oauth-envelope");
            ps.setString(2, "invalid-header-envelope");
            ps.setString(3, gateway.id());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
        assertThatThrownBy(() -> store.getGateway(gateway.id()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("secret envelope");

        GatewayPreviewMetadata preview =
                store.getGatewayPreviewMetadata(gateway.id()).orElseThrow();
        assertThat(preview.id()).isEqualTo(gateway.id());
        assertThat(preview.name()).isEqualTo(gateway.name());
        assertThat(preview.enabled()).isTrue();
        assertThat(preview.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(preview.ownerId()).isEqualTo("owner-1");
        assertThat(preview.version()).isEqualTo(0L);
        assertThat(store.getGatewayPreviewMetadata("absent-gateway")).isEmpty();
    }

    @Test
    void directProxyModeRoundTripsAndUsesNonSecretPreviewMetadata() throws Exception {
        GatewayRecord gateway = new GatewayRecord(
                "mode-proxy",
                "mode-proxy",
                "https://example.test/mcp",
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                "owner-1",
                Map.of(),
                List.of(),
                1L,
                1L,
                0L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
        store.createGateway(gateway);
        assertThat(store.getGateway(gateway.id()).orElseThrow().mode()).isEqualTo(GatewayMode.DIRECT_PROXY);
        GatewayPreviewMetadata metadata =
                store.getGatewayPreviewMetadata(gateway.id()).orElseThrow();
        assertThat(metadata.mode()).isEqualTo(GatewayMode.DIRECT_PROXY);
        assertThat(metadata.name()).isEqualTo(gateway.name());
        GatewayRecord incompatibleLegacyUpdate = new GatewayRecord(
                gateway.id(),
                gateway.name(),
                gateway.url(),
                gateway.transport(),
                gateway.authType(),
                gateway.oauthConfig(),
                gateway.enabled(),
                gateway.visibility(),
                gateway.teamId(),
                gateway.ownerId(),
                gateway.addHeaders(),
                gateway.removeHeaders(),
                gateway.createdAt(),
                gateway.updatedAt() + 1,
                gateway.version(),
                gateway.toolCount(),
                gateway.promptCount(),
                gateway.resourceCount());
        assertThatThrownBy(() -> store.updateGateway(incompatibleLegacyUpdate))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("mode cannot be changed");
        assertThat(store.getGateway(gateway.id()).orElseThrow().mode()).isEqualTo(GatewayMode.DIRECT_PROXY);
    }

    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private HikariDataSource dataSource;
    private JdbcRegistryStore store;

    @BeforeEach
    void setUp() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:registry-refresh;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        config.setPassword("");
        config.setMaximumPoolSize(2);
        dataSource = new HikariDataSource(config);
        new JdbcSchemaMigrator(dataSource, StandardDatabaseDialect.POSTGRESQL).migrate();
        store = new JdbcRegistryStore(
                dataSource,
                SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32]))));
    }

    @AfterEach
    void tearDown() {
        if (dataSource != null) dataSource.close();
    }

    @Test
    void missingReferencedFederatedChildrenBecomeStableTombstonesAndRecoverInPlace() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        ToolRecord tool = tool("Referenced tool", 100, 100, 1);
        ResourceRecord resource = resource("resource-1", "demo://one", 100, 100, 1);
        PromptRecord prompt = prompt("prompt-1", "hello", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));
        createServerAssociations(tool.id(), resource.id(), prompt.id());

        store.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());

        ToolRecord tombstonedTool = store.getTool(tool.id()).orElseThrow();
        ResourceRecord tombstonedResource = store.getResource(resource.id()).orElseThrow();
        PromptRecord tombstonedPrompt = store.getPrompt(prompt.id()).orElseThrow();

        assertThat(tombstonedTool.enabled()).isFalse();
        assertThat(tombstonedTool.version()).isEqualTo(tool.version() + 1);
        assertThat(tombstonedResource.enabled()).isFalse();
        assertThat(tombstonedResource.version()).isEqualTo(resource.version() + 1);
        assertThat(tombstonedPrompt.enabled()).isFalse();
        assertThat(tombstonedPrompt.version()).isEqualTo(prompt.version() + 1);
        assertThat(serverAssociationCount()).isEqualTo(3);

        store.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());

        assertThat(store.getTool(tool.id()).orElseThrow().version()).isEqualTo(tombstonedTool.version());
        assertThat(store.getResource(resource.id()).orElseThrow().version()).isEqualTo(tombstonedResource.version());
        assertThat(store.getPrompt(prompt.id()).orElseThrow().version()).isEqualTo(tombstonedPrompt.version());

        ToolRecord recoveredTool = new ToolRecord(
                tool.id(),
                tool.gatewayId(),
                tool.name(),
                "Recovered tool",
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations(),
                tool.meta(),
                tool.descriptor(),
                true,
                tool.visibility(),
                tool.teamId(),
                tool.ownerId(),
                tool.createdAt(),
                500,
                tool.version());
        ResourceRecord recoveredResource = new ResourceRecord(
                resource.id(),
                resource.gatewayId(),
                resource.uri(),
                resource.name(),
                resource.description(),
                resource.mimeType(),
                resource.meta(),
                resource.descriptor(),
                true,
                resource.visibility(),
                resource.teamId(),
                resource.ownerId(),
                resource.createdAt(),
                500,
                resource.version());
        PromptRecord recoveredPrompt = new PromptRecord(
                prompt.id(),
                prompt.gatewayId(),
                prompt.name(),
                prompt.description(),
                prompt.arguments(),
                prompt.meta(),
                prompt.descriptor(),
                true,
                prompt.visibility(),
                prompt.teamId(),
                prompt.ownerId(),
                prompt.createdAt(),
                500,
                prompt.version());

        store.replaceSnapshot(
                gateway.id(), List.of(recoveredTool), List.of(recoveredResource), List.of(recoveredPrompt));

        assertThat(store.getTool(tool.id()).orElseThrow().enabled()).isTrue();
        assertThat(store.getTool(tool.id()).orElseThrow().version()).isEqualTo(tombstonedTool.version() + 1);
        assertThat(store.getResource(resource.id()).orElseThrow().enabled()).isTrue();
        assertThat(store.getResource(resource.id()).orElseThrow().version())
                .isEqualTo(tombstonedResource.version() + 1);
        assertThat(store.getPrompt(prompt.id()).orElseThrow().enabled()).isTrue();
        assertThat(store.getPrompt(prompt.id()).orElseThrow().version()).isEqualTo(tombstonedPrompt.version() + 1);
        assertThat(serverAssociationCount()).isEqualTo(3);

        // If the upstream removes them again they become tombstones once more while referenced.
        store.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());
        assertThat(store.getTool(tool.id()).orElseThrow().enabled()).isFalse();
        assertThat(store.getResource(resource.id()).orElseThrow().enabled()).isFalse();
        assertThat(store.getPrompt(prompt.id()).orElseThrow().enabled()).isFalse();

        removeServerAssociations();
        store.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());

        assertThat(store.getTool(tool.id())).isEmpty();
        assertThat(store.getResource(resource.id())).isEmpty();
        assertThat(store.getPrompt(prompt.id())).isEmpty();
    }

    @Test
    void missingUnreferencedFederatedChildrenArePhysicallyDeleted() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        ToolRecord tool = tool("Unreferenced tool", 100, 100, 1);
        ResourceRecord resource = resource("resource-delete", "demo://delete", 100, 100, 1);
        PromptRecord prompt = prompt("prompt-delete", "delete-me", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));

        store.replaceSnapshot(gateway.id(), List.of(), List.of(), List.of());

        assertThat(store.getTool(tool.id())).isEmpty();
        assertThat(store.getResource(resource.id())).isEmpty();
        assertThat(store.getPrompt(prompt.id())).isEmpty();
    }

    @Test
    void completeFederatedDescriptorsRoundTripAndDescriptorOnlyChangesUpdateInPlace() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        var toolDescriptor = JSON.createObjectNode().put("name", "demo").put("title", "Display title");
        toolDescriptor.putObject("inputSchema").put("type", "object");
        toolDescriptor.putObject("custom").put("threshold", 0.7);
        toolDescriptor.putArray("icons").addObject().put("src", "data:image/png;base64,AQID");

        var resourceDescriptor = JSON.createObjectNode()
                .put("uri", "demo://one")
                .put("name", "one")
                .put("title", "Resource title")
                .put("size", 123);
        resourceDescriptor.putObject("annotations").put("priority", 0.7);
        resourceDescriptor.put("smallLong", 123L);
        resourceDescriptor.put("largeDecimal", new java.math.BigDecimal("12345678901234567890.1234567890123456789"));
        resourceDescriptor.put("exponent", new java.math.BigDecimal("1.234567890123456789E+100"));

        var promptDescriptor = JSON.createObjectNode().put("name", "hello").put("title", "Prompt title");
        promptDescriptor.putArray("arguments").addObject().put("weight", 0.7);

        ToolRecord tool = new ToolRecord(
                "tool-descriptor",
                gateway.id(),
                "demo",
                "demo",
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                toolDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                100,
                100,
                1);
        ResourceRecord resource = new ResourceRecord(
                "resource-descriptor",
                gateway.id(),
                "demo://one",
                "one",
                null,
                null,
                null,
                resourceDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                100,
                100,
                1);
        PromptRecord prompt = new PromptRecord(
                "prompt-descriptor",
                gateway.id(),
                "hello",
                null,
                JSON.createArrayNode(),
                null,
                promptDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                100,
                100,
                1);

        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));

        assertThat(store.getTool(tool.id()).orElseThrow().descriptor().toString())
                .isEqualTo(toolDescriptor.toString());
        assertThat(store.getResource(resource.id()).orElseThrow().descriptor().toString())
                .isEqualTo(resourceDescriptor.toString());
        assertThat(store.getPrompt(prompt.id()).orElseThrow().descriptor().toString())
                .isEqualTo(promptDescriptor.toString());

        // Jackson's persisted exact decimals use DecimalNode, while callers can supply DoubleNode.
        // Identical persisted JSON must not bump entity versions on every refresh.
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));
        assertThat(store.getTool(tool.id()).orElseThrow().version()).isEqualTo(1);
        assertThat(store.getResource(resource.id()).orElseThrow().version()).isEqualTo(1);
        assertThat(store.getPrompt(prompt.id()).orElseThrow().version()).isEqualTo(1);

        var preciseDescriptor = resourceDescriptor.deepCopy();
        ((tools.jackson.databind.node.ObjectNode) preciseDescriptor.get("annotations"))
                .put("priority", new java.math.BigDecimal("0.7000000000000001"));
        ResourceRecord preciseResource = new ResourceRecord(
                resource.id(),
                resource.gatewayId(),
                resource.uri(),
                resource.name(),
                resource.description(),
                resource.mimeType(),
                resource.meta(),
                preciseDescriptor,
                resource.enabled(),
                resource.visibility(),
                resource.teamId(),
                resource.ownerId(),
                resource.createdAt(),
                resource.updatedAt(),
                resource.version());
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(preciseResource), List.of(prompt));
        assertThat(store.getResource(resource.id()).orElseThrow().version()).isEqualTo(2);
        assertThat(store.getResource(resource.id())
                        .orElseThrow()
                        .descriptor()
                        .path("annotations")
                        .path("priority")
                        .decimalValue())
                .isEqualByComparingTo("0.7000000000000001");

        var changedDescriptor = toolDescriptor.deepCopy().put("title", "Changed title");
        ToolRecord descriptorOnlyChange = new ToolRecord(
                tool.id(),
                gateway.id(),
                tool.name(),
                tool.description(),
                tool.inputSchema(),
                tool.outputSchema(),
                tool.annotations(),
                tool.meta(),
                changedDescriptor,
                true,
                Visibility.PUBLIC,
                null,
                null,
                100,
                250,
                1);
        store.replaceSnapshot(gateway.id(), List.of(descriptorOnlyChange), List.of(preciseResource), List.of(prompt));

        ToolRecord persisted = store.getTool(tool.id()).orElseThrow();
        assertThat(persisted.descriptor().path("title").asText()).isEqualTo("Changed title");
        assertThat(persisted.version()).isEqualTo(2);
        assertThat(persisted.updatedAt()).isEqualTo(250);
    }

    @Test
    void authorizationCodeGatewayCreationDefersAnonymousDiscoveryUntilUserConsent() throws Exception {
        var oauth = JSON.createObjectNode();
        oauth.put("grant_type", "authorization_code");
        oauth.put("authorization_url", "https://idp.example/authorize");
        oauth.put("token_url", "https://idp.example/token");
        oauth.put("redirect_uri", "https://clever.example/oauth/callback");
        oauth.put("client_id", "client");
        oauth.put("client_secret", "secret");
        GatewayRecord candidate = new GatewayRecord(
                "oauth-gateway",
                "oauth-gateway",
                "https://8.8.8.8/mcp",
                "STREAMABLEHTTP",
                "oauth",
                oauth,
                true,
                Visibility.PRIVATE,
                null,
                "owner-1",
                Map.of(),
                List.of(),
                10,
                10,
                0,
                0,
                0,
                0);
        GatewayRegistryService registry =
                new GatewayRegistryService(store, new McpUpstreamClient(CleverConfig.fromSystem()));

        GatewayRecord created = registry.createAndRefresh(candidate);

        assertThat(created.id()).isEqualTo("oauth-gateway");
        assertThat(store.getGateway("oauth-gateway")).isPresent();
        assertThat(created.toolCount()).isZero();
        assertThat(registry.refresh("oauth-gateway").id()).isEqualTo("oauth-gateway");
    }

    @Test
    void identicalRefreshPreservesVersionTimestampAndServerAssociation() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());
        createServerAssociation(original.id());

        // Upstream discovery happened later, but the actual protocol-visible entity did not change.
        ToolRecord semanticallyIdentical = tool("Original description", 100, 999, 999);
        store.replaceSnapshot(gateway.id(), List.of(semanticallyIdentical), List.of(), List.of());

        ToolRecord persisted = store.getTool(original.id()).orElseThrow();
        assertThat(persisted.version()).isEqualTo(1);
        assertThat(persisted.updatedAt()).isEqualTo(100);
        assertThat(serverToolAssociationCount()).isEqualTo(1);
    }

    @Test
    void unrelatedGatewayUpdateDoesNotChurnChildAuthorizationVersion() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());

        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord changedUrl = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                "https://new.example.test/mcp",
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                persisted.enabled(),
                persisted.visibility(),
                persisted.teamId(),
                persisted.ownerId(),
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                500,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());
        store.updateGateway(changedUrl);

        ToolRecord child = store.getTool(original.id()).orElseThrow();
        assertThat(child.version()).isEqualTo(1);
        assertThat(child.updatedAt()).isEqualTo(100);
        assertThat(child.visibility()).isEqualTo(Visibility.PUBLIC);
    }

    @Test
    void gatewayAuthorizationChangeRetargetsChildInSameTransaction() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());

        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord privateGateway = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                persisted.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-1",
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                500,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());
        store.updateGateway(privateGateway);

        ToolRecord child = store.getTool(original.id()).orElseThrow();
        assertThat(child.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(child.ownerId()).isEqualTo("owner-1");
        assertThat(child.version()).isEqualTo(2);
        assertThat(child.updatedAt()).isEqualTo(500);
    }

    @Test
    void gatewayVisibilityMutationQueuesOldAndNewScopesAtomically() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("scope-change", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());

        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord narrowed = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                persisted.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-1",
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                500,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());

        GatewayRecord updated = store.updateGatewayAndEnqueueNotifications(narrowed);
        assertThat(updated.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(store.getTool(original.id()).orElseThrow().visibility()).isEqualTo(Visibility.PRIVATE);

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT event_type,visibility,owner_id FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("visibility")).isEqualToIgnoringCase("PUBLIC");
            assertThat(rs.getString("owner_id")).isNull();
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("visibility")).isEqualToIgnoringCase("PRIVATE");
            assertThat(rs.getString("owner_id")).isEqualTo("owner-1");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void gatewayUpdateOutboxFailureRollsBackGatewayAndChildMutation() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("scope-rollback", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());

        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord disabled = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                false,
                persisted.visibility(),
                persisted.teamId(),
                persisted.ownerId(),
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                500,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> store.updateGatewayAndEnqueueNotifications(disabled))
                .isInstanceOf(Exception.class);
        GatewayRecord unchanged = store.getGateway(gateway.id()).orElseThrow();
        assertThat(unchanged.enabled()).isTrue();
        assertThat(unchanged.version()).isEqualTo(persisted.version());
        assertThat(store.getTool(original.id()).orElseThrow().version()).isEqualTo(original.version());
    }

    @Test
    void gatewayScopeMutationRejectsExistingVirtualServerAudienceViolationAtomically() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        ToolRecord tool = tool("Gateway scope tool", 100, 100, 1);
        ResourceRecord resource = resource("gateway-scope-resource", "demo://gateway-scope", 100, 100, 1);
        PromptRecord prompt = prompt("gateway-scope-prompt", "gateway-scope", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));
        createServerAssociations(tool.id(), resource.id(), prompt.id());

        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord narrowed = new GatewayRecord(
                persisted.id(),
                persisted.name(),
                persisted.url(),
                persisted.transport(),
                persisted.authType(),
                persisted.oauthConfig(),
                persisted.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-1",
                persisted.addHeaders(),
                persisted.removeHeaders(),
                persisted.createdAt(),
                500,
                persisted.version(),
                persisted.toolCount(),
                persisted.promptCount(),
                persisted.resourceCount());

        assertThatThrownBy(() -> store.updateGateway(narrowed))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Gateway scope mutation would invalidate Virtual Server association")
                .hasMessageContaining("entity_type=tool")
                .hasMessageContaining("server=server-1");

        GatewayRecord unchangedGateway = store.getGateway(gateway.id()).orElseThrow();
        assertThat(unchangedGateway.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(unchangedGateway.version()).isEqualTo(persisted.version());

        ToolRecord unchangedTool = store.getTool(tool.id()).orElseThrow();
        ResourceRecord unchangedResource = store.getResource(resource.id()).orElseThrow();
        PromptRecord unchangedPrompt = store.getPrompt(prompt.id()).orElseThrow();
        assertThat(unchangedTool.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(unchangedTool.version()).isEqualTo(tool.version());
        assertThat(unchangedResource.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(unchangedResource.version()).isEqualTo(resource.version());
        assertThat(unchangedPrompt.visibility()).isEqualTo(Visibility.PUBLIC);
        assertThat(unchangedPrompt.version()).isEqualTo(prompt.version());
        assertThat(serverAssociationCount()).isEqualTo(3);
    }

    @Test
    void createRefreshFailureDoesNotRollbackConcurrentGatewayUpdate() throws Exception {
        CountDownLatch discoveryStarted = new CountDownLatch(1);
        CountDownLatch releaseDiscovery = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/mcp", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                discoveryStarted.countDown();
                if (!releaseDiscovery.await(5, TimeUnit.SECONDS)) {
                    exchange.sendResponseHeaders(500, -1);
                    return;
                }
                byte[] payload = "{\"not\":\"json-rpc\"}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("content-type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                try {
                    exchange.sendResponseHeaders(500, -1);
                } catch (Exception ignored) {
                }
            } finally {
                exchange.close();
            }
        });
        server.start();

        AtomicReference<Throwable> createFailure = new AtomicReference<>();
        try {
            GatewayRecord candidate = new GatewayRecord(
                    "concurrent-create",
                    "concurrent-create",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                    "STREAMABLEHTTP",
                    "open",
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    Map.of(),
                    List.of(),
                    10,
                    10,
                    0,
                    0,
                    0,
                    0);
            GatewayRegistryService registry = new GatewayRegistryService(store, loopbackClient());

            Thread creator = Thread.ofPlatform().start(() -> {
                try {
                    registry.createAndRefresh(candidate);
                } catch (Throwable failure) {
                    createFailure.set(failure);
                }
            });

            assertThat(discoveryStarted.await(5, TimeUnit.SECONDS)).isTrue();

            GatewayRecord created = store.getGateway(candidate.id()).orElseThrow();
            GatewayRecord concurrentUpdate = new GatewayRecord(
                    created.id(),
                    "concurrent-update-won",
                    created.url(),
                    created.transport(),
                    created.authType(),
                    created.oauthConfig(),
                    created.enabled(),
                    created.visibility(),
                    created.teamId(),
                    created.ownerId(),
                    created.addHeaders(),
                    created.removeHeaders(),
                    created.createdAt(),
                    20,
                    created.version(),
                    created.toolCount(),
                    created.promptCount(),
                    created.resourceCount());
            GatewayRecord updated = store.updateGateway(concurrentUpdate);
            assertThat(updated.version()).isGreaterThan(created.version());

            releaseDiscovery.countDown();
            creator.join(5_000L);
            assertThat(creator.isAlive()).isFalse();
            assertThat(createFailure.get()).isInstanceOf(McpServiceException.class);

            GatewayRecord persisted = store.getGateway(candidate.id()).orElseThrow();
            assertThat(persisted.name()).isEqualTo("concurrent-update-won");
            assertThat(persisted.version()).isEqualTo(updated.version());
        } finally {
            releaseDiscovery.countDown();
            server.stop(0);
        }
    }

    @Test
    void gatewayDeleteRejectsReferencedFederatedChildrenWithoutCascade() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        ToolRecord tool = tool("Gateway delete tool", 100, 100, 1);
        ResourceRecord resource = resource("gateway-delete-resource", "demo://gateway-delete", 100, 100, 1);
        PromptRecord prompt = prompt("gateway-delete-prompt", "gateway-delete", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));
        createServerAssociations(tool.id(), resource.id(), prompt.id());

        GatewayRecord persistedGateway = store.getGateway(gateway.id()).orElseThrow();
        assertThatThrownBy(() -> store.deleteGatewayIfVersion(persistedGateway.id(), persistedGateway.version()))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("Gateway cannot be deleted while Virtual Server references");

        assertThat(store.getGateway(gateway.id())).isPresent();
        assertThat(store.getTool(tool.id())).isPresent();
        assertThat(store.getResource(resource.id())).isPresent();
        assertThat(store.getPrompt(prompt.id())).isPresent();
        assertThat(serverAssociationCount()).isEqualTo(3);
    }

    @Test
    void gatewayDeleteCascadesFederatedChildrenAfterAssociationsAreRemoved() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);

        ToolRecord tool = tool("Gateway cascade tool", 100, 100, 1);
        ResourceRecord resource = resource("gateway-cascade-resource", "demo://gateway-cascade", 100, 100, 1);
        PromptRecord prompt = prompt("gateway-cascade-prompt", "gateway-cascade", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(tool), List.of(resource), List.of(prompt));
        createServerAssociations(tool.id(), resource.id(), prompt.id());
        removeServerAssociations();

        GatewayRecord persistedGateway = store.getGateway(gateway.id()).orElseThrow();
        assertThat(store.deleteGatewayIfVersion(persistedGateway.id(), persistedGateway.version()))
                .isTrue();

        assertThat(store.getGateway(gateway.id())).isEmpty();
        assertThat(store.getTool(tool.id())).isEmpty();
        assertThat(store.getResource(resource.id())).isEmpty();
        assertThat(store.getPrompt(prompt.id())).isEmpty();
        assertThat(serverAssociationCount()).isZero();
    }

    @Test
    void managementGatewayDeleteQueuesThreeRemovalInvalidationsAtomically() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();

        assertThat(store.deleteGatewayIfVersionAndEnqueueNotifications(persisted))
                .isTrue();
        assertThat(store.getGateway(gateway.id())).isEmpty();

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT event_type,server_ids_json FROM clever_notification_outbox ORDER BY id")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("server_ids_json")).isEqualTo("[]");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("RESOURCES_LIST_CHANGED");
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("PROMPTS_LIST_CHANGED");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void internalGatewayRollbackDeleteDoesNotQueueRemovalInvalidations() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();

        assertThat(store.deleteGatewayIfVersion(persisted.id(), persisted.version()))
                .isTrue();
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    @Test
    void gatewayDeleteOutboxFailureRollsBackDelete() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        GatewayRecord persisted = store.getGateway(gateway.id()).orElseThrow();
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        assertThatThrownBy(() -> store.deleteGatewayIfVersionAndEnqueueNotifications(persisted))
                .isInstanceOf(Exception.class);
        assertThat(store.getGateway(gateway.id())).isPresent();
    }

    @Test
    void staleCreateRollbackCannotDeleteConcurrentlyUpdatedGateway() throws Exception {
        GatewayRecord gateway = gateway();
        GatewayRecord created = store.createGateway(gateway);

        GatewayRecord changed = new GatewayRecord(
                created.id(),
                created.name(),
                "https://new.example.test/mcp",
                created.transport(),
                created.authType(),
                created.oauthConfig(),
                created.enabled(),
                created.visibility(),
                created.teamId(),
                created.ownerId(),
                created.addHeaders(),
                created.removeHeaders(),
                created.createdAt(),
                200,
                created.version(),
                created.toolCount(),
                created.promptCount(),
                created.resourceCount());
        GatewayRecord updated = store.updateGateway(changed);
        assertThat(updated.version()).isGreaterThan(created.version());

        assertThat(store.deleteGatewayIfVersion(created.id(), created.version()))
                .isFalse();

        GatewayRecord persisted = store.getGateway(created.id()).orElseThrow();
        assertThat(persisted.version()).isEqualTo(updated.version());
        assertThat(persisted.url()).isEqualTo("https://new.example.test/mcp");
    }

    @Test
    void staleRefreshCannotRestoreChildScopeAfterGatewayAuthorizationChange() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshotIfGatewayVersion(gateway.id(), gateway.version(), List.of(original), List.of(), List.of());

        GatewayRecord beforeScopeChange = store.getGateway(gateway.id()).orElseThrow();
        GatewayRecord privateGateway = new GatewayRecord(
                beforeScopeChange.id(),
                beforeScopeChange.name(),
                beforeScopeChange.url(),
                beforeScopeChange.transport(),
                beforeScopeChange.authType(),
                beforeScopeChange.oauthConfig(),
                beforeScopeChange.enabled(),
                Visibility.PRIVATE,
                null,
                "owner-1",
                beforeScopeChange.addHeaders(),
                beforeScopeChange.removeHeaders(),
                beforeScopeChange.createdAt(),
                500,
                beforeScopeChange.version(),
                beforeScopeChange.toolCount(),
                beforeScopeChange.promptCount(),
                beforeScopeChange.resourceCount());
        GatewayRecord updatedGateway = store.updateGateway(privateGateway);
        assertThat(updatedGateway.version()).isGreaterThan(beforeScopeChange.version());

        ToolRecord stalePublic = new ToolRecord(
                original.id(),
                original.gatewayId(),
                original.name(),
                "stale refresh",
                original.inputSchema(),
                original.outputSchema(),
                original.annotations(),
                original.meta(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                original.createdAt(),
                700,
                original.version());

        assertThatThrownBy(() -> store.replaceSnapshotIfGatewayVersion(
                        gateway.id(), beforeScopeChange.version(), List.of(stalePublic), List.of(), List.of()))
                .isInstanceOf(OptimisticLockException.class)
                .hasMessageContaining("changed during catalog refresh");

        ToolRecord persisted = store.getTool(original.id()).orElseThrow();
        assertThat(persisted.visibility()).isEqualTo(Visibility.PRIVATE);
        assertThat(persisted.ownerId()).isEqualTo("owner-1");
        assertThat(persisted.description()).isEqualTo("Original description");
    }

    @Test
    void refreshMutationAndNotificationOutboxCommitAtomically() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());
        createServerAssociation(original.id());

        GatewayRecord persistedGateway = store.getGateway(gateway.id()).orElseThrow();
        ToolRecord changed = tool("Changed description", 100, 250, 1);
        assertThat(store.replaceSnapshotIfGatewayVersionAndEnqueueNotifications(
                        persistedGateway,
                        persistedGateway.version(),
                        List.of(changed),
                        List.of(),
                        List.of(),
                        true,
                        false,
                        false))
                .isTrue();

        ToolRecord persisted = store.getTool(original.id()).orElseThrow();
        assertThat(persisted.description()).isEqualTo("Changed description");
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery(
                        "SELECT event_type,gateway_id,server_ids_json FROM clever_notification_outbox")) {
            assertThat(rs.next()).isTrue();
            assertThat(rs.getString("event_type")).isEqualTo("TOOLS_LIST_CHANGED");
            assertThat(rs.getString("gateway_id")).isEqualTo(gateway.id());
            assertThat(rs.getString("server_ids_json")).contains("server-1");
            assertThat(rs.next()).isFalse();
        }
    }

    @Test
    void outboxInsertFailureRollsBackRefreshMutation() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());
        GatewayRecord persistedGateway = store.getGateway(gateway.id()).orElseThrow();

        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.execute("DROP TABLE clever_notification_outbox");
        }

        ToolRecord changed = tool("Must roll back", 100, 250, 1);
        assertThatThrownBy(() -> store.replaceSnapshotIfGatewayVersionAndEnqueueNotifications(
                        persistedGateway,
                        persistedGateway.version(),
                        List.of(changed),
                        List.of(),
                        List.of(),
                        true,
                        false,
                        false))
                .isInstanceOf(Exception.class);

        ToolRecord persisted = store.getTool(original.id()).orElseThrow();
        assertThat(persisted.description()).isEqualTo("Original description");
        assertThat(persisted.version()).isEqualTo(original.version());
    }

    @Test
    void changedRefreshUpdatesInPlaceAndPreservesServerAssociation() throws Exception {
        GatewayRecord gateway = gateway();
        store.createGateway(gateway);
        ToolRecord original = tool("Original description", 100, 100, 1);
        store.replaceSnapshot(gateway.id(), List.of(original), List.of(), List.of());
        createServerAssociation(original.id());

        ToolRecord changed = tool("Changed description", 100, 250, 1);
        store.replaceSnapshot(gateway.id(), List.of(changed), List.of(), List.of());

        ToolRecord persisted = store.getTool(original.id()).orElseThrow();
        assertThat(persisted.description()).isEqualTo("Changed description");
        assertThat(persisted.version()).isEqualTo(2);
        assertThat(persisted.updatedAt()).isEqualTo(250);
        assertThat(serverToolAssociationCount()).isEqualTo(1);
    }

    private void createServerAssociation(String toolId) throws Exception {
        createServerAssociations(toolId, null, null);
    }

    private void createServerAssociations(String toolId, String resourceId, String promptId) throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate(
                    "INSERT INTO clever_server(id,name,tags_json,enabled,visibility,created_at,updated_at,version) "
                            + "VALUES ('server-1','server','[]',TRUE,'PUBLIC',1,1,1)");
            if (toolId != null) {
                s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                        + "VALUES ('server-1','tool','" + toolId + "')");
            }
            if (resourceId != null) {
                s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                        + "VALUES ('server-1','resource','" + resourceId + "')");
            }
            if (promptId != null) {
                s.executeUpdate("INSERT INTO clever_server_entity(server_id,entity_type,entity_id) "
                        + "VALUES ('server-1','prompt','" + promptId + "')");
            }
        }
    }

    private int serverToolAssociationCount() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_server_entity "
                        + "WHERE server_id='server-1' AND entity_type='tool'")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private int serverAssociationCount() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM clever_server_entity WHERE server_id='server-1'")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private void removeServerAssociations() throws Exception {
        try (Connection c = dataSource.getConnection();
                Statement s = c.createStatement()) {
            s.executeUpdate("DELETE FROM clever_server_entity WHERE server_id='server-1'");
        }
    }

    private static McpUpstreamClient loopbackClient() {
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        HttpClient http = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1_048_576, 0, policy);
        return UpstreamTestAccess.mcpClient(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(2), 1_048_576, policy, oauth);
    }

    private static GatewayRecord gateway() {
        return new GatewayRecord(
                "gateway-1",
                "gateway",
                "https://example.test/mcp",
                "STREAMABLEHTTP",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                10,
                10,
                1,
                0,
                0,
                0);
    }

    private static ToolRecord tool(String description, long createdAt, long updatedAt, long version) {
        return new ToolRecord(
                "tool-1",
                "gateway-1",
                "demo",
                description,
                JSON.createObjectNode().put("type", "object"),
                null,
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }

    private static ResourceRecord resource(String id, String uri, long createdAt, long updatedAt, long version) {
        return new ResourceRecord(
                id,
                "gateway-1",
                uri,
                id,
                null,
                "text/plain",
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }

    private static PromptRecord prompt(String id, String name, long createdAt, long updatedAt, long version) {
        return new PromptRecord(
                id,
                "gateway-1",
                name,
                null,
                JSON.createArrayNode(),
                null,
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                createdAt,
                updatedAt,
                version);
    }
}
