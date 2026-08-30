#!/usr/bin/env python3
from pathlib import Path

root=Path.cwd()
test=root/'core/src/test/java/icu/funkye/clever/upstream/ExternalMcpPluginHttpE2ETest.java'
t=test.read_text()
anchor='''    @Test void invalidSchemeIsRejectedBeforeInvocation() {
'''
method=r'''    @Test void promptAndResourceHooksUseContextForgeShapesWithoutCallerCredentials() throws Exception {
        java.util.concurrent.ConcurrentHashMap<String, JsonNode> seen = new java.util.concurrent.ConcurrentHashMap<>();
        AtomicReference<String> authorization = new AtomicReference<>();
        try (TestServer server = new TestServer((e,b) -> {
            String hook = e.getRequestHeaders().getFirst("Mcp-Name");
            seen.put(hook, b.deepCopy());
            authorization.set(e.getRequestHeaders().getFirst("Authorization"));
            return switch (hook) {
                case "prompt_pre_fetch" -> complete(b.path("id"), Map.of("continue_processing", true,
                        "modified_payload", Map.of("name", "hello", "args", Map.of("name", "safe"))));
                case "prompt_post_fetch" -> complete(b.path("id"), Map.of("continue_processing", true,
                        "modified_payload", Map.of("name", "hello", "result", Map.of("post", true))));
                case "resource_pre_fetch" -> complete(b.path("id"), Map.of("continue_processing", true,
                        "modified_payload", Map.of("uri", "demo://rewritten", "metadata", Map.of("checked", true))));
                case "resource_post_fetch" -> complete(b.path("id"), Map.of("continue_processing", true,
                        "modified_payload", Map.of("uri", "demo://rewritten", "content", Map.of("uri", "demo://rewritten", "text", "filtered"))));
                default -> throw new IllegalArgumentException("unexpected hook " + hook);
            };
        })) {
            ExternalMcpPlugin remote = plugin(server.url(), PluginMode.ENFORCE, Set.of(
                    PluginHook.PROMPT_PRE_FETCH, PluginHook.PROMPT_POST_FETCH,
                    PluginHook.RESOURCE_PRE_FETCH, PluginHook.RESOURCE_POST_FETCH));
            PluginDecision ppre = remote.onPromptPreFetch(new PromptPreFetchContext("hello",
                    JSON.createObjectNode().put("name", "client"), "alice", "bearer",
                    Set.of("prompts.read"), Set.of("team-a"), "server-1", "model"));
            assertThat(ppre.value().path("name").asText()).isEqualTo("safe");
            PluginDecision ppost = remote.onPromptPostFetch(new PromptPostFetchContext("hello",
                    JSON.createObjectNode(), JSON.createObjectNode().put("before", true), "alice", "bearer",
                    Set.of("prompts.read"), Set.of("team-a"), "server-1", "model"));
            assertThat(ppost.value().path("post").asBoolean()).isTrue();
            PluginDecision rpre = remote.onResourcePreFetch(new ResourcePreFetchContext("demo://original",
                    JSON.createObjectNode(), "alice", "bearer", Set.of("resources.read"), Set.of("team-a"), "server-1", "model"));
            assertThat(rpre.value().path("uri").asText()).isEqualTo("demo://rewritten");
            assertThat(rpre.value().path("metadata").path("checked").asBoolean()).isTrue();
            PluginDecision rpost = remote.onResourcePostFetch(new ResourcePostFetchContext("demo://rewritten",
                    JSON.createObjectNode().put("uri", "demo://rewritten").put("text", "raw"), "alice", "bearer",
                    Set.of("resources.read"), Set.of("team-a"), "server-1", "model"));
            assertThat(rpost.value().path("text").asText()).isEqualTo("filtered");

            JsonNode promptPre = seen.get("prompt_pre_fetch").path("params").path("arguments");
            assertThat(promptPre.path("plugin_name").asText()).isEqualTo("remote");
            assertThat(promptPre.path("payload").path("name").asText()).isEqualTo("hello");
            assertThat(promptPre.path("payload").path("args").path("name").asText()).isEqualTo("client");
            assertThat(promptPre.path("context").path("subject").asText()).isEqualTo("alice");
            assertThat(promptPre.path("context").has("authorization")).isFalse();
            JsonNode resourcePre = seen.get("resource_pre_fetch").path("params").path("arguments").path("payload");
            assertThat(resourcePre.path("uri").asText()).isEqualTo("demo://original");
            assertThat(resourcePre.path("metadata").isObject()).isTrue();
            JsonNode resourcePost = seen.get("resource_post_fetch").path("params").path("arguments").path("payload");
            assertThat(resourcePost.path("uri").asText()).isEqualTo("demo://rewritten");
            assertThat(resourcePost.path("content").path("text").asText()).isEqualTo("raw");
            assertThat(authorization.get()).isNull();
        }
    }

'''
if anchor not in t: raise SystemExit('ExternalMcpPluginHttpE2ETest anchor missing')
test.write_text(t.replace(anchor,method+anchor,1))
print('added external prompt/resource MCP payload and credential-minimization E2E')
