package icu.funkye.clever.mcp;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.governance.GatewayGovernanceService;
import icu.funkye.clever.mcpapps.McpAppsPolicy;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcGatewayGovernanceStore;
import icu.funkye.clever.persistence.jdbc.JdbcGovernanceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcRegistryStore;
import icu.funkye.clever.persistence.jdbc.JdbcToolDiscoverySnapshotData;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.registry.GatewayMode;
import icu.funkye.clever.registry.GatewayPreviewMetadata;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.servers.ServerRecord;
import icu.funkye.clever.tasks.TaskBinding;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import icu.funkye.clever.upstream.UpstreamTestAccess;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.lang.reflect.Proxy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DirectProxyMcpDispatcherTest {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final String HEADER = "X-Context-Forge-Gateway-Id";

    @Test
    void interactiveAttemptPreservesOnlyItsOwnPredispatchRejections() throws Exception {
        var expired = new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException();
        var denied = new McpServiceException(-32003, "Gateway access revoked");
        var invalidCredential = new icu.funkye.clever.auth.AuthenticationException("Credential revoked");
        for (Exception rejection : List.of(expired, denied, invalidCredential)) {
            AtomicInteger upstreamSends = new AtomicInteger();
            assertThatThrownBy(() -> DirectProxyMcpDispatcher.invokeInteractiveAttempt(
                            () -> {
                                throw rejection;
                            },
                            check -> {
                                check.check();
                                upstreamSends.incrementAndGet();
                                return complete();
                            }))
                    .isSameAs(rejection);
            assertThat(upstreamSends).hasValue(0);
        }

        for (Exception remote : List.of(
                new icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException(),
                new McpServiceException(-32003, "private-upstream-state"),
                new IllegalStateException("private-upstream-state"))) {
            assertThatThrownBy(() -> DirectProxyMcpDispatcher.invokeInteractiveAttempt(() -> {}, check -> {
                        check.check();
                        throw remote;
                    }))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Direct-proxy interactive upstream attempt failed")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32001))
                    .satisfies(error -> assertThat(error.getMessage()).doesNotContain("private-upstream-state"));
        }
    }

    @Test
    void serviceRejectsExplicitNonObjectArgumentsBeforeDiscoveryAndDispatch() throws Exception {
        AtomicInteger outbound = new AtomicInteger();
        AtomicReference<JsonNode> forwardedArguments = new AtomicReference<>();
        try (Backend backend = new Backend((message, exchange) -> {
            outbound.incrementAndGet();
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            if ("tools/list".equals(message.path("method").asText())) {
                result.put("ttlMs", 0).put("cacheScope", "private");
                result.putArray("tools")
                        .addObject()
                        .put("name", "echo")
                        .set("inputSchema", JSON.createObjectNode().put("type", "object"));
            } else {
                forwardedArguments.set(message.path("params").get("arguments").deepCopy());
                result.putArray("content");
            }
            return result;
        })) {
            AtomicInteger registryReads = new AtomicInteger();
            RegistryMcpGatewayService service = service(
                    registry(new AtomicReference<>(gateway(backend.url())), registryReads), upstream(), true, null);
            GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
            for (JsonNode invalid : List.of(
                    JSON.getNodeFactory().nullNode(),
                    JSON.getNodeFactory().textNode("bad"),
                    JSON.getNodeFactory().numberNode(1),
                    JSON.getNodeFactory().booleanNode(true),
                    JSON.createArrayNode())) {
                ObjectNode params = JSON.createObjectNode().put("name", "echo");
                params.set("arguments", invalid);
                assertThatThrownBy(() -> service.callTool("echo", params, selected))
                        .isInstanceOf(McpServiceException.class)
                        .satisfies(error ->
                                assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
                assertThat(outbound).hasValue(0);
                assertThat(registryReads).hasValue(0);
            }
            ObjectNode omitted = JSON.createObjectNode().put("name", "echo");
            assertThat(service.callTool("echo", omitted, selected)
                            .path("resultType")
                            .asText())
                    .isEqualTo("complete");
            assertThat(forwardedArguments.get()).isEqualTo(JSON.createObjectNode());
            assertThat(outbound).hasValue(2);
        }
    }

    @Test
    void serverBoundGuardStopsBeforeLiveDiscoveryAndRejectsTheFinalToolResult() throws Exception {
        var binding = icu.funkye.clever.llm.LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"bound","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"input-denial"},
                  {"direction":"output","action":"block","literal":"output-denial"}]}}],
                 "bindings":[{"guardrail_id":"bound","scope":"mcp_server","scope_id":"direct-1"}]}
                """);
        var sends = new AtomicInteger();
        var output = new AtomicReference<>("ordinary result");
        try (var backend = new Backend((message, exchange) -> {
            sends.incrementAndGet();
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            if ("tools/list".equals(message.path("method").asText())) {
                result.put("ttlMs", 0).put("cacheScope", "private");
                result.putArray("tools")
                        .addObject()
                        .put("name", "echo")
                        .set("inputSchema", JSON.createObjectNode().put("type", "object"));
            } else {
                result.putArray("content").addObject().put("type", "text").put("text", output.get());
            }
            return result;
        })) {
            var dispatcher = new DirectProxyMcpDispatcher(
                    registry(new AtomicReference<>(gateway(backend.url())), new AtomicInteger()),
                    upstream(),
                    new McpAppsPolicy(false),
                    true,
                    null,
                    null,
                    null,
                    PluginPipeline.disabled(),
                    binding);
            var selected = request(Map.of(HEADER, List.of("direct-1")));
            var denied = JSON.createObjectNode().put("name", "echo");
            denied.putObject("arguments").putObject("nested").putArray("values").add("input-denial");
            assertThatThrownBy(() -> dispatcher.callTool("echo", denied, selected, false))
                    .isInstanceOfSatisfying(McpServiceException.class, error -> {
                        assertThat(error.data().path("phase").asText()).isEqualTo("input");
                        assertThat(error.data().path("retryable").asBoolean()).isFalse();
                        assertThat(error.getMessage()).doesNotContain("input-denial");
                    });
            assertThat(sends).hasValue(0);
            var ordinary = JSON.createObjectNode().put("name", "echo").set("arguments", JSON.createObjectNode());
            assertThat(dispatcher
                            .callTool("echo", ordinary, selected, false)
                            .at("/content/0/text")
                            .asText())
                    .isEqualTo("ordinary result");
            assertThat(sends).hasValue(2);
            output.set("output-denial");
            assertThatThrownBy(() -> dispatcher.callTool("echo", ordinary, selected, false))
                    .isInstanceOfSatisfying(McpServiceException.class, error -> {
                        assertThat(error.data().path("phase").asText()).isEqualTo("output");
                        assertThat(error.data().path("retryable").asBoolean()).isFalse();
                        assertThat(error.getMessage()).doesNotContain("output-denial");
                    });
            assertThat(sends).hasValue(4);
        }
    }

    @Test
    void optInIsRequiredAndHeaderNeverFallsThroughToCatalog() throws Exception {
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway("http://127.0.0.1:1/mcp"));
        AtomicInteger secretsRead = new AtomicInteger();
        RegistryStore registry = registry(current, secretsRead);
        RegistryMcpGatewayService disabled = service(registry, null, false, null);
        GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
        assertThatThrownBy(() -> disabled.listTools(selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Direct Proxy is disabled");
        assertThatThrownBy(() -> disabled.callTool("echo", parameters(), selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Direct-proxy tools/call is not enabled");
        assertThat(secretsRead).hasValue(0);

        GatewayRequest duplicate = request(Map.of(HEADER, List.of("direct-1", "other")));
        assertThatThrownBy(() -> disabled.listTools(duplicate))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
        assertThatThrownBy(() -> disabled.callTool("echo", parameters(), duplicate))
                .isInstanceOf(McpServiceException.class)
                .satisfies(error ->
                        assertThat(((McpServiceException) error).code()).isEqualTo(-32602));
    }

    @Test
    void directProxyRejectsUnboundInteractiveRetriesBeforeReadingRegistryOrCallingUpstream() throws Exception {
        AtomicInteger registryReads = new AtomicInteger();
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway("http://127.0.0.1:1/mcp"));
        RegistryMcpGatewayService service = service(registry(current, registryReads), upstream(), true, null);
        GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));

        ObjectNode withState = parameters();
        withState.put("requestState", "unbound-upstream-state");
        ObjectNode withResponses = parameters();
        withResponses.putObject("inputResponses").putObject("confirm").put("action", "accept");
        ObjectNode withNullState = parameters();
        withNullState.putNull("requestState");
        ObjectNode withEmptyResponses = parameters();
        withEmptyResponses.putObject("inputResponses");

        for (ObjectNode retry : List.of(withState, withResponses, withNullState, withEmptyResponses)) {
            assertThatThrownBy(() -> service.callTool("echo", retry, selected))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Direct-proxy interactive Tool retries are not enabled")
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32601))
                    .satisfies(error ->
                            assertThat(error.getMessage()).doesNotContain("unbound-upstream-state", "confirm"));
        }
        assertThat(registryReads).hasValue(0);
    }

    @Test
    void directProxyListsLivePagesAndCallsWithValidatedParameterHeaders() throws Exception {
        AtomicInteger listCalls = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicReference<String> observedParameterHeader = new AtomicReference<>();
        try (Backend backend = new Backend((request, exchange) -> {
            String method = request.path("method").asText();
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            if ("tools/list".equals(method)) {
                result.put("ttlMs", 0);
                result.put("cacheScope", "private");
                listCalls.incrementAndGet();
                var tools = result.putArray("tools");
                if (request.path("params").has("cursor")) {
                    tools.addObject()
                            .put("name", "other")
                            .set("inputSchema", JSON.createObjectNode().put("type", "object"));
                } else {
                    ObjectNode inputSchema = JSON.createObjectNode().put("type", "object");
                    inputSchema
                            .putObject("properties")
                            .putObject("tenant")
                            .put("type", "string")
                            .put("x-mcp-header", "Tenant");
                    tools.addObject().put("name", "echo").set("inputSchema", inputSchema);
                    result.put("nextCursor", "next");
                }
            } else if ("tools/call".equals(method)) {
                toolCalls.incrementAndGet();
                observedParameterHeader.set(exchange.getRequestHeaders().getFirst("Mcp-Param-Tenant"));
                result.putArray("content").addObject().put("type", "text").put("text", "done");
            } else {
                throw new IllegalStateException("unexpected method " + method);
            }
            return result;
        })) {
            AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway(backend.url()));
            AtomicInteger secretsRead = new AtomicInteger();
            RegistryMcpGatewayService service = service(registry(current, secretsRead), upstream(), true, null);
            GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
            assertThat(service.listTools(selected)).hasSize(2);
            assertThat(listCalls).hasValue(2);

            ObjectNode params = parameters();
            params.withObject("arguments").put("tenant", "tenant-1");
            GatewayRequest properHeaders =
                    request(Map.of(HEADER, List.of("direct-1"), "Mcp-Param-Tenant", List.of("tenant-1")));
            JsonNode response = service.callTool("echo", params, properHeaders);
            assertThat(response.path("resultType").asText()).isEqualTo("complete");
            assertThat(listCalls).hasValue(4);
            assertThat(toolCalls).hasValue(1);
            assertThat(observedParameterHeader).hasValue("tenant-1");
            assertThat(secretsRead.get()).isPositive();

            int before = listCalls.get();
            assertThatThrownBy(() -> service.callTool(
                            "echo",
                            params,
                            request(Map.of(HEADER, List.of("direct-1"), "Mcp-Param-Tenant", List.of("attacker")))))
                    .isInstanceOf(McpServiceException.class)
                    .satisfies(error ->
                            assertThat(((McpServiceException) error).code()).isEqualTo(-32020));
            assertThat(listCalls.get()).isEqualTo(before + 2);
            assertThat(toolCalls).hasValue(1);
        }
    }

    @Test
    void disabledOrPrivateGatewayIsNeverHydratedOrContacted() throws Exception {
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway("http://127.0.0.1:1/mcp"));
        AtomicInteger reads = new AtomicInteger();
        RegistryMcpGatewayService service = service(registry(current, reads), upstream(), true, null);
        GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
        GatewayRecord original = current.get();
        current.set(changed(original, Visibility.PRIVATE, "another-owner", true));
        assertThatThrownBy(() -> service.listTools(selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown Tool Gateway");
        assertThat(reads).hasValue(0);

        current.set(changed(original, Visibility.PUBLIC, null, false));
        assertThatThrownBy(() -> service.callTool("echo", parameters(), selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown Tool Gateway");
        assertThat(reads).hasValue(0);

        current.set(new GatewayRecord(
                original.id(),
                original.name(),
                original.url(),
                original.transport(),
                original.authType(),
                original.oauthConfig(),
                true,
                original.visibility(),
                original.teamId(),
                original.ownerId(),
                original.addHeaders(),
                original.removeHeaders(),
                original.createdAt(),
                original.updatedAt(),
                original.version(),
                0,
                0,
                0,
                GatewayMode.CATALOG));
        assertThatThrownBy(() -> service.listTools(selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown Tool Gateway");
        assertThat(reads).hasValue(0);
    }

    @Test
    void rootDirectProxyNeverUsesVirtualServerToolAssociations() throws Exception {
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway("http://127.0.0.1:1/mcp"));
        AtomicInteger reads = new AtomicInteger();
        ServerRecord scoped = new ServerRecord(
                "s1",
                "virtual",
                null,
                null,
                List.of(),
                true,
                Visibility.PUBLIC,
                null,
                null,
                Set.of(),
                Set.of(),
                Set.of(),
                1L,
                1L,
                0L);
        RegistryMcpGatewayService service = service(registry(current, reads), upstream(), true, scoped);
        GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
        assertThatThrownBy(() -> service.listTools(selected))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Unknown Tool Gateway");
        assertThat(reads).hasValue(0);
    }

    @Test
    void snapshotChangeAfterSelectionStopsDiscoveryBeforeDispatch() throws Exception {
        var sends = new AtomicInteger();
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:direct-snapshot-" + UUID.randomUUID());
        try (var keepAlive = ds.getConnection();
                var backend = new Backend((message, exchange) -> {
                    sends.incrementAndGet();
                    var response = JSON.createObjectNode().put("resultType", "complete");
                    response.put("ttlMs", 0).put("cacheScope", "private");
                    response.putArray("tools")
                            .addObject()
                            .put("name", "echo")
                            .putObject("inputSchema")
                            .put("type", "object");
                    return response;
                })) {
            new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var store = new JdbcRegistryStore(ds, cipher);
            var gateway = store.createGateway(gateway(backend.url()));
            var loader = new JdbcCompositeSnapshotLoader(
                    ds,
                    cipher,
                    new JdbcToolDiscoverySnapshotData.Capabilities(false, false, false),
                    false,
                    null,
                    new JdbcGovernanceSnapshotLoader.Capabilities(true));
            var selected = request(Map.of(HEADER, List.of(gateway.id())));
            var view = new McpSnapshotAccess.View(loader.load(), selected.principal());
            var current = new AtomicReference<>(view);
            var next = new AtomicReference<>(view);
            McpSnapshotAccess access = ignored -> current.getAndSet(next.get());
            var client = upstream(new GatewayGovernanceService(new JdbcGatewayGovernanceStore(ds)));
            var dispatcher =
                    new DirectProxyMcpDispatcher(store, client, new McpAppsPolicy(false), true, null, null, access);

            var tools = dispatcher.listTools(selected, false, view);
            assertThat(tools.path(0).path("name").asText()).isEqualTo("echo");
            assertThat(sends.getAndSet(0)).isOne();

            // Return the selected generation to resolve(), then publish the deletion before the outbound check.
            assertThat(store.deleteGateway(gateway.id())).isTrue();
            next.set(new McpSnapshotAccess.View(loader.load(), selected.principal()));
            assertThatThrownBy(() -> dispatcher.listTools(selected, false, view))
                    .isInstanceOfSatisfying(McpServiceException.class, error -> {
                        assertThat(error.code()).isEqualTo(-32003);
                        assertThat(error).hasMessage("Direct-proxy Gateway changed during invocation");
                    });
            assertThat(current.get().snapshot().catalog().getGateway(gateway.id()))
                    .isEmpty();
            assertThat(sends).hasValue(0);
        }
    }

    @Test
    void concurrentGatewayDisableAfterDiscoveryPreventsToolDispatch() throws Exception {
        AtomicInteger listCalls = new AtomicInteger();
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicReference<GatewayRecord> current = new AtomicReference<>();
        try (Backend backend = new Backend((request, exchange) -> {
            if ("tools/list".equals(request.path("method").asText())) {
                listCalls.incrementAndGet();
                GatewayRecord old = current.get();
                current.set(changed(old, old.visibility(), old.ownerId(), false));
                ObjectNode response = JSON.createObjectNode().put("resultType", "complete");
                response.put("ttlMs", 0);
                response.put("cacheScope", "private");
                response.putArray("tools")
                        .addObject()
                        .put("name", "echo")
                        .set("inputSchema", JSON.createObjectNode().put("type", "object"));
                return response;
            }
            toolCalls.incrementAndGet();
            return complete();
        })) {
            current.set(gateway(backend.url()));
            RegistryMcpGatewayService service = service(registry(current, new AtomicInteger()), upstream(), true, null);
            assertThatThrownBy(
                            () -> service.callTool("echo", parameters(), request(Map.of(HEADER, List.of("direct-1")))))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("changed during invocation");
            assertThat(listCalls).hasValue(1);
            assertThat(toolCalls).hasValue(0);
        }
    }

    @Test
    void revokedGatewayCannotExposeToolCatalogAfterUpstreamResponse() throws Exception {
        AtomicInteger listCalls = new AtomicInteger();
        AtomicReference<GatewayRecord> current = new AtomicReference<>();
        try (Backend backend = new Backend((request, exchange) -> {
            listCalls.incrementAndGet();
            GatewayRecord old = current.get();
            current.set(changed(old, old.visibility(), old.ownerId(), false));
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            result.put("ttlMs", 0).put("cacheScope", "private");
            result.putArray("tools")
                    .addObject()
                    .put("name", "sensitive-tool")
                    .set("inputSchema", JSON.createObjectNode().put("type", "object"));
            return result;
        })) {
            current.set(gateway(backend.url()));
            RegistryMcpGatewayService service = service(registry(current, new AtomicInteger()), upstream(), true, null);
            assertThatThrownBy(() -> service.listTools(request(Map.of(HEADER, List.of("direct-1")))))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Gateway changed during invocation")
                    .satisfies(error -> assertThat(error.getMessage()).doesNotContain("sensitive-tool"));
            assertThat(listCalls).hasValue(1);
        }
    }

    @Test
    void rejectsOversizedCursorBeforeRequestingAnotherUpstreamPage() throws Exception {
        AtomicInteger listCalls = new AtomicInteger();
        try (Backend backend = new Backend((request, exchange) -> {
            listCalls.incrementAndGet();
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            result.put("ttlMs", 0).put("cacheScope", "private");
            result.putArray("tools");
            result.put("nextCursor", "c".repeat(DirectProxyCatalogBudget.MAX_CURSOR_BYTES + 1));
            return result;
        })) {
            AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway(backend.url()));
            RegistryMcpGatewayService service = service(registry(current, new AtomicInteger()), upstream(), true, null);
            assertThatThrownBy(() -> service.listTools(request(Map.of(HEADER, List.of("direct-1")))))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Invalid direct-proxy Tool cursor");
            assertThat(listCalls).hasValue(1);
        }
    }

    @Test
    void revokedGatewayCannotReturnCompletedToolResultAfterUpstreamExecution() throws Exception {
        AtomicInteger upstreamToolCalls = new AtomicInteger();
        AtomicReference<GatewayRecord> current = new AtomicReference<>();
        try (Backend backend = new Backend((request, exchange) -> {
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            if ("tools/list".equals(request.path("method").asText())) {
                result.put("ttlMs", 0).put("cacheScope", "private");
                result.putArray("tools")
                        .addObject()
                        .put("name", "echo")
                        .set("inputSchema", JSON.createObjectNode().put("type", "object"));
            } else {
                upstreamToolCalls.incrementAndGet();
                GatewayRecord prior = current.get();
                current.set(changed(prior, prior.visibility(), prior.ownerId(), false));
                result.putArray("content").addObject().put("type", "text").put("text", "should-not-be-disclosed");
            }
            return result;
        })) {
            current.set(gateway(backend.url()));
            RegistryMcpGatewayService service = service(registry(current, new AtomicInteger()), upstream(), true, null);
            assertThatThrownBy(
                            () -> service.callTool("echo", parameters(), request(Map.of(HEADER, List.of("direct-1")))))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessageContaining("Gateway changed during invocation")
                    .satisfies(error -> assertThat(error.getMessage()).doesNotContain("should-not-be-disclosed"));
            assertThat(upstreamToolCalls).hasValue(1);
        }
    }

    @Test
    void optedInDirectProxyTasksPersistOpaqueHandlesAndRequireExactGatewaySelector() throws Exception {
        String created = Instant.now().toString();
        AtomicInteger toolCalls = new AtomicInteger();
        AtomicInteger polls = new AtomicInteger();
        AtomicInteger cancellations = new AtomicInteger();
        try (Backend backend = new Backend((request, exchange) -> {
            String method = request.path("method").asText();
            ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
            switch (method) {
                case "tools/list" -> {
                    result.put("ttlMs", 0).put("cacheScope", "private");
                    result.putArray("tools")
                            .addObject()
                            .put("name", "async")
                            .set("inputSchema", JSON.createObjectNode().put("type", "object"));
                }
                case "tools/call" -> {
                    toolCalls.incrementAndGet();
                    result.put("resultType", "task")
                            .put("taskId", "backend-task-secret-1")
                            .put("status", "working")
                            .put("createdAt", created)
                            .put("lastUpdatedAt", created)
                            .put("ttlMs", 600_000L);
                }
                case "tasks/get" -> {
                    polls.incrementAndGet();
                    assertThat(request.path("params").path("taskId").asText()).isEqualTo("backend-task-secret-1");
                    result.put("taskId", "backend-task-secret-1")
                            .put("status", "working")
                            .put("createdAt", created)
                            .put("lastUpdatedAt", created)
                            .put("ttlMs", 600_000L);
                }
                case "tasks/cancel" -> {
                    cancellations.incrementAndGet();
                    assertThat(request.path("params").path("taskId").asText()).isEqualTo("backend-task-secret-1");
                }
                default -> throw new IllegalStateException("Unexpected MCP method: " + method);
            }
            return result;
        })) {
            AtomicReference<GatewayRecord> gateway = new AtomicReference<>(gateway(backend.url()));
            DurableTaskStore stored = new DurableTaskStore();
            RegistryMcpGatewayService service = new RegistryMcpGatewayService(
                    registry(gateway, new AtomicInteger()),
                    upstream(),
                    stored,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    PlatformRuntimeMetrics.disabled(),
                    null,
                    new McpAppsPolicy(false),
                    PluginPipeline.disabled(),
                    true,
                    true);
            GatewayRequest selected = request(Map.of(HEADER, List.of("direct-1")));
            assertThat(service.capabilities(selected).path("extensions").has("io.modelcontextprotocol/tasks"))
                    .isTrue();
            ObjectNode call = JSON.createObjectNode().put("name", "async");
            call.putObject("arguments");
            putTasksCapability(call);
            JsonNode task = service.callTool("async", call, selected);
            String opaqueId = task.path("taskId").asText();
            assertThat(task.path("resultType").asText()).isEqualTo("task");
            assertThat(opaqueId).isNotBlank().isNotEqualTo("backend-task-secret-1");
            assertThat(stored.get(opaqueId)).isPresent();
            assertThat(toolCalls).hasValue(1);

            ObjectNode query = JSON.createObjectNode().put("taskId", opaqueId);
            putTasksCapability(query);
            assertThat(service.getTask(query, selected).path("taskId").asText()).isEqualTo(opaqueId);
            assertThat(polls).hasValue(1);
            assertThat(service.cancelTask(query, selected).path("resultType").asText())
                    .isEqualTo("complete");
            assertThat(cancellations).hasValue(1);

            assertThatThrownBy(() -> service.getTask(query, request(Map.of())))
                    .isInstanceOf(McpServiceException.class)
                    .hasMessage("Task not found");
            assertThatThrownBy(() -> service.getTask(query, request(Map.of(HEADER, List.of("other-gateway")))))
                    .isInstanceOf(McpServiceException.class);
            assertThat(polls).hasValue(1);
            GatewayRecord current = gateway.get();
            gateway.set(changed(current, current.visibility(), current.ownerId(), false));
            assertThatThrownBy(() -> service.getTask(query, selected)).isInstanceOf(McpServiceException.class);
            assertThat(polls).hasValue(1);
        }
    }

    private static void putTasksCapability(ObjectNode params) {
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject("io.modelcontextprotocol/tasks");
    }

    @Test
    void tasksCapabilityIsRejectedBeforeAnyUpstreamCall() throws Exception {
        AtomicReference<GatewayRecord> current = new AtomicReference<>(gateway("http://127.0.0.1:1/mcp"));
        RegistryMcpGatewayService service = service(registry(current, new AtomicInteger()), upstream(), true, null);
        ObjectNode params = parameters();
        params.putObject("_meta")
                .putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("extensions")
                .putObject("io.modelcontextprotocol/tasks");
        assertThatThrownBy(() -> service.callTool("echo", params, request(Map.of(HEADER, List.of("direct-1")))))
                .isInstanceOf(McpServiceException.class)
                .hasMessageContaining("Tasks are not enabled");
    }

    private static RegistryMcpGatewayService service(
            RegistryStore registry, McpUpstreamClient upstream, boolean enabled, ServerRecord scope) {
        return new RegistryMcpGatewayService(
                registry,
                upstream,
                unavailableTasks(),
                null,
                scope,
                null,
                null,
                null,
                null,
                PlatformRuntimeMetrics.disabled(),
                null,
                new McpAppsPolicy(false),
                PluginPipeline.disabled(),
                enabled);
    }

    private static GatewayRequest request(Map<String, List<String>> headers) {
        return new GatewayRequest("POST", "/mcp", null, headers, new byte[0], null)
                .withPrincipal(Principal.bootstrap());
    }

    private static ObjectNode parameters() {
        ObjectNode params = JSON.createObjectNode().put("name", "echo");
        params.putObject("arguments");
        return params;
    }

    private static ObjectNode complete() {
        ObjectNode result = JSON.createObjectNode().put("resultType", "complete");
        result.putArray("content");
        return result;
    }

    private static GatewayRecord gateway(String url) {
        return new GatewayRecord(
                "direct-1",
                "direct",
                url,
                "streamable-http",
                "open",
                null,
                true,
                Visibility.PUBLIC,
                null,
                null,
                Map.of(),
                List.of(),
                1L,
                1L,
                5L,
                0,
                0,
                0,
                GatewayMode.DIRECT_PROXY);
    }

    private static GatewayRecord changed(GatewayRecord old, Visibility visibility, String owner, boolean enabled) {
        return new GatewayRecord(
                old.id(),
                old.name(),
                old.url(),
                old.transport(),
                old.authType(),
                old.oauthConfig(),
                enabled,
                visibility,
                old.teamId(),
                owner,
                old.addHeaders(),
                old.removeHeaders(),
                old.createdAt(),
                old.updatedAt() + 1,
                old.version() + 1,
                old.toolCount(),
                old.promptCount(),
                old.resourceCount(),
                old.mode());
    }

    private static RegistryStore registry(AtomicReference<GatewayRecord> current, AtomicInteger fullReads) {
        return (RegistryStore) Proxy.newProxyInstance(
                RegistryStore.class.getClassLoader(),
                new Class<?>[] {RegistryStore.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getGatewayPreviewMetadata" -> Optional.of(GatewayPreviewMetadata.from(current.get()));
                    case "getGateway" -> {
                        fullReads.incrementAndGet();
                        yield Optional.of(current.get());
                    }
                    default ->
                        throw new AssertionError(
                                "Direct Proxy may not enumerate cached Tools/Gateways: " + method.getName());
                });
    }

    private static McpUpstreamClient upstream() {
        return upstream(null);
    }

    private static McpUpstreamClient upstream(GatewayGovernanceService governance) {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = UpstreamTestAccess.oauthTokenProvider(
                ApacheHttpTestClients.bounded(http), Duration.ofSeconds(5), 64 * 1024, 0, policy);
        return UpstreamTestAccess.mcpClient(
                ApacheHttpTestClients.bounded(http),
                Duration.ofSeconds(5),
                64 * 1024,
                policy,
                oauth,
                PlatformRuntimeMetrics.disabled(),
                TelemetryTracer.disabled(),
                governance);
    }

    /** Persists Tasks across Dispatcher instances through the same TaskStore contract as JDBC. */
    private static final class DurableTaskStore implements TaskStore {
        private final java.util.Map<String, TaskBinding> bindings = new ConcurrentHashMap<>();

        @Override
        public TaskBinding create(TaskBinding value) {
            bindings.put(value.id(), value);
            return value;
        }

        @Override
        public Optional<TaskBinding> get(String id) {
            return Optional.ofNullable(bindings.get(id));
        }

        @Override
        public boolean delete(String id) {
            return bindings.remove(id) != null;
        }

        @Override
        public boolean acquirePollLease(String id, String owner, long until, long now) {
            return false;
        }

        @Override
        public void updateRuntimeHints(String id, Long expiresAt, Long interval, long now) {}

        @Override
        public void completePoll(String id, String owner, Long next, long now) {}

        @Override
        public void failPoll(String id, String owner, Long next, long now) {}

        @Override
        public void updateStatusFingerprint(String id, String fingerprint, long now) {}
    }

    private static TaskStore unavailableTasks() {
        return new TaskStore() {
            @Override
            public boolean available() {
                return false;
            }

            @Override
            public TaskBinding create(TaskBinding value) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Optional<TaskBinding> get(String id) {
                return Optional.empty();
            }

            @Override
            public boolean delete(String id) {
                return false;
            }

            @Override
            public boolean acquirePollLease(String id, String owner, long until, long now) {
                return false;
            }

            @Override
            public void updateRuntimeHints(String id, Long expiresAt, Long poll, long now) {}

            @Override
            public void completePoll(String id, String owner, Long next, long now) {}

            @Override
            public void failPoll(String id, String owner, Long next, long now) {}

            @Override
            public void updateStatusFingerprint(String id, String fingerprint, long now) {}
        };
    }

    private interface BackendReply {
        ObjectNode respond(JsonNode request, com.sun.net.httpserver.HttpExchange exchange) throws Exception;
    }

    private static final class Backend implements AutoCloseable {
        private final HttpServer server;

        Backend(BackendReply reply) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
                    ObjectNode response = JSON.createObjectNode().put("jsonrpc", "2.0");
                    response.set("id", request.get("id").deepCopy());
                    response.set("result", reply.respond(request, exchange));
                    byte[] bytes = response.toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } catch (Exception problem) {
                    byte[] bytes = "{}".getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(500, bytes.length);
                    exchange.getResponseBody().write(bytes);
                } finally {
                    exchange.close();
                }
            });
            server.start();
        }

        String url() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
