#!/usr/bin/env python3
from pathlib import Path

root=Path.cwd()

# Add focused bounded-pipeline tests.
pt=root/'core/src/test/java/icu/funkye/clever/plugins/PluginPipelineAgentTest.java'
pt.write_text(r'''package icu.funkye.clever.plugins;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PluginPipelineAgentTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test void preTransformsParametersAndHeadersAndEnforceDenyStopsStage() throws Exception {
        CleverPlugin transform = new CleverPlugin() {
            public String name(){return "agent-transform";}
            public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_PRE_INVOKE);}
            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c){
                ObjectNode p=c.mutablePayload();
                ((ObjectNode)p.get("parameters")).put("query","safe");
                ((ObjectNode)p.get("headers")).remove("x-drop");
                ((ObjectNode)p.get("headers")).put("x-keep","plugin");
                return PluginDecision.allow(p);
            }
        };
        try (PluginPipeline p=pipeline(transform)) {
            AgentInvocationInput out=p.beforeAgent("a1",JSON.createObjectNode().put("query","client"),
                    JSON.createObjectNode().put("x-drop","secret").put("x-keep","client"),null,"s","model");
            assertThat(out.parameters().path("query").asText()).isEqualTo("safe");
            assertThat(out.headers().has("x-drop")).isFalse();
            assertThat(out.headers().path("x-keep").asText()).isEqualTo("plugin");
        }

        CleverPlugin deny=new CleverPlugin(){
            public String name(){return "deny";} public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_PRE_INVOKE);}
            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c){return PluginDecision.deny("agent blocked");}
        };
        try (PluginPipeline p=pipeline(deny)) {
            assertThatThrownBy(() -> p.beforeAgent("a1",JSON.createObjectNode(),JSON.createObjectNode(),null,"s","model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,e->assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.DENIED));
        }
    }

    @Test void postIsObservationOnlyAndFailOpenEvenForEnforcePlugin() {
        AtomicInteger calls=new AtomicInteger();
        CleverPlugin broken=new CleverPlugin(){
            public String name(){return "post-broken";} public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_POST_INVOKE);}
            public PluginDecision onAgentPostInvoke(AgentPostInvokeContext c){calls.incrementAndGet();throw new IllegalStateException("boom");}
        };
        try (PluginPipeline p=pipeline(broken)) {
            p.observeAgentPost("a1",JSON.createObjectNode().put("ok",true),true,null,"s","model");
            assertThat(calls).hasValue(1);
        }
    }

    @Test void preStageDeadlineBoundsSlowAgentPlugin() throws Exception {
        CleverPlugin slow=new CleverPlugin(){
            public String name(){return "slow";} public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_PRE_INVOKE);}
            public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c){try{Thread.sleep(150);}catch(InterruptedException e){Thread.currentThread().interrupt();}return PluginDecision.allow(c.mutablePayload());}
        };
        try (PluginPipeline p=new PluginPipeline(new PluginRegistry(true,List.of(slow)),
                new PluginExecutionSettings(Duration.ofMillis(200),Duration.ofMillis(35),2))) {
            assertThatThrownBy(() -> p.beforeAgent("a1",JSON.createObjectNode(),JSON.createObjectNode(),null,"s","model"))
                    .isInstanceOfSatisfying(PluginExecutionException.class,e->assertThat(e.kind()).isEqualTo(PluginExecutionException.Kind.TIMEOUT));
        }
    }

    private static PluginPipeline pipeline(CleverPlugin plugin){return new PluginPipeline(new PluginRegistry(true,List.of(plugin)),new PluginExecutionSettings(Duration.ofMillis(250),Duration.ofMillis(500),4));}
}
''')

# Extend the existing real A2A loopback E2E with agent-specific hooks and header security.
a2a=root/'core/src/test/java/icu/funkye/clever/a2a/RegistryA2APluginE2ETest.java'
t=a2a.read_text()
anchor='''    private static RegistryMcpGatewayService service(A2AAgentRecord agent,A2AExecutor executor,PluginPipeline p){'''
method=r'''    @Test
    void agentHooksTransformParamsRefilterHeadersAndPostFailureIsFailOpen() throws Exception {
        AtomicInteger network = new AtomicInteger();
        AtomicReference<JsonNode> receivedBody = new AtomicReference<>();
        AtomicReference<com.sun.net.httpserver.Headers> receivedHeaders = new AtomicReference<>();
        HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        http.createContext("/a2a", exchange -> {
            network.incrementAndGet();
            receivedBody.set(JSON.readTree(exchange.getRequestBody()));
            receivedHeaders.set(exchange.getRequestHeaders());
            byte[] response="{\"jsonrpc\":\"2.0\",\"result\":{\"ok\":true},\"id\":\"up\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("content-type","application/json");
            exchange.sendResponseHeaders(200,response.length);exchange.getResponseBody().write(response);exchange.close();
        });
        http.start();
        try {
            A2AAgentRecord agent = new A2AAgentRecord("a1", "planner",
                    "http://127.0.0.1:" + http.getAddress().getPort() + "/a2a", "jsonrpc", "1.0", null,
                    List.of(), "none", null, List.of("x-keep","x-drop","authorization","cookie","x-vault-tokens"), 2_000L,
                    true, Visibility.PUBLIC, null, null, 1, 1, 0);
            A2AExecutor executor = new A2AExecutor(HttpClient.newHttpClient(), Duration.ofSeconds(2), 64 * 1024,
                    new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            AtomicInteger postCalls=new AtomicInteger();
            CleverPlugin plugin=new CleverPlugin(){
                public String name(){return "agent-policy";}
                public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_PRE_INVOKE,PluginHook.AGENT_POST_INVOKE);}
                public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c){
                    ObjectNode p=c.mutablePayload();
                    ((ObjectNode)p.get("parameters")).put("query","agent-pre");
                    ObjectNode h=(ObjectNode)p.get("headers");h.remove("x-drop");h.put("x-keep","plugin");h.put("authorization","Bearer injected");h.put("cookie","evil=1");h.put("x-vault-tokens","vault-secret");h.put("x-not-whitelisted","nope");
                    return PluginDecision.allow(p);
                }
                public PluginDecision onAgentPostInvoke(AgentPostInvokeContext c){postCalls.incrementAndGet();throw new IllegalStateException("post failure must not fail response");}
            };
            try(PluginPipeline pipeline=pipeline(plugin)){
                RegistryMcpGatewayService service=service(agent,executor,pipeline);
                var params=JSON.createObjectNode();params.set("arguments",JSON.createObjectNode().set("params",JSON.createObjectNode().put("query","client")));
                GatewayRequest req=new GatewayRequest("POST","/mcp",null,Map.of(
                        "x-keep",List.of("client"),"x-drop",List.of("drop"),"authorization",List.of("Bearer caller"),
                        "cookie",List.of("sid=caller"),"x-vault-tokens",List.of("caller-vault")),new byte[0],new InetSocketAddress("127.0.0.1",1)).withPrincipal(Principal.bootstrap());
                JsonNode result=service.callTool("a2a_planner",params,req);
                assertThat(result.path("isError").asBoolean()).isFalse();
                assertThat(receivedBody.get().path("params").path("query").asText()).isEqualTo("agent-pre");
                assertThat(receivedHeaders.get().getFirst("x-keep")).isEqualTo("plugin");
                assertThat(receivedHeaders.get().getFirst("x-drop")).isNull();
                assertThat(receivedHeaders.get().getFirst("authorization")).isNull();
                assertThat(receivedHeaders.get().getFirst("cookie")).isNull();
                assertThat(receivedHeaders.get().getFirst("x-vault-tokens")).isNull();
                assertThat(receivedHeaders.get().getFirst("x-not-whitelisted")).isNull();
                assertThat(postCalls).hasValue(1);assertThat(network).hasValue(1);
            }
        } finally { http.stop(0); }
    }

    @Test
    void agentPreDenyStopsA2ANetwork() throws Exception {
        AtomicInteger network=new AtomicInteger();
        HttpServer http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/a2a",e->{network.incrementAndGet();e.sendResponseHeaders(500,-1);e.close();});http.start();
        try {
            A2AAgentRecord agent=new A2AAgentRecord("a1","planner","http://127.0.0.1:"+http.getAddress().getPort()+"/a2a","jsonrpc","1.0",null,List.of(),"none",null,List.of(),2_000L,true,Visibility.PUBLIC,null,null,1,1,0);
            A2AExecutor executor=new A2AExecutor(HttpClient.newHttpClient(),Duration.ofSeconds(2),64*1024,new UpstreamTargetPolicy(Set.of("127.0.0.1"),false));
            CleverPlugin deny=new CleverPlugin(){public String name(){return "deny-agent";}public Set<PluginHook> hooks(){return Set.of(PluginHook.AGENT_PRE_INVOKE);}public PluginDecision onAgentPreInvoke(AgentPreInvokeContext c){return PluginDecision.deny("agent denied");}};
            try(PluginPipeline pipeline=pipeline(deny)){
                RegistryMcpGatewayService service=service(agent,executor,pipeline);var params=JSON.createObjectNode();params.set("arguments",JSON.createObjectNode().set("params",JSON.createObjectNode()));
                assertThatThrownBy(()->service.callTool("a2a_planner",params,request())).isInstanceOf(McpServiceException.class).hasMessage("agent denied");
                assertThat(network).hasValue(0);
            }
        } finally {http.stop(0);}
    }

'''
if anchor not in t: raise SystemExit('RegistryA2APluginE2ETest helper anchor missing')
a2a.write_text(t.replace(anchor,method+anchor,1))

# Add external MCP agent payload shape and credential-minimization test.
ext=root/'core/src/test/java/icu/funkye/clever/upstream/ExternalMcpPluginHttpE2ETest.java'
e=ext.read_text()
anchor='''    @Test void invalidSchemeIsRejectedBeforeInvocation() {'''
method=r'''    @Test void agentHooksUseContextForgeA2AShapesAndNoCallerTransportCredential() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String,JsonNode> seen=new java.util.concurrent.ConcurrentHashMap<>();
        AtomicReference<String> auth=new AtomicReference<>();
        try(TestServer server=new TestServer((x,b)->{
            String hook=x.getRequestHeaders().getFirst("Mcp-Name");seen.put(hook,b.deepCopy());auth.set(x.getRequestHeaders().getFirst("Authorization"));
            if("agent_pre_invoke".equals(hook)) return complete(b.path("id"),Map.of("continue_processing",true,"modified_payload",Map.of("agent_id","a1","messages",java.util.List.of(),"parameters",Map.of("query","safe"),"headers",Map.of("x-request-id","plugin"))));
            return complete(b.path("id"),Map.of("continue_processing",true));
        })){
            ExternalMcpPlugin remote=plugin(server.url(),PluginMode.ENFORCE,Set.of(PluginHook.AGENT_PRE_INVOKE,PluginHook.AGENT_POST_INVOKE));
            PluginDecision pre=remote.onAgentPreInvoke(new AgentPreInvokeContext("a1",JSON.createObjectNode().put("query","client"),JSON.createObjectNode().put("x-request-id","r1"),"alice","api_token",Set.of("a2a.invoke"),Set.of("team-a"),"server-1","model"));
            assertThat(pre.value().path("parameters").path("query").asText()).isEqualTo("safe");
            remote.onAgentPostInvoke(new AgentPostInvokeContext("a1",JSON.createObjectNode().put("result","ok"),true,"alice","api_token",Set.of("a2a.invoke"),Set.of("team-a"),"server-1","model"));
            JsonNode preArgs=seen.get("agent_pre_invoke").path("params").path("arguments");
            assertThat(preArgs.path("payload").path("agent_id").asText()).isEqualTo("a1");
            assertThat(preArgs.path("payload").path("messages").get(0).path("role").asText()).isEqualTo("user");
            assertThat(preArgs.path("payload").path("parameters").path("query").asText()).isEqualTo("client");
            assertThat(preArgs.path("context").path("subject").asText()).isEqualTo("alice");
            JsonNode post=seen.get("agent_post_invoke").path("params").path("arguments").path("payload");
            assertThat(post.path("messages").get(0).path("role").asText()).isEqualTo("assistant");
            assertThat(post.path("tool_calls").isNull()).isTrue();
            assertThat(auth.get()).isNull();
        }
    }

'''
if anchor not in e: raise SystemExit('ExternalMcpPluginHttpE2ETest invalidScheme anchor missing')
ext.write_text(e.replace(anchor,method+anchor,1))

print('added agent pipeline, real A2A security, deny, post fail-open, and external MCP payload E2E tests')
