from pathlib import Path

P=Path('core/src/main/java/icu/funkye/clever/plugins')
T=Path('core/src/test/java/icu/funkye/clever/plugins')

(P/'ExternalPluginCodec.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;

/** Strict ContextForge-compatible PluginResult decoder. */
final class ExternalPluginCodec {
    private ExternalPluginCodec() {}

    static PluginDecision decode(JsonNode mcpResult, PluginHook hook, JsonNode unchanged) {
        if (mcpResult == null || !mcpResult.isObject()) throw new IllegalArgumentException("external plugin MCP result must be an object");
        if (!"complete".equals(mcpResult.path("resultType").asText())) {
            throw new IllegalArgumentException("external plugin must return a complete MCP result");
        }
        JsonNode body = mcpResult.get("structuredContent");
        if (body == null || !body.isObject()) throw new IllegalArgumentException("external plugin structuredContent must be an object");
        JsonNode continueNode = body.get("continue_processing");
        if (continueNode == null || !continueNode.isBoolean()) throw new IllegalArgumentException("external plugin continue_processing must be boolean");
        boolean proceed = continueNode.booleanValue();
        JsonNode modified = body.get("modified_payload");
        JsonNode violation = body.get("violation");
        if (!proceed) {
            if (modified != null && !modified.isNull()) throw new IllegalArgumentException("blocked external plugin result cannot include modified_payload");
            String reason = violation != null && violation.isObject() ? text(violation, "reason") : null;
            if (reason == null || reason.isBlank()) reason = "Blocked by external plugin";
            return PluginDecision.deny(reason);
        }
        if (violation != null && !violation.isNull()) throw new IllegalArgumentException("continuing external plugin result cannot include violation");
        if (modified == null || modified.isNull()) return PluginDecision.allow(unchanged);
        if (!modified.isObject()) throw new IllegalArgumentException("external plugin modified_payload must be an object");
        String field = hook == PluginHook.TOOL_PRE_INVOKE ? "args" : "result";
        JsonNode value = modified.get(field);
        if (value == null || !value.isObject()) throw new IllegalArgumentException("external plugin modified_payload." + field + " must be an object");
        String returnedName = text(modified, "name");
        if (returnedName != null && !returnedName.isBlank()) {
            // Tool identity is immutable; caller validates the exact expected name before decoding.
        }
        return PluginDecision.allow(value);
    }

    static String payloadName(JsonNode mcpResult) {
        JsonNode body = mcpResult == null ? null : mcpResult.get("structuredContent");
        JsonNode modified = body == null ? null : body.get("modified_payload");
        return modified != null && modified.isObject() ? text(modified, "name") : null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value=node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
''')

(P/'ExternalMcpPlugin.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.McpUpstreamClient;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Out-of-process MCP Streamable HTTP plugin. Caller credentials/headers are never forwarded. */
public final class ExternalMcpPlugin implements CleverPlugin {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String name;
    private final String description;
    private final String version;
    private final PluginMode mode;
    private final int priority;
    private final Set<PluginHook> hooks;
    private final Set<String> tags;
    private final McpUpstreamClient upstream;
    private final GatewayRecord target;

    public ExternalMcpPlugin(String name, String description, String version, String url, PluginMode mode,
                             int priority, Set<PluginHook> hooks, Set<String> tags, McpUpstreamClient upstream) {
        this.name = required(name, "external plugin name");
        this.description = description == null ? "" : description.trim();
        this.version = version == null ? "" : version.trim();
        this.mode = Objects.requireNonNull(mode, "mode");
        this.priority = priority;
        if (priority < -10000 || priority > 10000) throw new IllegalArgumentException("external plugin priority must be between -10000 and 10000");
        this.hooks = Set.copyOf(Objects.requireNonNull(hooks, "hooks"));
        if (this.hooks.isEmpty()) throw new IllegalArgumentException("external plugin hooks must not be empty");
        if (this.hooks.stream().anyMatch(v -> v != PluginHook.TOOL_PRE_INVOKE && v != PluginHook.TOOL_POST_INVOKE)) {
            throw new IllegalArgumentException("external MCP plugins currently support only tool_pre_invoke/tool_post_invoke");
        }
        this.tags = Set.copyOf(tags == null ? Set.of() : tags);
        this.upstream = Objects.requireNonNull(upstream, "upstream");
        java.net.URI uri;
        try { uri = java.net.URI.create(required(url, "external plugin url")); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("external plugin url is invalid", e); }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) || uri.getHost() == null) {
            throw new IllegalArgumentException("external plugin url must be absolute http/https");
        }
        this.target = new GatewayRecord("external-plugin:" + this.name, this.name, uri.toString(), "streamable-http", "open", null,
                true, icu.funkye.clever.registry.Visibility.PRIVATE, null, "system", Map.of(), List.of(), 0, 0, 1, 0, 0, 0);
    }

    @Override public String name() { return name; }
    @Override public String kind() { return "external-mcp"; }
    @Override public String description() { return description; }
    @Override public String version() { return version; }
    @Override public PluginMode mode() { return mode; }
    @Override public int priority() { return priority; }
    @Override public Set<PluginHook> hooks() { return hooks; }
    @Override public Set<String> tags() { return tags; }

    @Override public PluginDecision onToolPreInvoke(ToolPreInvokeContext context) {
        ObjectNode payload=JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("args", context.arguments().deepCopy());
        payload.set("headers", JSON.createObjectNode());
        return invoke(PluginHook.TOOL_PRE_INVOKE, payload, context.toolName(), contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.arguments());
    }

    @Override public PluginDecision onToolPostInvoke(ToolPostInvokeContext context) {
        ObjectNode payload=JSON.createObjectNode();
        payload.put("name", context.toolName());
        payload.set("result", context.result().deepCopy());
        return invoke(PluginHook.TOOL_POST_INVOKE, payload, context.toolName(), contextNode(context.subject(), context.credentialType(), context.permissions(), context.teams(), context.serverId(), context.audience()), context.result());
    }

    private PluginDecision invoke(PluginHook hook, ObjectNode payload, String toolName, ObjectNode context, com.fasterxml.jackson.databind.JsonNode unchanged) {
        try {
            ObjectNode args=JSON.createObjectNode();
            args.set("payload", payload);
            args.set("context", context);
            ObjectNode params=JSON.createObjectNode();
            params.set("arguments", args);
            GatewayRequest sanitized = new GatewayRequest("POST", "/external-plugin", null, Map.of(), new byte[0], null);
            var result=upstream.invoke(target, "tools/call", hook.wireName(), params, sanitized);
            String returnedName=ExternalPluginCodec.payloadName(result);
            if (returnedName != null && !returnedName.equals(toolName)) throw new IllegalArgumentException("external plugin cannot change tool identity");
            return ExternalPluginCodec.decode(result, hook, unchanged);
        } catch (RuntimeException e) { throw e; }
        catch (Exception e) { throw new IllegalStateException("external MCP plugin invocation failed", e); }
    }

    private static ObjectNode contextNode(String subject, String credentialType, Set<String> permissions, Set<String> teams, String serverId, String audience) {
        ObjectNode out=JSON.createObjectNode();
        if (subject != null) out.put("subject", subject);
        out.put("credentialType", credentialType == null ? "anonymous" : credentialType);
        ArrayNode p=out.putArray("permissions"); permissions.stream().sorted().forEach(p::add);
        ArrayNode t=out.putArray("teams"); if (teams != null) teams.stream().sorted().forEach(t::add);
        out.put("serverId", serverId == null ? "" : serverId);
        out.put("audience", audience == null ? "model" : audience);
        return out;
    }
    private static String required(String value,String field){if(value==null||value.isBlank())throw new IllegalArgumentException(field+" must not be blank");return value.trim();}
}
''')

(P/'ExternalMcpPluginSettings.java').write_text(r'''package icu.funkye.clever.plugins;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.upstream.McpUpstreamClient;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class ExternalMcpPluginSettings {
    private static final ObjectMapper JSON = new ObjectMapper();
    private ExternalMcpPluginSettings() {}

    public static List<CleverPlugin> fromSystem(McpUpstreamClient upstream) {
        return parse(System.getenv("CLEVER_EXTERNAL_MCP_PLUGINS_JSON"), upstream);
    }

    static List<CleverPlugin> parse(String raw, McpUpstreamClient upstream) {
        if (raw == null || raw.isBlank()) return List.of();
        try {
            JsonNode root=JSON.readTree(raw);
            if (!root.isArray()) throw new IllegalArgumentException("CLEVER_EXTERNAL_MCP_PLUGINS_JSON must be a JSON array");
            List<CleverPlugin> out=new ArrayList<>();
            for (JsonNode n:root) {
                if (!n.isObject()) throw new IllegalArgumentException("external plugin entry must be an object");
                rejectSecretFields(n);
                Set<PluginHook> hooks=new HashSet<>();
                JsonNode hs=n.get("hooks");
                if (hs==null||!hs.isArray()) throw new IllegalArgumentException("external plugin hooks must be an array");
                for(JsonNode h:hs){if(!h.isTextual())throw new IllegalArgumentException("external plugin hook must be text");hooks.add(PluginHook.parse(h.asText()));}
                PluginMode mode=PluginMode.parse(text(n,"mode",false)); if(mode==null) mode=PluginMode.ENFORCE;
                Set<String> tags=new HashSet<>(); JsonNode ts=n.get("tags"); if(ts!=null){if(!ts.isArray())throw new IllegalArgumentException("external plugin tags must be an array");for(JsonNode tag:ts){if(!tag.isTextual())throw new IllegalArgumentException("external plugin tag must be text");tags.add(tag.asText());}}
                out.add(new ExternalMcpPlugin(text(n,"name",true),text(n,"description",false),text(n,"version",false),text(n,"url",true),mode,n.path("priority").isMissingNode()?100:n.path("priority").intValue(),hooks,tags,upstream));
            }
            return List.copyOf(out);
        } catch (IllegalArgumentException e) { throw e; }
        catch (Exception e) { throw new IllegalArgumentException("Invalid CLEVER_EXTERNAL_MCP_PLUGINS_JSON", e); }
    }

    private static void rejectSecretFields(JsonNode n) {
        for(String f:List.of("headers","addHeaders","authorization","token","secret","password","apiKey","oauth","oauthConfig")) if(n.has(f)) throw new IllegalArgumentException("external plugin config must not embed credentials or headers: "+f);
    }
    private static String text(JsonNode n,String field,boolean required){JsonNode v=n.get(field);if(v==null||v.isNull()){if(required)throw new IllegalArgumentException("external plugin "+field+" is required");return null;}if(!v.isTextual())throw new IllegalArgumentException("external plugin "+field+" must be text");String s=v.asText().trim();if(required&&s.isEmpty())throw new IllegalArgumentException("external plugin "+field+" is required");return s;}
}
''')

# Registry overload merges ServiceLoader and external plugins before immutable snapshot validation.
r=Path('core/src/main/java/icu/funkye/clever/plugins/PluginRegistry.java'); s=r.read_text()
old='''    public static PluginRegistry discoverFromSystem() {\n        String raw = System.getenv("CLEVER_PLUGINS_ENABLED");\n        boolean enabled = raw == null || raw.isBlank() || Boolean.parseBoolean(raw);\n        List<CleverPlugin> installed = ServiceLoader.load(CleverPlugin.class).stream()\n                .map(ServiceLoader.Provider::get)\n                .toList();\n        return new PluginRegistry(enabled, installed);\n    }'''
new='''    public static PluginRegistry discoverFromSystem() { return discoverFromSystem(List.of()); }\n\n    public static PluginRegistry discoverFromSystem(Iterable<? extends CleverPlugin> additional) {\n        String raw = System.getenv("CLEVER_PLUGINS_ENABLED");\n        boolean enabled = raw == null || raw.isBlank() || Boolean.parseBoolean(raw);\n        List<CleverPlugin> installed = new ArrayList<>(ServiceLoader.load(CleverPlugin.class).stream()\n                .map(ServiceLoader.Provider::get).toList());\n        for (CleverPlugin plugin : additional) installed.add(Objects.requireNonNull(plugin, "additional plugin"));\n        return new PluginRegistry(enabled, installed);\n    }'''
if old not in s: raise SystemExit('registry anchor missing')
r.write_text(s.replace(old,new))

# Wire startup after upstream creation.
a=Path('core/src/main/java/icu/funkye/clever/CleverApplication.java'); s=a.read_text()
s=s.replace('''        PluginRegistry plugins = PluginRegistry.discoverFromSystem();''','''        PluginRegistry plugins = PluginRegistry.discoverFromSystem(ExternalMcpPluginSettings.fromSystem(upstream));''')
# import should be wildcard? find plugin imports and add explicit if missing
if 'import icu.funkye.clever.plugins.ExternalMcpPluginSettings;' not in s:
    marker='import icu.funkye.clever.plugins.PluginExecutionSettings;\n'
    if marker not in s: raise SystemExit('app import anchor missing')
    s=s.replace(marker,'import icu.funkye.clever.plugins.ExternalMcpPluginSettings;\n'+marker)
a.write_text(s)

(T/'ExternalMcpPluginTest.java').write_text(r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.upstream.GatewayOAuthTokenProvider;
import icu.funkye.clever.upstream.McpUpstreamClient;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ExternalMcpPluginTest {
    private static final ObjectMapper JSON=new ObjectMapper();

    @Test void realMcpRoundTripUsesCompatiblePayloadAndNeverForwardsCallerHeaders() throws Exception {
        AtomicReference<JsonNode> requestBody=new AtomicReference<>(); AtomicReference<String> auth=new AtomicReference<>();
        try(TestServer server=new TestServer((exchange,body)->{
            requestBody.set(body); auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            return complete(Map.of("continue_processing",true,"modified_payload",Map.of("name","weather","args",Map.of("city","safe"))));
        })) {
            ExternalMcpPlugin plugin=plugin(server.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE));
            var ctx=new ToolPreInvokeContext("weather",JSON.createObjectNode().put("city","client"),"alice","bearer",Set.of("tools.execute"),Set.of("team-a"),"server-1","model");
            PluginDecision decision=plugin.onToolPreInvoke(ctx);
            assertThat(decision.value().path("city").asText()).isEqualTo("safe");
            JsonNode sent=requestBody.get();
            assertThat(sent.path("method").asText()).isEqualTo("tools/call");
            assertThat(sent.path("params").path("arguments").path("payload").path("name").asText()).isEqualTo("weather");
            assertThat(sent.path("params").path("arguments").path("payload").path("headers").isEmpty()).isTrue();
            assertThat(sent.path("params").path("arguments").path("context").path("subject").asText()).isEqualTo("alice");
            assertThat(sent.toString()).doesNotContain("Bearer caller-secret");
            assertThat(auth.get()).isNull();
        }
    }

    @Test void violationBlocksAndMalformedOrIdentityChangingResultsFail() throws Exception {
        try(TestServer denied=new TestServer((e,b)->complete(Map.of("continue_processing",false,"violation",Map.of("reason","policy denied"))))) {
            assertThat(plugin(denied.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE)).onToolPreInvoke(pre()).allowed()).isFalse();
        }
        try(TestServer malformed=new TestServer((e,b)->complete(Map.of("modified_payload",Map.of("name","weather","args",Map.of()))))) {
            assertThatThrownBy(() -> plugin(malformed.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE)).onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class);
        }
        try(TestServer changed=new TestServer((e,b)->complete(Map.of("continue_processing",true,"modified_payload",Map.of("name","other","args",Map.of()))))) {
            assertThatThrownBy(() -> plugin(changed.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE)).onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("tool identity");
        }
    }

    @Test void settingsRejectCredentialFieldsUnsupportedHooksAndInvalidUrls() {
        McpUpstreamClient client=client();
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse("[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"tool_pre_invoke\"],\"token\":\"secret\"}]",client)).hasMessageContaining("must not embed credentials");
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse("[{\"name\":\"p\",\"url\":\"file:///tmp/x\",\"hooks\":[\"tool_pre_invoke\"]}]",client)).hasMessageContaining("http/https");
        assertThatThrownBy(() -> ExternalMcpPluginSettings.parse("[{\"name\":\"p\",\"url\":\"https://example.com/mcp\",\"hooks\":[\"resource_pre_fetch\"]}]",client)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void postHookMapsOnlyResultFieldAndRejectsAmbiguousViolation() throws Exception {
        try(TestServer server=new TestServer((e,b)->complete(Map.of("continue_processing",true,"modified_payload",Map.of("name","weather","result",Map.of("redacted",true)))))) {
            ExternalMcpPlugin p=plugin(server.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_POST_INVOKE));
            var c=new ToolPostInvokeContext("weather",JSON.createObjectNode(),JSON.createObjectNode().put("secret","x"),"alice","bearer",Set.of(),Set.of(),"","model");
            assertThat(p.onToolPostInvoke(c).value().path("redacted").asBoolean()).isTrue();
        }
        try(TestServer server=new TestServer((e,b)->complete(Map.of("continue_processing",true,"violation",Map.of("reason","ambiguous"))))) {
            assertThatThrownBy(() -> plugin(server.url(),PluginMode.ENFORCE,Set.of(PluginHook.TOOL_PRE_INVOKE)).onToolPreInvoke(pre())).isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static ToolPreInvokeContext pre(){return new ToolPreInvokeContext("weather",JSON.createObjectNode(),"alice","bearer",Set.of(),Set.of(),"","model");}
    private static ExternalMcpPlugin plugin(String url,PluginMode mode,Set<PluginHook> hooks){return new ExternalMcpPlugin("remote","test","1",url,mode,10,hooks,Set.of("external"),client());}
    private static McpUpstreamClient client(){HttpClient h=HttpClient.newHttpClient();UpstreamTargetPolicy p=new UpstreamTargetPolicy(Set.of("127.0.0.1"),false);GatewayOAuthTokenProvider o=new GatewayOAuthTokenProvider(h,Duration.ofSeconds(2),128*1024,0,p);return new McpUpstreamClient(h,Duration.ofSeconds(2),128*1024,p,o,PlatformRuntimeMetrics.disabled(),TelemetryTracer.disabled());}
    private static String complete(Map<String,Object> structured) throws Exception {var root=JSON.createObjectNode();root.put("jsonrpc","2.0");root.put("id","1");var result=root.putObject("result");result.put("resultType","complete");result.set("structuredContent",JSON.valueToTree(structured));return JSON.writeValueAsString(root);}
    private interface Responder {String respond(com.sun.net.httpserver.HttpExchange e,JsonNode body) throws Exception;}
    private static final class TestServer implements AutoCloseable {final HttpServer server; TestServer(Responder r)throws Exception{server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/mcp",e->{try{JsonNode b=JSON.readTree(e.getRequestBody());byte[] out=r.respond(e,b).getBytes(StandardCharsets.UTF_8);e.getResponseHeaders().set("content-type","application/json");e.sendResponseHeaders(200,out.length);e.getResponseBody().write(out);}catch(Exception x){throw new RuntimeException(x);}finally{e.close();}});server.start();}String url(){return "http://127.0.0.1:"+server.getAddress().getPort()+"/mcp";}public void close(){server.stop(0);}}
}
''')

print('materialized external MCP plugin adapter and tests')
