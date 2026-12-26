package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmUrlRewritesTest {
    static final String CHAT =
            """
            [{"name":"chat","hosts":["127.0.0.1"],"match":"^/(?:pjt/)?chat$","rewrite":"/v1/chat/completions"}]
            """;

    @Test
    void selectsTheEffectiveEndpointBeforeAnySnapshotOrHttpPlugin() throws Exception {
        var selected = new AtomicReference<String>();
        var router = new Router();
        router.configureLlmHttpSnapshot((request, rejected) -> {
            selected.set(request.path());
            throw new BoundedSnapshot.SnapshotUnavailableException();
        });
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(transport, Duration.ofSeconds(3), 4096, 4096)) {
            var callers = new LlmCallerAccess(null, null, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            new OpenAiApi(callers, adapter, 4096).register(router);
            LlmUrlRewrites.configure(router, CHAT);
            try (var gateway = new NettyHttp1TestServer(router)) {
                var response = gateway.post("/chat", null, "{}");
                assertThat(response.statusCode()).isEqualTo(503);
                assertThat(selected.get()).isEqualTo("/v1/chat/completions");
            }
        }
    }

    @Test
    void disablesRewritesByDefaultAndOnlyInstallsOneActiveConfiguration() {
        var router = new Router();
        var request = request("GET", "/legacy/a", "one.api.test");
        LlmUrlRewrites.configure(router, null);
        LlmUrlRewrites.configure(router, "    ");
        LlmUrlRewrites.configure(router, "[]");
        assertThat(router.rewriteLlmRequest(request)).isSameAs(request);
        var rules = rule("^/legacy/(.*)$", "/mounted/$1");
        LlmUrlRewrites.configure(router, rules);
        assertThatThrownBy(() -> LlmUrlRewrites.configure(router, rules)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void invalidRulesStopStartupWithoutEchoingAnyPartOfTheConfiguration() {
        String valid = rule("^/chat$", "/v1/chat/completions");
        String one = valid.substring(1, valid.length() - 1);
        for (String invalid : List.of(
                "not-json",
                "{}",
                "null",
                "false",
                "[null]",
                "[{}]",
                valid + " []",
                valid.replace("\"hosts\":", "\"hosts\":[],\"hosts\":"),
                valid.replace("\"hosts\"", "\"private-secret\""),
                "[" + String.join(",", java.util.Collections.nCopies(33, one)) + "]",
                " ".repeat(65537) + "[]",
                valid.replace("[\"*.api.test\"]", "null"),
                valid.replace("[\"*.api.test\"]", "[]"),
                valid.replace("[\"*.api.test\"]", "[1]"),
                valid.replace("*.api.test", "*"),
                valid.replace("*.api.test", "https://a.example"),
                valid.replace("*.api.test", "a.example\",\"A.EXAMPLE"),
                valid.replace("\"^/chat$\"", "null"),
                valid.replace("\"/v1/chat/completions\"", "1"),
                valid.replace("\"hosts\":", "\"name\":false,\"hosts\":"),
                valid.replace("\"hosts\":", "\"name\":\"\",\"hosts\":"),
                valid.replace("\"hosts\":", "\"name\":\"" + "x".repeat(129) + "\",\"hosts\":"),
                valid.replace("\"hosts\":", "\"name\":\"bad\\nname\",\"hosts\":"),
                valid.replace("\"hosts\":", "\"hostsx\":"),
                valid.replace("\"match\":", "\"pattern\":"),
                valid.replace("\"rewrite\":", "\"replacement\":"),
                valid.replace("\"hosts\":[\"*.api.test\"],", ""),
                valid.replace("\"match\":\"^/chat$\",", ""),
                valid.replace(",\"rewrite\":\"/v1/chat/completions\"", ""))) {
            invalid(invalid);
        }
        for (String match : List.of(
                "", "^/$", "^/.*$|^$", ".*", "^/(a)$|", "^/foo", "/foo$", "^/($", "^/" + "x".repeat(256) + "$")) {
            invalid(rule(match, "/v1/chat/completions"));
        }
        for (String rewrite : List.of(
                "",
                "/",
                "chat",
                "//internal",
                "https://host/path",
                "/mounted/../x",
                "/mounted/./x",
                "/mounted//x",
                "/mounted/%2e",
                "/mounted/a?b",
                "/mounted/a#b",
                "/mounted/with space",
                "/mounted/$",
                "/mounted/$2",
                "/mounted/$missing",
                "/mounted/$1suffix",
                "/mounted/" + "${bad}",
                "/mounted/" + "${1",
                "/mounted/$1000000000000000000",
                "/$1/any",
                "/dynamic$1",
                "/admin",
                "/auth/sessions",
                "/tools",
                "/mcp",
                "/a2a",
                "/appbridge/sessions",
                "/security/events",
                "/grpc/model",
                "/api-ws/v1/inference",
                "/v1/passthrough/other",
                "/v1/files",
                "/v1/realtime",
                "/v1/batches",
                "/v1/videos",
                "/v1/request-explanations",
                "/v1beta1/projects/x",
                "/v1beta/models/$1",
                "/V1/CHAT/COMPLETIONS",
                "/" + "x".repeat(1024))) {
            invalid(rule("^/legacy/(.*)$", rewrite));
        }
    }

    @Test
    void preservesOriginalTransportIdentityAndOnlyChangesTheCanonicalPath() {
        var router = mounted();
        LlmUrlRewrites.configure(router, rule("^/legacy/(?P<name>[a-z]+)/(.*)$", "/mounted/$name/${2}/${name}"));
        var original = request("GET", "/legacy/a/file", "one.api.test:80")
                .withPathParams(Map.of("unexpected", "old"))
                .withHeaders(Map.of("host", List.of("other.test"), "x-forwarded-for", List.of("192.0.2.99")));
        var routed = router.rewriteLlmRequest(original);
        assertThat(routed.path()).isEqualTo("/mounted/a/file/a");
        assertThat(routed.rawPath()).isEqualTo(routed.path());
        assertThat(routed.pathParams()).isEmpty();
        assertThat(routed.query()).isEqualTo(original.query());
        assertThat(routed.headers()).isEqualTo(original.headers());
        assertThat(routed.transportHosts()).containsExactly("one.api.test:80");
        assertThat(routed.transportForwardedFor()).containsExactly("192.0.2.1");
        assertThat(routed.remoteAddress()).isSameAs(original.remoteAddress());
        assertThat(routed.principal()).isSameAs(original.principal());
        assertThat(routed.requestAborted()).isSameAs(original.requestAborted());
        assertThat(routed.method()).isEqualTo(original.method());
        assertThat(routed.body()).isEqualTo(original.body());
        assertThat(original.path()).isEqualTo("/legacy/a/file");
    }

    @Test
    void ignoresNonCanonicalUntrustedAndReservedSourcesAndBoundsExpandedCaptures() {
        var router = mounted();
        LlmUrlRewrites.configure(router, rule("^/(.*)$", "/mounted/$1/$1"));
        for (String path : List.of(
                "/",
                "/AUTH/test",
                "/appbridge",
                "/v1beta1/x",
                "/mcp/request",
                "/api-ws/v1/inference",
                "/v1/chat/completions",
                "/legacy//a",
                "/legacy/..",
                "/legacy/%61",
                "https://one.api.test/chat",
                "/" + "x".repeat(1024))) {
            var original = request("GET", path, "one.api.test");
            assertThat(router.rewriteLlmRequest(original)).as(path).isSameAs(original);
        }
        var base = request("GET", "/chat", "one.api.test");
        for (var original : List.of(
                request("GET", "/chat", "bad:99999"),
                request("GET", "/chat", "a.b.api.test"),
                request("GET", "/chat", "other.test").withHeaders(base.headers()),
                request("HEAD", "/chat", "one.api.test"),
                base.withHeaders(Map.of("Upgrade", List.of("websocket"))),
                new GatewayRequest(
                        "GET",
                        "/chat",
                        "",
                        base.headers(),
                        new byte[0],
                        null,
                        Map.of(),
                        base.principal(),
                        base.requestAborted(),
                        "/%63hat"))) {
            assertThat(router.rewriteLlmRequest(original)).isSameAs(original);
        }
        assertThat(router.rewriteLlmRequest(request("GET", "/" + "x".repeat(600), "one.api.test")))
                .isNull();
    }

    @Test
    void requiresALiveTypedRouteForTheExactMethodAndAnExistingMountHandler() {
        var router = new Router();
        LlmUrlRewrites.configure(router, rule("^/chat$", "/v1/chat/completions"));
        var original = request("POST", "/chat", "one.api.test");
        assertThat(router.rewriteLlmRequest(original)).isNull();
        router.post("/v1/chat/completions", unused -> GatewayResponse.empty(200));
        assertThat(router.rewriteLlmRequest(original).path()).isEqualTo("/v1/chat/completions");
        assertThat(router.rewriteLlmRequest(request("GET", "/chat", "one.api.test")))
                .isNull();

        var incomplete = new Router();
        LlmUrlRewrites.configure(incomplete, rule("^/chat$", "/mounted/chat"));
        assertThat(incomplete.rewriteLlmRequest(original)).isNull();
    }

    @Test
    void expandsOptionalGroupsOnlyInsideCanonicalMountSuffixes() {
        var router = mounted();
        LlmUrlRewrites.configure(router, rule("^/legacy/(?:([a-z]+)-)?([a-z]+)$", "/mounted/$1$2"));
        for (String path : List.of("/legacy/detail", "/legacy/de-tail")) {
            var request = request("PATCH", path, "one.api.test");
            assertThat(router.rewriteLlmRequest(request).path()).isEqualTo("/mounted/detail");
        }
        var miss = request("GET", "/legacy/123", "one.api.test");
        assertThat(router.rewriteLlmRequest(miss)).isSameAs(miss);
        var boundary = mounted();
        LlmUrlRewrites.configure(boundary, rule("^/legacy/(.*)$", "/mounted/$1"));
        String exact = "a".repeat(1024 - "/mounted/".length());
        assertThat(boundary.rewriteLlmRequest(request("GET", "/legacy/" + exact, "one.api.test"))
                        .path())
                .hasSize(1024);
        assertThat(boundary.rewriteLlmRequest(request("GET", "/legacy/" + exact + "a", "one.api.test")))
                .isNull();
    }

    @Test
    void permitsOnlySupportedMethodsForExistingTypedEndpoints() throws Exception {
        try (var transport = new ApacheLlmTransport(1, Duration.ofSeconds(3));
                var adapter = new OpenAiChatAdapter(transport, Duration.ofSeconds(3), 4096, 4096)) {
            var callers = new LlmCallerAccess(null, null, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var api = new OpenAiApi(callers, adapter, 4096);
            for (String endpoint : List.of(
                    "/v1/models",
                    "/v1/chat/completions",
                    "/v1/completions",
                    "/v1/embeddings",
                    "/v1/messages",
                    "/v1/messages/count_tokens",
                    "/v1/responses",
                    "/v1/rerank",
                    "/v1/decisions",
                    "/v1/systemone")) {
                var router = new Router();
                api.register(router);
                LlmUrlRewrites.configure(router, rule("^/alias$", endpoint));
                String method = endpoint.equals("/v1/models") ? "GET" : "POST";
                var effective = router.rewriteLlmRequest(request(method, "/alias", "one.api.test"));
                assertThat(effective.path()).isEqualTo(endpoint);
                assertThat(router.rewriteLlmRequest(request("DELETE", "/alias", "one.api.test")))
                        .isNull();
            }
        }
    }

    private static String rule(String match, String rewrite) {
        var json = OpenAiChatJson.JSON.createObjectNode();
        json.putArray("hosts").add("*.api.test");
        return "[" + json.put("match", match).put("rewrite", rewrite) + "]";
    }

    private static void invalid(String raw) {
        assertThatThrownBy(() -> LlmUrlRewrites.configure(new Router(), raw))
                .as(raw.substring(0, Math.min(100, raw.length())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Invalid CLEVER_LLM_URL_REWRITES")
                .hasNoCause();
    }

    private static Router mounted() {
        var router = new Router();
        router.fallback(unused -> GatewayResponse.empty(204));
        return router;
    }

    private static GatewayRequest request(String method, String path, String host) {
        return new GatewayRequest(
                method,
                path,
                "a=%2B&b=c",
                Map.of("host", List.of(host), "x-forwarded-for", List.of("192.0.2.1")),
                new byte[] {12, 33},
                new java.net.InetSocketAddress("127.0.0.1", 1234));
    }
}
