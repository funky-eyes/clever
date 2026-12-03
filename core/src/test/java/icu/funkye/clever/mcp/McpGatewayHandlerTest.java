package icu.funkye.clever.mcp;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import icu.funkye.clever.auth.CredentialType;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadIdentity;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.tasks.TaskCapability;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class McpGatewayHandlerTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    @Test
    void notificationRechecksSnapshotImmediatelyBeforePluginHook() throws Exception {
        var dataSource = new org.h2.jdbcx.JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:notification_fence_" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new icu.funkye.clever.persistence.JdbcSchemaMigrator(
                        dataSource, icu.funkye.clever.persistence.StandardDatabaseDialect.H2)
                .migrate();
        var original = new icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader(
                        dataSource,
                        icu.funkye.clever.security.SecretCipher.fromBase64(java.util.Optional.empty()),
                        new icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData.Capabilities(
                                false, false, false),
                        false)
                .load();
        var policy = new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Snapshot(
                new icu.funkye.clever.persistence.jdbc.JdbcPluginPolicySnapshotLoader.Capabilities(true, true, true),
                new icu.funkye.clever.plugins.PluginRuntimeStore.Snapshot(true, Map.of(), 1),
                List.of(),
                List.of());
        var generation = new icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader.Snapshot(
                original.authentication(), original.catalog(), policy);
        var selected = new McpSnapshotAccess.View(generation, Principal.bootstrap());
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        McpSnapshotAccess changing = ignored -> {
            if (checks.incrementAndGet() > 1)
                throw new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
            return selected;
        };
        var hooks = new java.util.concurrent.atomic.AtomicInteger();
        var plugin = new CleverPlugin() {
            @Override
            public String name() {
                return "notification-pre-fence";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.MCP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                hooks.incrementAndGet();
                return PluginDecision.allow(null);
            }
        };
        try (var pipeline = new PluginPipeline(
                new PluginRegistry(true, List.of(plugin)), new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            var handler = new McpGatewayHandler(
                    McpGatewayService.empty(JSON),
                    null,
                    true,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    pipeline,
                    changing);
            var request = new GatewayRequest(
                    "POST",
                    "/mcp",
                    "",
                    Map.of(
                            "accept",
                            List.of("application/json, text/event-stream"),
                            "content-type",
                            List.of("application/json")),
                    "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\"}".getBytes(StandardCharsets.UTF_8),
                    null);
            assertThat(handler.handle(request).status()).isEqualTo(503);
            assertThat(checks).hasValue(2);
            assertThat(hooks).hasValue(0);
        }
    }

    @Test
    void oidcSnapshotTransitionReturnsUnavailableWithoutMisclassifyingInvalidCredentials() throws Exception {
        McpSnapshotAccess pending = ignored -> {
            throw icu.funkye.clever.auth.AuthenticationException.oidcSnapshotTransition();
        };
        var handler = new McpGatewayHandler(
                McpGatewayService.empty(JSON),
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                pending);
        var request = request("tools/list", Map.of(), Map.of(), "2026-07-28");
        var unavailable = handler.handle(request);
        assertThat(unavailable.status()).isEqualTo(503);
        assertThat(JSON.readTree(unavailable.body()).path("detail").asText())
                .isEqualTo("Data-plane snapshot unavailable");
        assertThat(unavailable.headers()).doesNotContainKey("www-authenticate");

        McpSnapshotAccess invalid = ignored -> {
            throw new icu.funkye.clever.auth.AuthenticationException("Invalid credentials");
        };
        var invalidHandler = new McpGatewayHandler(
                McpGatewayService.empty(JSON),
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                invalid);
        assertThat(invalidHandler.handle(request).status()).isEqualTo(401);

        var dataSource = new org.h2.jdbcx.JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:oidc_transition_" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        new icu.funkye.clever.persistence.JdbcSchemaMigrator(
                        dataSource, icu.funkye.clever.persistence.StandardDatabaseDialect.H2)
                .migrate();
        var snapshot = new icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader(
                        dataSource,
                        icu.funkye.clever.security.SecretCipher.fromBase64(java.util.Optional.empty()),
                        new icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData.Capabilities(
                                false, false, false),
                        false)
                .load();
        var view = new McpSnapshotAccess.View(snapshot, Principal.bootstrap());
        var checks = new java.util.concurrent.atomic.AtomicInteger();
        McpSnapshotAccess changing = ignored -> {
            if (checks.incrementAndGet() > 1)
                throw icu.funkye.clever.auth.AuthenticationException.oidcSnapshotTransition();
            return view;
        };
        var changingHandler = new McpGatewayHandler(
                McpGatewayService.empty(JSON),
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                changing);
        var changed = changingHandler.handle(request("server/discover", Map.of(), Map.of(), "2026-07-28"));
        assertThat(changed.status()).isEqualTo(503);
        assertThat(checks).hasValue(2);

        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var empty = McpGatewayService.empty(JSON);
        var transitionDuringCall = (McpGatewayService) java.lang.reflect.Proxy.newProxyInstance(
                McpGatewayService.class.getClassLoader(),
                new Class<?>[] {McpGatewayService.class},
                (proxy, method, arguments) -> {
                    if (method.getName().equals("capabilities")) return empty.capabilities();
                    if (method.getName().equals("callTool")) {
                        calls.incrementAndGet();
                        throw icu.funkye.clever.auth.AuthenticationException.oidcSnapshotTransition();
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
        var toolHandler = new McpGatewayHandler(
                transitionDuringCall,
                null,
                true,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                PluginPipeline.disabled(),
                ignored -> view);
        var withheld = toolHandler.handle(request(
                "tools/call",
                Map.of("name", "echo", "arguments", Map.of()),
                Map.of("mcp-name", List.of("echo")),
                "2026-07-28"));
        var error = JSON.readTree(withheld.body()).path("error");
        assertThat(withheld.status()).isEqualTo(200);
        assertThat(error.path("code").asInt()).isEqualTo(-32003);
        assertThat(error.path("data").path("outcome").asText()).isEqualTo("unknown");
        assertThat(error.path("data").path("retryable").asBoolean(true)).isFalse();
        assertThat(calls).hasValue(1);
    }

    @Test
    void discoverUsesModernStatelessProtocol() throws Exception {
        GatewayResponse response =
                new McpGatewayHandler().handle(request("server/discover", Map.of(), Map.of(), "2026-07-28"));

        assertThat(response.status()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("result").path("resultType").asText()).isEqualTo("complete");
        assertThat(body.path("result").path("supportedVersions").get(0).asText())
                .isEqualTo("2026-07-28");
        assertThat(body.path("result").path("cacheScope").asText()).isEqualTo("private");
        assertThat(body.path("result").path("ttlMs").asInt()).isZero();
        assertThat(body.path("result")
                        .path("_meta")
                        .path("io.modelcontextprotocol/serverInfo")
                        .path("name")
                        .asText())
                .isEqualTo("clever");
        assertThat(body.path("result")
                        .path("_meta")
                        .path("io.modelcontextprotocol/serverInfo")
                        .path("version")
                        .asText())
                .isEqualTo("0.4.0-SNAPSHOT");
    }

    @Test
    void listToolsAlsoPublishesCurrentMavenServerVersion() throws Exception {
        GatewayResponse response =
                new McpGatewayHandler().handle(request("tools/list", Map.of(), Map.of(), "2026-07-28"));
        assertThat(response.status()).isEqualTo(200);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("result")
                        .path("_meta")
                        .path("io.modelcontextprotocol/serverInfo")
                        .path("version")
                        .asText())
                .isEqualTo("0.4.0-SNAPSHOT");
    }

    @Test
    void restrictedWorkloadCannotBypassVirtualServerScopeThroughGlobalMcp() throws Exception {
        Principal workload = new Principal(
                "agent-1",
                CredentialType.WORKLOAD_TOKEN,
                Set.of("tools.read"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent", Set.of("server-a")));
        GatewayRequest scoped =
                request("server/discover", Map.of(), Map.of(), "2026-07-28").withPrincipal(workload);
        McpGatewayHandler handler = new McpGatewayHandler(
                McpGatewayService.empty(JSON), null, false, null, null, PlatformRuntimeMetrics.disabled());

        GatewayResponse response = handler.handle(scoped);

        assertThat(response.status()).isEqualTo(403);
        assertThat(JSON.readTree(response.body()).path("detail").asText()).contains("Virtual Server");
    }

    @Test
    void explicitlyUnrestrictedWorkloadMayUseGlobalMcp() throws Exception {
        Principal workload = new Principal(
                "agent-1",
                CredentialType.WORKLOAD_TOKEN,
                Set.of("tools.read"),
                Map.of(),
                Set.of("finance"),
                false,
                null,
                new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent", null));
        GatewayRequest unrestricted =
                request("server/discover", Map.of(), Map.of(), "2026-07-28").withPrincipal(workload);
        McpGatewayHandler handler = new McpGatewayHandler(
                McpGatewayService.empty(JSON), null, false, null, null, PlatformRuntimeMetrics.disabled());

        GatewayResponse response = handler.handle(unrestricted);

        assertThat(response.status()).isEqualTo(200);
    }

    @Test
    void enforcingMcpPolicySeesWorkloadContextAndBlocksBeforeDispatch() throws Exception {
        AtomicReference<McpPreRequestContext> seen = new AtomicReference<>();
        CleverPlugin policy = new CleverPlugin() {
            @Override
            public String name() {
                return "test-mcp-policy";
            }

            @Override
            public Set<PluginHook> hooks() {
                return Set.of(PluginHook.MCP_PRE_REQUEST);
            }

            @Override
            public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                seen.set(context);
                return PluginDecision.deny("blocked by test policy");
            }
        };
        PluginRegistry registry = new PluginRegistry(true, List.of(policy));
        try (PluginPipeline pipeline =
                new PluginPipeline(registry, new PluginExecutionSettings(Duration.ofSeconds(1)))) {
            Principal delegated = new Principal(
                    "user-1",
                    CredentialType.SESSION,
                    Set.of("tools.read"),
                    Map.of(),
                    Set.of("finance"),
                    false,
                    null,
                    new WorkloadIdentity("agent-1", WorkloadKind.AGENT, "Finance Agent", Set.of("server-a")));
            McpGatewayHandler handler = new McpGatewayHandler(
                    McpGatewayService.empty(JSON),
                    null,
                    false,
                    null,
                    "server-a",
                    PlatformRuntimeMetrics.disabled(),
                    pipeline);

            GatewayResponse response = handler.handle(
                    request("server/discover", Map.of(), Map.of(), "2026-07-28").withPrincipal(delegated));

            assertThat(response.status()).isEqualTo(200);
            assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                    .isEqualTo(-32004);
            assertThat(JSON.readTree(response.body())
                            .path("error")
                            .path("message")
                            .asText())
                    .isEqualTo("blocked by test policy");
            assertThat(seen.get()).isNotNull();
            assertThat(seen.get().method()).isEqualTo("server/discover");
            assertThat(seen.get().subject()).isEqualTo("user-1");
            assertThat(seen.get().workloadId()).isEqualTo("agent-1");
            assertThat(seen.get().workloadKind()).isEqualTo("agent");
            assertThat(seen.get().serverId()).isEqualTo("server-a");
            assertThat(seen.get().teams()).containsExactly("finance");
        }
    }

    @Test
    void missingProtocolHeaderUsesHeaderMismatchError() throws Exception {
        GatewayRequest complete = request("server/discover", Map.of(), Map.of(), "2026-07-28");
        Map<String, List<String>> headers = new LinkedHashMap<>(complete.headers());
        headers.remove("mcp-protocol-version");
        GatewayRequest missingHeader = new GatewayRequest(
                complete.method(),
                complete.path(),
                complete.query(),
                headers,
                complete.body(),
                complete.remoteAddress(),
                complete.pathParams());
        GatewayResponse response = new McpGatewayHandler().handle(missingHeader);

        assertThat(response.status()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32020);
    }

    @Test
    void unsupportedProtocolVersionReturnsFinalGaErrorShape() throws Exception {
        GatewayResponse response =
                new McpGatewayHandler().handle(request("server/discover", Map.of(), Map.of(), "2026-06-01"));

        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(400);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32022);
        assertThat(body.path("error").path("data").path("requested").asText()).isEqualTo("2026-06-01");
        assertThat(body.path("error").path("data").path("supported").get(0).asText())
                .isEqualTo("2026-07-28");
    }

    @Test
    void relayedMissingRequiredClientCapabilityUsesHttp400() throws Exception {
        ObjectNode data = JSON.createObjectNode();
        data.putObject("requiredCapabilities").putObject("extensions").putObject("com.example/relay-capability");
        McpServiceException failure = new McpServiceException(
                TaskCapability.MISSING_REQUIRED_CLIENT_CAPABILITY,
                "Missing required client capability: com.example/relay-capability",
                data);
        McpGatewayHandler handler = new McpGatewayHandler(failingListService(failure));

        GatewayResponse response = handler.handle(request("tools/list", Map.of(), Map.of(), "2026-07-28"));

        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(400);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32021);
        assertThat(body.path("error")
                        .path("data")
                        .path("requiredCapabilities")
                        .path("extensions")
                        .has("com.example/relay-capability"))
                .isTrue();
    }

    @Test
    void unexpectedFailuresAreRateLimitedAndLogOnlyControlledClassification() throws Exception {
        Logger logger = (Logger) LoggerFactory.getLogger(McpGatewayHandler.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.WARN);
        McpGatewayHandler.LAST_FAILURE_LOG_NANOS.set(0);
        try {
            Exception failure = new IllegalStateException("message-secret", new Exception("cause-secret"));
            McpGatewayHandler handler = new McpGatewayHandler(failingListService(failure));
            GatewayRequest request = request(
                    "tools/list",
                    Map.of("cursor", "body-secret"),
                    Map.of("authorization", List.of("Bearer header-secret")),
                    "2026-07-28");

            GatewayResponse first = handler.handle(request);
            GatewayResponse second = handler.handle(request);
            assertThat(first.status()).isEqualTo(200);
            assertThat(JSON.readTree(first.body()).path("error").path("code").asInt())
                    .isEqualTo(-32603);
            assertThat(second.body()).isEqualTo(first.body());
            assertThat(appender.list).hasSize(1);
            ILoggingEvent event = appender.list.get(0);
            assertThat(event.getFormattedMessage())
                    .isEqualTo("MCP request failed: method=tools/list, exceptionType=java.lang.IllegalStateException")
                    .doesNotContain("message-secret", "cause-secret", "body-secret", "header-secret");
            assertThat(event.getThrowableProxy()).isNull();

            McpGatewayHandler.LAST_FAILURE_LOG_NANOS.set(0);
            McpGatewayHandler.logUnexpectedFailure("untrusted-method-secret", failure);
            assertThat(appender.list.get(1).getFormattedMessage())
                    .isEqualTo("MCP request failed: method=other, exceptionType=java.lang.IllegalStateException");
            assertThat(appender.list.get(1).getThrowableProxy()).isNull();

            McpGatewayHandler.LAST_FAILURE_LOG_NANOS.set(0);
            McpGatewayHandler.logUnexpectedFailure("tools/list", new PrivateClassNameSecret());
            assertThat(appender.list.get(2).getFormattedMessage())
                    .isEqualTo("MCP request failed: method=tools/list, exceptionType=other")
                    .doesNotContain("PrivateClassNameSecret");
            assertThat(appender.list.get(2).getThrowableProxy()).isNull();
        } finally {
            McpGatewayHandler.LAST_FAILURE_LOG_NANOS.set(0);
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
            appender.stop();
        }
    }

    @Test
    void missingClientCapabilitiesUsesInvalidParams() throws Exception {
        ObjectNode meta = JSON.createObjectNode();
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void nonObjectClientExtensionCapabilityUsesInvalidParams() throws Exception {
        ObjectNode meta = JSON.createObjectNode();
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putNull("io.modelcontextprotocol/tasks");

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void nonEmptyTasksExtensionCapabilityUsesInvalidParams() throws Exception {
        ObjectNode meta = modernMeta();
        ((ObjectNode) meta.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("extensions")
                .putObject("io.modelcontextprotocol/tasks")
                .put("unsupported", true);

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(400);
        JsonNode body = JSON.readTree(response.body());
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(body.path("error").path("message").asText()).contains("must be an empty object");
    }

    @Test
    void malformedKnownClientCapabilitiesUseInvalidParams() throws Exception {
        ObjectNode scalarRootMeta = modernMeta();
        ((ObjectNode) scalarRootMeta.get("io.modelcontextprotocol/clientCapabilities")).put("roots", "yes");

        ObjectNode malformedSamplingMeta = modernMeta();
        ((ObjectNode) malformedSamplingMeta.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("sampling")
                .putNull("tools");

        ObjectNode malformedElicitationMeta = modernMeta();
        ((ObjectNode) malformedElicitationMeta.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("elicitation")
                .put("url", true);

        ObjectNode malformedExperimentalMeta = modernMeta();
        ((ObjectNode) malformedExperimentalMeta.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("experimental")
                .put("com.example/flag", "enabled");

        for (ObjectNode meta :
                List.of(scalarRootMeta, malformedSamplingMeta, malformedElicitationMeta, malformedExperimentalMeta)) {
            GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));
            assertThat(response.status()).isEqualTo(400);
            assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                    .isEqualTo(-32602);
        }
    }

    @Test
    void malformedClientInfoUsesInvalidParams() throws Exception {
        ObjectNode meta = JSON.createObjectNode();
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "client-without-version");

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void clientInfoUsesFullImplementationWireShape() throws Exception {
        ObjectNode validMeta = modernMeta();
        ObjectNode valid = validMeta.putObject("io.modelcontextprotocol/clientInfo");
        valid.put("name", "client");
        valid.put("version", "1.0");
        valid.put("websiteUrl", "https://example.test/client");
        valid.putArray("icons")
                .addObject()
                .put("src", "data:image/png;base64,AQID")
                .put("theme", "dark");
        GatewayResponse validResponse = new McpGatewayHandler().handle(requestWithMeta("tools/list", validMeta));
        assertThat(validResponse.status()).isEqualTo(200);

        ObjectNode badWebsiteMeta = modernMeta();
        badWebsiteMeta
                .putObject("io.modelcontextprotocol/clientInfo")
                .put("name", "client")
                .put("version", "1.0")
                .put("websiteUrl", "relative/client");

        ObjectNode badIconMeta = modernMeta();
        ObjectNode badIconClient = badIconMeta.putObject("io.modelcontextprotocol/clientInfo");
        badIconClient.put("name", "client");
        badIconClient.put("version", "1.0");
        badIconClient
                .putArray("icons")
                .addObject()
                .put("src", "https://example.test/icon.png")
                .put("theme", "auto");

        for (ObjectNode meta : List.of(badWebsiteMeta, badIconMeta)) {
            GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));
            assertThat(response.status()).isEqualTo(400);
            assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                    .isEqualTo(-32602);
        }
    }

    @Test
    void inputRequiredMissingClientCapabilityUsesHttp400() throws Exception {
        ObjectNode inputRequired = JSON.createObjectNode().put("resultType", "input_required");
        ObjectNode elicitationParams = inputRequired
                .putObject("inputRequests")
                .putObject("confirm")
                .put("method", "elicitation/create")
                .putObject("params");
        elicitationParams.put("message", "continue?");
        ObjectNode requestedSchema = elicitationParams.putObject("requestedSchema");
        requestedSchema.put("type", "object");
        requestedSchema.putObject("properties");
        McpGatewayHandler handler = new McpGatewayHandler(toolResultService(inputRequired));

        GatewayResponse response = handler.handle(request(
                "tools/call",
                Map.of("name", "helper", "arguments", Map.of()),
                Map.of("mcp-name", List.of("helper")),
                "2026-07-28"));

        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(400);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32021);
        assertThat(body.path("error")
                        .path("data")
                        .path("requiredCapabilities")
                        .path("elicitation")
                        .path("form")
                        .isObject())
                .isTrue();
    }

    @Test
    void malformedLocalResultMetaIsRejectedBeforeServerInfoStamp() throws Exception {
        ObjectNode scalarMeta = JSON.createObjectNode().put("resultType", "complete");
        scalarMeta.put("_meta", "invalid");

        ObjectNode invalidKey = JSON.createObjectNode().put("resultType", "complete");
        invalidKey.putObject("_meta").put("bad//key", true);

        for (ObjectNode result : List.of(scalarMeta, invalidKey)) {
            McpGatewayHandler handler = new McpGatewayHandler(toolResultService(result));

            GatewayResponse response = handler.handle(request(
                    "tools/call",
                    Map.of("name", "helper", "arguments", Map.of()),
                    Map.of("mcp-name", List.of("helper")),
                    "2026-07-28"));

            JsonNode body = JSON.readTree(response.body());
            assertThat(response.status()).isEqualTo(200);
            assertThat(body.path("error").path("code").asInt()).isEqualTo(-32603);
            assertThat(body.path("error").path("message").asText()).contains("result _meta");
        }
    }

    @Test
    void resourceReadNormalizesMalformedCacheHintsConservatively() throws Exception {
        ObjectNode value = JSON.createObjectNode().put("resultType", "complete");
        value.putArray("contents");
        value.put("ttlMs", -1);
        value.put("cacheScope", "shared");
        McpGatewayHandler handler = new McpGatewayHandler(resourceResultService(value));

        GatewayResponse response = handler.handle(request(
                "resources/read",
                Map.of("uri", "file:///safe.txt"),
                Map.of("mcp-name", List.of("file:///safe.txt")),
                "2026-07-28"));

        JsonNode result = JSON.readTree(response.body()).path("result");
        assertThat(response.status()).isEqualTo(200);
        assertThat(result.path("ttlMs").asLong()).isZero();
        assertThat(result.path("cacheScope").asText()).isEqualTo("private");
    }

    @Test
    void inputRequiredResourceReadDoesNotReceiveCacheHints() throws Exception {
        ObjectNode value = JSON.createObjectNode().put("resultType", "input_required");
        value.put("requestState", "opaque-state");
        McpGatewayHandler handler = new McpGatewayHandler(resourceResultService(value));

        GatewayResponse response = handler.handle(request(
                "resources/read",
                Map.of("uri", "file:///safe.txt"),
                Map.of("mcp-name", List.of("file:///safe.txt")),
                "2026-07-28"));

        JsonNode result = JSON.readTree(response.body()).path("result");
        assertThat(response.status()).isEqualTo(200);
        assertThat(result.path("resultType").asText()).isEqualTo("input_required");
        assertThat(result.has("ttlMs")).isFalse();
        assertThat(result.has("cacheScope")).isFalse();
    }

    @Test
    void explicitNullClientInfoUsesInvalidParams() throws Exception {
        ObjectNode meta = modernMeta();
        meta.putNull("io.modelcontextprotocol/clientInfo");

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(400);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32602);
    }

    @Test
    void emptyClientInfoStringsRemainSchemaValid() throws Exception {
        ObjectNode meta = modernMeta();
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "").put("version", "");

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(200);
    }

    @Test
    void malformedProgressTokenAndLogLevelUseInvalidParams() throws Exception {
        ObjectNode badProgress = modernMeta();
        badProgress.putObject("progressToken");

        ObjectNode fractionalProgress = modernMeta();
        fractionalProgress.put("progressToken", 1.5);

        ObjectNode badLogLevel = modernMeta();
        badLogLevel.put("io.modelcontextprotocol/logLevel", "verbose");

        ObjectNode nullLogLevel = modernMeta();
        nullLogLevel.putNull("io.modelcontextprotocol/logLevel");

        for (ObjectNode meta : List.of(badProgress, fractionalProgress, badLogLevel, nullLogLevel)) {
            GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));
            assertThat(response.status()).isEqualTo(400);
            assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                    .isEqualTo(-32602);
        }
    }

    @Test
    void malformedMetaAndExtensionKeysUseInvalidParams() throws Exception {
        ObjectNode badMetaKey = modernMeta();
        badMetaKey.put("bad//key", "value");

        ObjectNode unprefixedExtension = modernMeta();
        ((ObjectNode) unprefixedExtension.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("extensions")
                .putObject("tasks");

        ObjectNode malformedExtensionPrefix = modernMeta();
        ((ObjectNode) malformedExtensionPrefix.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("extensions")
                .putObject("9example/tasks");

        for (ObjectNode meta : List.of(badMetaKey, unprefixedExtension, malformedExtensionPrefix)) {
            GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));
            assertThat(response.status()).isEqualTo(400);
            assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                    .isEqualTo(-32602);
        }
    }

    @Test
    void prefixedExtensionCapabilityKeyRemainsValid() throws Exception {
        ObjectNode meta = modernMeta();
        ((ObjectNode) meta.get("io.modelcontextprotocol/clientCapabilities"))
                .putObject("extensions")
                .putObject("com.example/tasks");

        GatewayResponse response = new McpGatewayHandler().handle(requestWithMeta("tools/list", meta));

        assertThat(response.status()).isEqualTo(200);
    }

    @Test
    void internalProviderCompleteResultIsNormalizedBeforeStrictWireValidation() throws Exception {
        ObjectNode value = JSON.createObjectNode();
        value.putArray("content").addObject().put("type", "text").put("text", "ok");
        McpGatewayHandler handler = new McpGatewayHandler(toolResultService(value));

        GatewayResponse response = handler.handle(request(
                "tools/call",
                Map.of("name", "helper", "arguments", Map.of()),
                Map.of("mcp-name", List.of("helper")),
                "2026-07-28"));

        JsonNode result = JSON.readTree(response.body()).path("result");
        assertThat(response.status()).isEqualTo(200);
        assertThat(result.path("resultType").asText()).isEqualTo("complete");
        assertThat(result.path("content").path(0).path("text").asText()).isEqualTo("ok");
    }

    @Test
    void malformedLocalListDescriptorIsRejectedAtFinalMcpBoundary() throws Exception {
        ArrayNode tools = JSON.createArrayNode().add("not-a-tool");
        McpGatewayHandler handler = new McpGatewayHandler(toolListService(tools));

        GatewayResponse response = handler.handle(request("tools/list", Map.of(), Map.of(), "2026-07-28"));

        JsonNode body = JSON.readTree(response.body());
        assertThat(response.status()).isEqualTo(200);
        assertThat(body.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(body.path("error").path("message").asText()).contains("tools entries");
    }

    @Test
    void methodSpecificParamsFailBeforeBusinessOrPluginExecution() throws Exception {
        GatewayResponse badToolArguments = new McpGatewayHandler()
                .handle(request(
                        "tools/call",
                        Map.of("name", "helper", "arguments", List.of("bad")),
                        Map.of("mcp-name", List.of("helper")),
                        "2026-07-28"));
        assertThat(badToolArguments.status()).isEqualTo(400);
        assertThat(JSON.readTree(badToolArguments.body())
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32602);

        GatewayResponse badPromptArguments = new McpGatewayHandler()
                .handle(request(
                        "prompts/get",
                        Map.of("name", "prompt", "arguments", Map.of("city", 42)),
                        Map.of("mcp-name", List.of("prompt")),
                        "2026-07-28"));
        assertThat(badPromptArguments.status()).isEqualTo(400);
        assertThat(JSON.readTree(badPromptArguments.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("values must be strings");

        GatewayResponse badCursor =
                new McpGatewayHandler().handle(request("tools/list", Map.of("cursor", 42), Map.of(), "2026-07-28"));
        assertThat(badCursor.status()).isEqualTo(400);
        assertThat(JSON.readTree(badCursor.body()).path("error").path("message").asText())
                .contains("cursor");

        GatewayResponse badResourceUri = new McpGatewayHandler()
                .handle(request(
                        "resources/read",
                        Map.of("uri", "relative/path"),
                        Map.of("mcp-name", List.of("relative/path")),
                        "2026-07-28"));
        assertThat(badResourceUri.status()).isEqualTo(400);
        assertThat(JSON.readTree(badResourceUri.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("absolute URI");

        GatewayResponse badSubscription = new McpGatewayHandler()
                .handle(request(
                        "subscriptions/listen",
                        Map.of("notifications", Map.of("toolsListChanged", "yes")),
                        Map.of(),
                        "2026-07-28"));
        assertThat(badSubscription.status()).isEqualTo(400);
        assertThat(JSON.readTree(badSubscription.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("toolsListChanged");
    }

    @Test
    void taskMethodsAndNonEmptyTaskSubscriptionsRequireNegotiatedExtensionAtIngress() throws Exception {
        GatewayResponse taskGet = new McpGatewayHandler()
                .handle(request(
                        "tasks/get", Map.of("taskId", "task-1"), Map.of("mcp-name", List.of("task-1")), "2026-07-28"));
        JsonNode taskError = JSON.readTree(taskGet.body());
        assertThat(taskGet.status()).isEqualTo(400);
        assertThat(taskError.path("error").path("code").asInt()).isEqualTo(-32021);
        assertThat(taskError
                        .path("error")
                        .path("data")
                        .path("requiredCapabilities")
                        .path("extensions")
                        .path("io.modelcontextprotocol/tasks")
                        .isObject())
                .isTrue();

        GatewayResponse taskSubscription = new McpGatewayHandler()
                .handle(request(
                        "subscriptions/listen",
                        Map.of("notifications", Map.of("taskIds", List.of("task-1"))),
                        Map.of(),
                        "2026-07-28"));
        assertThat(taskSubscription.status()).isEqualTo(400);
        assertThat(JSON.readTree(taskSubscription.body())
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32021);

        GatewayResponse emptyTaskSubscription = new McpGatewayHandler()
                .handle(request(
                        "subscriptions/listen",
                        Map.of("notifications", Map.of("taskIds", List.of())),
                        Map.of(),
                        "2026-07-28"));
        // No task capability is required for an empty task filter; this handler simply has no subscription service.
        assertThat(emptyTaskSubscription.status()).isEqualTo(404);
        assertThat(JSON.readTree(emptyTaskSubscription.body())
                        .path("error")
                        .path("code")
                        .asInt())
                .isEqualTo(-32601);
    }

    @Test
    void coreRequestsRequireIdAndRequestIdsMustBeIntegral() throws Exception {
        ObjectNode missingId = JSON.createObjectNode();
        missingId.put("jsonrpc", "2.0");
        missingId.put("method", "tools/list");
        missingId.putObject("params");

        GatewayResponse missing = new McpGatewayHandler().handle(rawRequest("tools/list", missingId));
        assertThat(missing.status()).isEqualTo(400);
        assertThat(JSON.readTree(missing.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);
        assertThat(JSON.readTree(missing.body()).path("error").path("message").asText())
                .contains("requires a JSON-RPC id");

        ObjectNode fractionalId = JSON.createObjectNode();
        fractionalId.put("jsonrpc", "2.0");
        fractionalId.put("id", 1.5);
        fractionalId.put("method", "tools/list");
        fractionalId.putObject("params");

        GatewayResponse fractional = new McpGatewayHandler().handle(rawRequest("tools/list", fractionalId));
        assertThat(fractional.status()).isEqualTo(400);
        assertThat(JSON.readTree(fractional.body()).path("error").path("code").asInt())
                .isEqualTo(-32600);
        assertThat(JSON.readTree(fractional.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("string or integer");
    }

    @Test
    void cancellationNotificationValidatesRequestIdReasonAndMeta() throws Exception {
        ObjectNode valid = JSON.createObjectNode();
        valid.put("jsonrpc", "2.0");
        valid.put("method", "notifications/cancelled");
        ObjectNode params = valid.putObject("params");
        params.put("requestId", "req-1");
        params.put("reason", "no longer needed");
        params.putObject("_meta").put("io.modelcontextprotocol/subscriptionId", 7);

        GatewayResponse accepted = new McpGatewayHandler().handle(rawRequest("notifications/cancelled", valid));
        assertThat(accepted.status()).isEqualTo(202);

        ObjectNode fractionalRequestId = valid.deepCopy();
        ((ObjectNode) fractionalRequestId.path("params")).put("requestId", 1.5);
        GatewayResponse badRequestId =
                new McpGatewayHandler().handle(rawRequest("notifications/cancelled", fractionalRequestId));
        assertThat(badRequestId.status()).isEqualTo(400);
        assertThat(JSON.readTree(badRequestId.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("requestId");

        ObjectNode badReason = valid.deepCopy();
        ((ObjectNode) badReason.path("params")).put("reason", 42);
        GatewayResponse badReasonResponse =
                new McpGatewayHandler().handle(rawRequest("notifications/cancelled", badReason));
        assertThat(badReasonResponse.status()).isEqualTo(400);
        assertThat(JSON.readTree(badReasonResponse.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("reason");

        ObjectNode badSubscriptionId = valid.deepCopy();
        ((ObjectNode) badSubscriptionId.path("params").path("_meta"))
                .put("io.modelcontextprotocol/subscriptionId", 2.5);
        GatewayResponse badSubscription =
                new McpGatewayHandler().handle(rawRequest("notifications/cancelled", badSubscriptionId));
        assertThat(badSubscription.status()).isEqualTo(400);
        assertThat(JSON.readTree(badSubscription.body())
                        .path("error")
                        .path("message")
                        .asText())
                .contains("subscriptionId");
    }

    @Test
    void methodsBehindUnadvertisedCapabilitiesUseMethodNotFound() throws Exception {
        ObjectNode none = JSON.createObjectNode();
        assertThat(McpGatewayHandler.methodAdvertised("tools/list", none)).isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("resources/read", none)).isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("prompts/get", none)).isFalse();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/get", none)).isFalse();

        ObjectNode advertised = JSON.createObjectNode();
        advertised.putObject("tools");
        advertised.putObject("resources");
        advertised.putObject("prompts");
        advertised.putObject("extensions").putObject(TaskCapability.EXTENSION_ID);
        assertThat(McpGatewayHandler.methodAdvertised("tools/call", advertised)).isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("resources/templates/list", advertised))
                .isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("prompts/list", advertised))
                .isTrue();
        assertThat(McpGatewayHandler.methodAdvertised("tasks/cancel", advertised))
                .isTrue();

        McpGatewayService hidden = withCapabilities(testService(null, null, null), JSON.createObjectNode());
        GatewayResponse response =
                new McpGatewayHandler(hidden).handle(request("tools/list", Map.of(), Map.of(), "2026-07-28"));

        assertThat(response.status()).isEqualTo(404);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32601);
    }

    @Test
    void unknownMethodUsesHttp404AndJsonRpcMethodNotFound() throws Exception {
        GatewayResponse response =
                new McpGatewayHandler().handle(request("clever/unknown", Map.of(), Map.of(), "2026-07-28"));

        assertThat(response.status()).isEqualTo(404);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32601);
    }

    @Test
    void legacySessionHeaderIsIgnoredFor2026Requests() throws Exception {
        GatewayResponse response = new McpGatewayHandler()
                .handle(request(
                        "server/discover",
                        Map.of(),
                        Map.of("mcp-session-id", List.of("legacy-session")),
                        "2026-07-28"));

        assertThat(response.status()).isEqualTo(200);
    }

    @Test
    void namedHeaderMayUseBase64Sentinel() throws Exception {
        String uri = "clever://资源/你好";
        String encoded = McpHeaderCodec.encodeHeaderValue(uri);
        GatewayResponse response = new McpGatewayHandler()
                .handle(request(
                        "resources/read", Map.of("uri", uri), Map.of("mcp-name", List.of(encoded)), "2026-07-28"));

        // The empty registry cannot serve the resource, but reaching dispatch proves header/body validation passed.
        assertThat(response.status()).isEqualTo(404);
        assertThat(JSON.readTree(response.body()).path("error").path("code").asInt())
                .isEqualTo(-32601);
    }

    @Test
    void acceptMustAdvertiseJsonAndSse() throws Exception {
        Map<String, List<String>> headers = baseHeaders("server/discover");
        headers.put("accept", List.of("application/json"));
        GatewayResponse response =
                new McpGatewayHandler().handle(request("server/discover", Map.of(), headers, "2026-07-28"));

        assertThat(response.status()).isEqualTo(406);
    }

    @Test
    void recordsBoundedMcpMethodOutcomeMetrics() throws Exception {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        McpGatewayHandler handler =
                new McpGatewayHandler(McpGatewayService.empty(JSON), null, false, null, null, metrics);

        handler.handle(request("server/discover", Map.of(), Map.of(), "2026-07-28"));
        handler.handle(request("attacker/method/" + System.nanoTime(), Map.of(), Map.of(), "2026-07-28"));

        String exposition = metrics.prometheus();
        assertThat(exposition).contains("clever_mcp_requests_total{method=\"server/discover\",outcome=\"success\"} 1");
        assertThat(exposition).contains("clever_mcp_requests_total{method=\"other\",outcome=\"client_error\"} 1");
        assertThat(exposition).doesNotContain("attacker/method/");
    }

    private static final class PrivateClassNameSecret extends Exception {}

    private static McpGatewayService failingListService(Exception failure) {
        return testService(failure, null, null);
    }

    private static McpGatewayService toolResultService(JsonNode result) {
        return testService(null, result, null);
    }

    private static McpGatewayService resourceResultService(JsonNode result) {
        return testService(null, null, result);
    }

    private static McpGatewayService toolListService(ArrayNode result) {
        return testService(null, null, null, result);
    }

    private static McpGatewayService testService(Exception listFailure, JsonNode toolResult, JsonNode resourceResult) {
        return testService(listFailure, toolResult, resourceResult, null);
    }

    private static McpGatewayService testService(
            Exception listFailure, JsonNode toolResult, JsonNode resourceResult, ArrayNode toolListResult) {
        McpGatewayService delegate = McpGatewayService.empty(JSON);
        return new McpGatewayService() {
            @Override
            public ObjectNode capabilities() {
                return delegate.capabilities();
            }

            @Override
            public ArrayNode listTools(GatewayRequest request) throws Exception {
                if (listFailure != null) throw listFailure;
                return toolListResult == null ? delegate.listTools(request) : toolListResult.deepCopy();
            }

            @Override
            public ArrayNode listResources(GatewayRequest request) throws Exception {
                return delegate.listResources(request);
            }

            @Override
            public ArrayNode listPrompts(GatewayRequest request) throws Exception {
                return delegate.listPrompts(request);
            }

            @Override
            public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
                return toolResult == null ? delegate.callTool(name, params, request) : toolResult.deepCopy();
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
                return resourceResult == null ? delegate.readResource(uri, params, request) : resourceResult.deepCopy();
            }

            @Override
            public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
                return delegate.getPrompt(name, params, request);
            }

            @Override
            public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.getTask(params, request);
            }

            @Override
            public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.updateTask(params, request);
            }

            @Override
            public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.cancelTask(params, request);
            }
        };
    }

    private static McpGatewayService withCapabilities(McpGatewayService delegate, ObjectNode capabilities) {
        return new McpGatewayService() {
            @Override
            public ObjectNode capabilities() {
                return capabilities.deepCopy();
            }

            @Override
            public ObjectNode capabilities(GatewayRequest request) {
                return capabilities.deepCopy();
            }

            @Override
            public ArrayNode listTools(GatewayRequest request) throws Exception {
                return delegate.listTools(request);
            }

            @Override
            public ArrayNode listResources(GatewayRequest request) throws Exception {
                return delegate.listResources(request);
            }

            @Override
            public ArrayNode listResourceTemplates(GatewayRequest request) throws Exception {
                return delegate.listResourceTemplates(request);
            }

            @Override
            public ArrayNode listPrompts(GatewayRequest request) throws Exception {
                return delegate.listPrompts(request);
            }

            @Override
            public JsonNode callTool(String name, JsonNode params, GatewayRequest request) throws Exception {
                return delegate.callTool(name, params, request);
            }

            @Override
            public JsonNode readResource(String uri, JsonNode params, GatewayRequest request) throws Exception {
                return delegate.readResource(uri, params, request);
            }

            @Override
            public JsonNode getPrompt(String name, JsonNode params, GatewayRequest request) throws Exception {
                return delegate.getPrompt(name, params, request);
            }

            @Override
            public JsonNode getTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.getTask(params, request);
            }

            @Override
            public JsonNode updateTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.updateTask(params, request);
            }

            @Override
            public JsonNode cancelTask(JsonNode params, GatewayRequest request) throws Exception {
                return delegate.cancelTask(params, request);
            }
        };
    }

    private static ObjectNode modernMeta() {
        ObjectNode meta = JSON.createObjectNode();
        meta.put("io.modelcontextprotocol/protocolVersion", McpGatewayHandler.PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        return meta;
    }

    private static GatewayRequest rawRequest(String method, ObjectNode rpc) {
        return new GatewayRequest(
                "POST", "/mcp", "", baseHeaders(method), rpc.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest requestWithMeta(String method, ObjectNode meta) {
        ObjectNode params = JSON.createObjectNode();
        params.set("_meta", meta);
        ObjectNode rpc = JSON.createObjectNode();
        rpc.put("jsonrpc", "2.0");
        rpc.put("id", 1);
        rpc.put("method", method);
        rpc.set("params", params);

        Map<String, List<String>> headers = baseHeaders(method);
        return new GatewayRequest("POST", "/mcp", "", headers, rpc.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private static GatewayRequest request(
            String method, Map<String, ?> params, Map<String, List<String>> extraHeaders, String version)
            throws Exception {
        Map<String, Object> mergedParams = new LinkedHashMap<>(params);
        mergedParams.put(
                "_meta",
                Map.of(
                        "io.modelcontextprotocol/protocolVersion",
                        version,
                        "io.modelcontextprotocol/clientCapabilities",
                        Map.of()));
        String body =
                JSON.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", method, "params", mergedParams));

        Map<String, List<String>> headers = baseHeaders(method);
        headers.put("mcp-protocol-version", List.of(version));
        headers.putAll(extraHeaders);
        return new GatewayRequest("POST", "/mcp", "", headers, body.getBytes(StandardCharsets.UTF_8), null);
    }

    private static Map<String, List<String>> baseHeaders(String method) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        headers.put("content-type", List.of("application/json; charset=utf-8"));
        headers.put("accept", List.of("application/json, text/event-stream"));
        headers.put("mcp-protocol-version", List.of("2026-07-28"));
        headers.put("mcp-method", List.of(method));
        return headers;
    }
}
