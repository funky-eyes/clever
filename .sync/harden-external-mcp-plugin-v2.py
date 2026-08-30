from pathlib import Path

# Explicitly re-review the same ServiceLoader call site after merging external plugins.
b=Path('scripts/native-image-dynamic-features.expected')
s=b.read_text()
s=s.replace('service-loader|core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java|List<CleverPlugin> installed = ServiceLoader.load(CleverPlugin.class).stream()',
'''service-loader|core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java|List<CleverPlugin> installed = new ArrayList<>(ServiceLoader.load(CleverPlugin.class).stream()''')
b.write_text(s)

old=Path('core/src/test/java/icu/funkye/clever/plugins/ExternalMcpPluginTest.java')
if old.exists(): old.unlink()

Path('core/src/test/java/icu/funkye/clever/plugins/ExternalMcpPluginSettingsTest.java').write_text(r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;

class ExternalMcpPluginSettingsTest {
    @Test void rejectsCredentialFieldsBeforeAnyNetworkClientIsNeeded() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"tool_pre_invoke\"],\"token\":\"secret\"}]", null))
                .hasMessageContaining("must not embed credentials");
    }

    @Test void rejectsUnsupportedHooksBeforeConstructingRuntimePlugin() {
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse(
                "[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"resource_pre_fetch\"]}]", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("currently support only");
    }
}
''')

Path('core/src/test/java/icu/funkye/clever/upstream/ExternalMcpPluginHttpE2ETest.java').write_text(r'''package icu.funkye.clever.upstream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.plugins.*;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ExternalMcpPluginHttpE2ETest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void realMcpRoundTripUsesCompatiblePayloadAndNeverForwardsCallerCredentials() throws Exception {
        AtomicReference<JsonNode> requestBody = new AtomicReference<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        try (TestServer server = new TestServer((exchange, body) -> {
            requestBody.set(body.deepCopy());
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            return complete(body.path("id"), Map.of("continue_processing", true,
                    "modified_payload", Map.of("name", "weather", "args", Map.of("city", "safe"))));
        })) {
            ExternalMcpPlugin plugin = plugin(server.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE));
            ToolPreInvokeContext context = new ToolPreInvokeContext("weather", JSON.createObjectNode().put("city", "client"),
                    "alice", "bearer", Set.of("tools.execute"), Set.of("team-a"), "server-1", "model");
            PluginDecision decision = plugin.onToolPreInvoke(context);
            assertThat(decision.value().path("city").asText()).isEqualTo("safe");
            JsonNode sent = requestBody.get();
            assertThat(sent.path("method").asText()).isEqualTo("tools/call");
            assertThat(sent.path("params").path("arguments").path("payload").path("name").asText()).isEqualTo("weather");
            assertThat(sent.path("params").path("arguments").path("payload").path("headers").isEmpty()).isTrue();
            assertThat(sent.path("params").path("arguments").path("context").path("subject").asText()).isEqualTo("alice");
            assertThat(sent.path("params").path("arguments").path("context").path("permissions").toString()).contains("tools.execute");
            assertThat(authorization.get()).isNull();
        }
    }

    @Test void violationMalformedShapeAndToolIdentityRewriteAreRejected() throws Exception {
        try (TestServer denied = new TestServer((e,b) -> complete(b.path("id"), Map.of(
                "continue_processing", false, "violation", Map.of("reason", "policy denied"))))) {
            assertThat(plugin(denied.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                    .onToolPreInvoke(pre()).allowed()).isFalse();
        }
        try (TestServer malformed = new TestServer((e,b) -> complete(b.path("id"), Map.of(
                "modified_payload", Map.of("name", "weather", "args", Map.of()))))) {
            assertThatThrownBy(() -> plugin(malformed.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                    .onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("continue_processing");
        }
        try (TestServer changed = new TestServer((e,b) -> complete(b.path("id"), Map.of(
                "continue_processing", true, "modified_payload", Map.of("name", "other", "args", Map.of()))))) {
            assertThatThrownBy(() -> plugin(changed.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                    .onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("tool identity");
        }
    }

    @Test void postHookMapsOnlyResultAndAmbiguousViolationIsRejected() throws Exception {
        try (TestServer server = new TestServer((e,b) -> complete(b.path("id"), Map.of(
                "continue_processing", true,
                "modified_payload", Map.of("name", "weather", "result", Map.of("redacted", true)))))) {
            ExternalMcpPlugin plugin = plugin(server.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_POST_INVOKE));
            ToolPostInvokeContext context = new ToolPostInvokeContext("weather", JSON.createObjectNode(),
                    JSON.createObjectNode().put("secret", "x"), "alice", "bearer", Set.of(), Set.of(), "", "model");
            assertThat(plugin.onToolPostInvoke(context).value().path("redacted").asBoolean()).isTrue();
        }
        try (TestServer ambiguous = new TestServer((e,b) -> complete(b.path("id"), Map.of(
                "continue_processing", true, "violation", Map.of("reason", "ambiguous"))))) {
            assertThatThrownBy(() -> plugin(ambiguous.url(), PluginMode.ENFORCE, Set.of(PluginHook.TOOL_PRE_INVOKE))
                    .onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("cannot include violation");
        }
    }

    @Test void invalidSchemeIsRejectedBeforeInvocation() {
        assertThatThrownBy(() -> new ExternalMcpPlugin("remote", "", "", "file:///tmp/plugin", PluginMode.ENFORCE,
                10, Set.of(PluginHook.TOOL_PRE_INVOKE), Set.of(), client()))
                .hasMessageContaining("absolute http/https");
    }

    private static ToolPreInvokeContext pre() {
        return new ToolPreInvokeContext("weather", JSON.createObjectNode(), "alice", "bearer", Set.of(), Set.of(), "", "model");
    }
    private static ExternalMcpPlugin plugin(String url, PluginMode mode, Set<PluginHook> hooks) {
        return new ExternalMcpPlugin("remote", "test", "1", url, mode, 10, hooks, Set.of("external"), client());
    }
    private static McpUpstreamClient client() {
        HttpClient http = HttpClient.newHttpClient();
        UpstreamTargetPolicy policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
        GatewayOAuthTokenProvider oauth = new GatewayOAuthTokenProvider(http, Duration.ofSeconds(2), 128 * 1024, 0, policy);
        return new McpUpstreamClient(http, Duration.ofSeconds(2), 128 * 1024, policy, oauth,
                PlatformRuntimeMetrics.disabled(), TelemetryTracer.disabled());
    }
    private static String complete(JsonNode id, Map<String,Object> structured) throws Exception {
        var root = JSON.createObjectNode(); root.put("jsonrpc", "2.0"); root.set("id", id.deepCopy());
        var result = root.putObject("result"); result.put("resultType", "complete"); result.set("structuredContent", JSON.valueToTree(structured));
        return JSON.writeValueAsString(root);
    }
    private interface Responder { String respond(HttpExchange exchange, JsonNode body) throws Exception; }
    private static final class TestServer implements AutoCloseable {
        final HttpServer server;
        TestServer(Responder responder) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/mcp", exchange -> {
                try {
                    JsonNode body = JSON.readTree(exchange.getRequestBody());
                    byte[] out = responder.respond(exchange, body).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("content-type", "application/json");
                    exchange.sendResponseHeaders(200, out.length); exchange.getResponseBody().write(out);
                } catch (Exception failure) { throw new RuntimeException(failure); }
                finally { exchange.close(); }
            });
            server.start();
        }
        String url() { return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp"; }
        @Override public void close() { server.stop(0); }
    }
}
''')
print('hardened external MCP plugin native review and HTTP E2E')
