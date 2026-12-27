package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LlmPassthroughHttpTest {
    private static final String PATH = "/v1/passthrough/";
    private static final String PRIVATE_KEY = "provider-test-key";
    private static final LocalJwtService JWT =
            new LocalJwtService(Optional.of("passthrough-fixture-jwt-signing-key-long-enough"));
    private static final Duration TIMEOUT = Duration.ofSeconds(6);
    private static final int LIMIT = 320 * 1024;

    @Test
    void acceptsOnlyExactRegisteredMethodsAndPaths() {
        for (String valid : List.of(
                "GET /native/x", "POST /native", "PUT /files/1", "PATCH /v2/hello.world", "DELETE /teams/a-b_c/")) {
            assertThat(LlmPassthrough.validOperation(valid)).as(valid).isTrue();
        }
        for (String invalid : List.of(
                "",
                "GET",
                "GET /",
                "GET native",
                "GET /native?x=y",
                "GET /native#x",
                "GET //other/native",
                "GET /a//b",
                "GET /a/..",
                "GET /./x",
                "GET /a/%2E%2E",
                "GET /a%2Fb",
                "GET /a;foo",
                "GET /x:y",
                "POST  /x",
                "post /x",
                "CONNECT /x",
                "TRACE /x",
                "HEAD /x",
                "GET /中文",
                "GET /x y",
                "GET /x\\y",
                "GET /" + "x".repeat(255))) {
            assertThat(LlmPassthrough.validOperation(invalid)).as(invalid).isFalse();
        }
        assertThat(LlmPassthrough.validOperation(null)).isFalse();
    }

    @Test
    void mountConfigurationRejectsAmbiguousHostsAndUnsafePaths() {
        for (String path : List.of("/mcp", "/MCP", "/mcp//", "/mount//item", "/mount/%2F")) {
            assertThatThrownBy(() -> new LlmPassthroughMatch(path, List.of()))
                    .as(path)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String json : List.of(
                "[]",
                "{\"path_prefix\":42}",
                "{\"path_prefix\":\"/mount\",\"hosts\":[]}",
                "{\"path_prefix\":\"/mount\",\"hosts\":[true]}",
                "{\"path_prefix\":\"/mount\",\"hosts\":[\"bad..example\"]}",
                "{\"path_prefix\":\"/mount\",\"hosts\":[\"*.localhost\"]}")) {
            assertThatThrownBy(() -> LlmPassthroughMatch.parse(OpenAiChatJson.JSON.readTree(json)))
                    .as(json)
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new LlmPassthroughMatch("/mount/", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new LlmPassthroughMatch("/mount", null)).isInstanceOf(IllegalArgumentException.class);
        var tooManyHosts = OpenAiChatJson.JSON.createObjectNode().put("path_prefix", "/mount");
        var hosts = tooManyHosts.putArray("hosts");
        for (int i = 0; i < 9; i++) hosts.add("host" + i + ".example.test");
        assertThatThrownBy(() -> LlmPassthroughMatch.parse(tooManyHosts)).isInstanceOf(IllegalArgumentException.class);
        assertThat(LlmPassthroughMatch.canonicalPath(null, 1024)).isFalse();
        assertThat(LlmPassthroughMatch.canonicalPath("", 1024)).isFalse();
        assertThat(LlmPassthroughMatch.canonicalPath("relative", 1024)).isFalse();
        assertThat(LlmPassthroughMatch.canonicalPath("/" + "x".repeat(1024), 1024))
                .isFalse();
        assertThat(LlmPassthroughMatch.canonicalPath("/", 1024)).isTrue();
        var pathOnly = new LlmPassthroughMatch("/mount", List.of());
        var hostOnly = new LlmPassthroughMatch(null, List.of("*.api.example.test"));
        var hostAndPath = new LlmPassthroughMatch("/mount/deep", List.of("*.api.example.test"));
        assertThat(hostOnly.compareSpecificity(pathOnly)).isPositive();
        assertThat(pathOnly.compareSpecificity(hostOnly)).isNegative();
        assertThat(hostAndPath.compareSpecificity(hostOnly)).isPositive();
        assertThat(hostAndPath.matches(null, "/mount/deep/item")).isFalse();
        assertThat(hostAndPath.matches("one.api.example.test", "/mount/deep/item"))
                .isTrue();
        assertThat(hostAndPath.matches("api.example.test", "/mount/deep/item")).isFalse();
        assertThat(LlmPassthroughMatch.requestHost(List.of())).isNull();
        assertThat(LlmPassthroughMatch.requestHost(List.of("one.example.test", "two.example.test")))
                .isNull();
        assertThat(LlmPassthroughMatch.requestHost(List.of("one.example.test:65536")))
                .isNull();
        assertThat(LlmPassthroughMatch.requestHost(List.of("ONE.EXAMPLE.TEST:443")))
                .isEqualTo("one.example.test");
    }

    @Test
    @Timeout(20)
    void mountsOnlyTheScopedWinningHostAndPathWithCanonicalSuffixes() throws Exception {
        try (var fixture = new Fixture()) {
            var path = fixture.alias("path-mount", "GET /native/path", new LlmPassthroughMatch("/mounted", List.of()));
            var host = fixture.alias(
                    "host-mount",
                    "GET /native/host",
                    new LlmPassthroughMatch("/mounted", List.of("*.api.example.test")));
            var nested = fixture.alias(
                    "nested-mount",
                    "GET /native/deep",
                    new LlmPassthroughMatch("/mounted/deep", List.of("*.api.example.test")));
            var hostOnly = fixture.alias(
                    "host-only-mount",
                    "GET /native/full",
                    new LlmPassthroughMatch(null, List.of("full.api.example.test")));
            String pathOnly = fixture.issue(fixture.team, Set.of(path.id()));
            String all = fixture.issue(fixture.team, Set.of(path.id(), host.id(), nested.id(), hostOnly.id()));
            String noTeamGrant = fixture.issue(fixture.other, Set.of());

            assertThat(fixture.raw("GET", "/mounted/one", "other.test", null)).startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mounted/one", "other.test", noTeamGrant))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mounted/one", "one.api.example.test", pathOnly))
                    .startsWith("HTTP/1.1 403");
            assertThat(fixture.raw("POST", "/mounted/one", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 405");
            assertThat(fixture.raw("GET", "/mountedx", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mounted/deep/%2e%2e/item", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mounted%2Fone", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mounted//one", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/mcp//", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.provider.calls).hasValue(0);
            assertThat(fixture.raw("GET", "/mcp%2F%2F", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.provider.calls).hasValue(0);
            assertThat(fixture.raw("GET", "/mounted/one?token=private", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("GET", "/mounted/one", "one.api.example.test\r\nhost: other.example.test", all))
                    .startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("POST", "/control/prompt", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 204");
            assertThat(fixture.raw("GET", "/control/prompt", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", "/v1/reserved-unknown", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.provider.calls).hasValue(0);

            assertThat(fixture.raw("GET", "/mounted/one", "two.one.api.example.test", all))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/path/one");
            assertThat(fixture.raw("GET", "/mounted/one", "ONE.API.EXAMPLE.TEST:443", all))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/host/one");
            assertThat(fixture.raw("GET", "/mounted/deep/item/", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/deep/item/");
            assertThat(fixture.raw("GET", "/other/item", "full.api.example.test", all))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/full/other/item");
            assertThat(fixture.provider.authorization.get()).containsExactly("Bearer " + PRIVATE_KEY);
            assertThat(fixture.provider.host.get())
                    .isEqualTo(
                            "127.0.0.1:" + fixture.provider.server.getAddress().getPort());
            assertThat(fixture.provider.callerHeaders.get()).isEmpty();
            assertThat(fixture.request("GET", "host-mount", all, new byte[0], null)
                            .statusCode())
                    .isEqualTo(202);
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/host");

            fixture.provider.mode.set("redirect");
            assertThat(fixture.raw("GET", "/mounted/one", "one.api.example.test", all))
                    .startsWith("HTTP/1.1 502")
                    .doesNotContain("Location", "secret-upstream-body");
            assertThat(fixture.provider.calls).hasValue(6);
        }
    }

    @Test
    @Timeout(20)
    void configuresAndRemovesMountsThroughVersionedModelManagement() throws Exception {
        try (var fixture = new Fixture()) {
            String collection = "/teams/" + fixture.team + "/llm/models";
            var model = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "managed-mount")
                    .put("provider_id", fixture.registration.id())
                    .put("capability", "passthrough")
                    .put("provider_model", "GET /native/managed");
            for (String prefix : List.of("/v1/models", "/auth", "/mounted/%2e", "//mounted", "/mounted/../other")) {
                model.putObject("passthrough_match").put("path_prefix", prefix);
                assertThat(fixture.gateway
                                .post(collection, fixture.managementToken, model.toString())
                                .statusCode())
                        .as(prefix)
                        .isEqualTo(400);
            }
            model.putObject("passthrough_match")
                    .putArray("hosts")
                    .add("example.test")
                    .add("EXAMPLE.TEST");
            assertThat(fixture.gateway
                            .post(collection, fixture.managementToken, model.toString())
                            .statusCode())
                    .isEqualTo(400);
            var match = model.putObject("passthrough_match").put("path_prefix", "/managed");
            match.putArray("query_parameters").add("X-Api-Key");
            assertThat(fixture.gateway
                            .post(collection, fixture.managementToken, model.toString())
                            .statusCode())
                    .isEqualTo(400);
            match.putArray("query_parameters").add("model").add("cursor");
            var created = fixture.gateway.post(collection, fixture.managementToken, model.toString());
            assertThat(created.statusCode()).isEqualTo(201);
            var stored = OpenAiChatJson.JSON.readTree(created.body());
            assertThat(stored.path("passthrough_match").path("path_prefix").textValue())
                    .isEqualTo("/managed");
            String id = stored.path("id").textValue();
            String caller = fixture.issue(fixture.team, Set.of(id));
            assertThat(fixture.raw("GET", "/managed/file", "any.example.test", caller))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request).hasValue("GET /upstream/native/managed/file");
            assertThat(stored.at("/passthrough_match/query_parameters/1").textValue())
                    .isEqualTo("cursor");
            assertThat(fixture.raw("GET", "/managed/file?model=a%2Bb&cursor=%E4%B8%AD", "any.example.test", caller))
                    .startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request)
                    .hasValue("GET /upstream/native/managed/file?model=a%2Bb&cursor=%E4%B8%AD");
            for (String query :
                    List.of("token=secret", "%6dodel=one", "model=a&model=b", "model=%FF", "model=%0D%0A")) {
                assertThat(fixture.raw("GET", "/managed/file?" + query, "any.example.test", caller))
                        .as(query)
                        .startsWith("HTTP/1.1 400");
            }
            assertThat(fixture.raw("GET", "/v1/passthrough/managed-mount?model=a", "any.example.test", caller))
                    .startsWith("HTTP/1.1 400");

            URI target = fixture.gatewayBase.resolve(collection + "/" + id);
            var deleteMount = HttpRequest.newBuilder(target)
                    .header("Authorization", "Bearer " + fixture.managementToken)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString("{\"version\":0,\"passthrough_match\":null}"))
                    .build();
            assertThat(fixture.client
                            .send(deleteMount, HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(200);
            assertThat(fixture.client
                            .send(deleteMount, HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(409);
            assertThat(fixture.raw("GET", "/managed/file", "any.example.test", caller))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.provider.calls).hasValue(2);
        }
    }

    @Test
    @Timeout(20)
    void dispatchesOnlyTheGrantedOperationWithAnOwnedCredential() throws Exception {
        try (var fixture = new Fixture()) {
            var patch = fixture.alias("patch", "PATCH /native/item");
            var empty = fixture.alias("delete", "DELETE /native/empty");
            var files = fixture.alias("get", "GET /native/read");
            var put = fixture.alias("put", "PUT /native/item");
            var limited = fixture.alias("limited", "DELETE /native/quota");
            String allowed =
                    fixture.issue(fixture.team, Set.of(patch.id(), empty.id(), files.id(), put.id(), limited.id()));
            var payload = new byte[] {0, (byte) 0xff, 3};
            assertThat(fixture.request("PATCH", "patch", null, payload, "application/octet-stream")
                            .statusCode())
                    .isEqualTo(401);
            assertThat(fixture.request(
                                    "PATCH",
                                    "patch",
                                    fixture.issue(fixture.other, Set.of()),
                                    payload,
                                    "application/octet-stream")
                            .statusCode())
                    .isEqualTo(403);
            assertThat(fixture.request(
                                    "PATCH",
                                    "patch",
                                    fixture.issue(fixture.team, Set.of(files.id())),
                                    payload,
                                    "application/octet-stream")
                            .statusCode())
                    .isEqualTo(403);
            var method = fixture.request("POST", "patch", allowed, payload, "application/octet-stream");
            assertThat(method.statusCode()).isEqualTo(405);
            assertThat(method.headers().allValues("allow")).containsExactly("PATCH");
            assertThat(fixture.request("PATCH", "patch?unregistered=1", allowed, payload, "application/octet-stream")
                            .statusCode())
                    .isEqualTo(400);
            assertThat(fixture.request("PATCH", "patch", allowed, new byte[LIMIT + 1], "application/octet-stream")
                            .statusCode())
                    .isEqualTo(413);
            assertThat(fixture.request("PATCH", "patch", allowed, payload, null).statusCode())
                    .isEqualTo(415);
            assertThat(fixture.client
                            .send(
                                    fixture.call("PATCH", "patch", allowed, payload)
                                            .headers(
                                                    "Content-Type",
                                                    "application/json",
                                                    "content-type",
                                                    "application/json")
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(415);
            assertThat(fixture.client
                            .send(
                                    fixture.call("PATCH", "patch", allowed, payload)
                                            .headers("Content-Type", "application/json", "Content-Encoding", "gzip")
                                            .build(),
                                    HttpResponse.BodyHandlers.discarding())
                            .statusCode())
                    .isEqualTo(415);
            assertThat(fixture.request("GET", "get", allowed, payload, "application/octet-stream")
                            .statusCode())
                    .isEqualTo(400);
            assertThat(fixture.provider.calls).hasValue(0);

            var patched = fixture.client.send(
                    fixture.call("PATCH", "patch", allowed, payload)
                            .headers(
                                    "Content-Type",
                                    "application/octet-stream",
                                    "Cookie",
                                    "caller-private",
                                    "X-API-Key",
                                    "caller-private",
                                    "X-HTTP-Method-Override",
                                    "DELETE")
                            .build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(patched.statusCode()).isEqualTo(202);
            assertThat(patched.body()).containsExactly(payload);
            assertThat(patched.headers().firstValue("content-type")).contains("application/octet-stream");
            assertThat(patched.headers().firstValue("cache-control")).contains("no-store");
            assertThat(patched.headers().firstValue("x-content-type-options")).contains("nosniff");
            assertThat(patched.headers().firstValue("set-cookie")).isEmpty();
            assertThat(patched.headers().firstValue("location")).isEmpty();
            assertThat(fixture.provider.request.get()).isEqualTo("PATCH /upstream/native/item");
            assertThat(fixture.provider.authorization.get()).containsExactly("Bearer " + PRIVATE_KEY);
            assertThat(fixture.provider.callerHeaders.get()).isEmpty();
            var attempt = fixture.awaitAttempt(patched);
            assertThat(attempt.operation()).isEqualTo("PASSTHROUGH");
            assertThat(attempt.outcome()).isEqualTo("SUCCESS");
            assertThat(attempt.streaming()).isTrue();
            assertThat(attempt.usageState()).isEqualTo("unavailable");
            assertThat(attempt.totalTokens()).isNull();

            assertThat(fixture.request("DELETE", "delete", allowed, new byte[0], null)
                            .statusCode())
                    .isEqualTo(204);
            assertThat(fixture.provider.request.get()).isEqualTo("DELETE /upstream/native/empty");
            assertThat(fixture.request("GET", "get", allowed, new byte[0], null).statusCode())
                    .isEqualTo(202);
            assertThat(fixture.provider.request.get()).isEqualTo("GET /upstream/native/read");
            var largerPayload = new byte[LIMIT];
            for (int i = 0; i < largerPayload.length; i++) largerPayload[i] = (byte) i;
            assertThat(fixture.request("PUT", "put", allowed, largerPayload, "application/octet-stream")
                            .body())
                    .containsExactly(largerPayload);
            assertThat(fixture.provider.request.get()).isEqualTo("PUT /upstream/native/item");

            fixture.registry.updateProvider(fixture.registration, true, "rotated-provider-key");
            assertThat(fixture.request("PATCH", "patch", allowed, payload, "application/octet-stream")
                            .statusCode())
                    .isEqualTo(202);
            assertThat(fixture.provider.authorization.get()).containsExactly("Bearer rotated-provider-key");
            var quotas = new JdbcLlmQuotaStore(fixture.db);
            quotas.replace(
                    fixture.team,
                    LlmQuotaStore.Scope.MODEL,
                    limited.id(),
                    0,
                    new LlmQuotaStore.Limits(1L, null, null, null));
            assertThat(fixture.request("DELETE", "limited", allowed, new byte[0], null)
                            .statusCode())
                    .isEqualTo(204);
            int previous = fixture.provider.calls.get();
            assertThat(fixture.request("DELETE", "limited", allowed, new byte[0], null)
                            .statusCode())
                    .isEqualTo(429);
            assertThat(fixture.provider.calls).hasValue(previous);
        }
    }

    @Test
    @Timeout(20)
    void boundsResponsesAndClosesTheProviderAfterADownstreamAbort() throws Exception {
        try (var fixture = new Fixture()) {
            var model = fixture.alias("feed", "POST /native/events");
            String client = fixture.issue(fixture.team, Set.of(model.id()));
            for (String mode : List.of(
                    "redirect", "too-long", "wrong-media", "encoded", "duplicate-media", "missing-media", "partial")) {
                fixture.provider.mode.set(mode);
                var rejected = fixture.request("POST", "feed", client, new byte[0], null);
                assertThat(rejected.statusCode()).as(mode).isEqualTo(502);
                assertThat(rejected.headers().firstValue("location")).isEmpty();
                assertThat(new String(rejected.body(), StandardCharsets.UTF_8)).doesNotContain("secret-upstream-body");
            }
            assertThat(fixture.provider.calls).hasValue(7);

            fixture.provider.mode.set("chunked");
            var streamed = fixture.request("POST", "feed", client, new byte[0], null);
            assertThat(streamed.statusCode()).isEqualTo(200);
            assertThat(streamed.body()).isEqualTo(Provider.EVENT);
            int upstreamPort = fixture.provider.remotePort.get();
            var reused = fixture.request("POST", "feed", client, new byte[0], null);
            assertThat(reused.body()).isEqualTo(Provider.EVENT);
            assertThat(fixture.provider.remotePort).hasValue(upstreamPort);

            fixture.provider.mode.set("overflow");
            var overflow = fixture.client.send(
                    fixture.call("POST", "feed", client, new byte[0]).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertThat(overflow.statusCode()).isEqualTo(200);
            try (var input = overflow.body()) {
                assertThat(input.readNBytes(Provider.EVENT.length)).isEqualTo(Provider.EVENT);
                fixture.provider.releaseOverflow.countDown();
                assertThatThrownBy(input::readAllBytes).isInstanceOf(IOException.class);
            }

            fixture.provider.mode.set("hold");
            var held = fixture.client.send(
                    fixture.call("POST", "feed", client, new byte[0]).build(),
                    HttpResponse.BodyHandlers.ofInputStream());
            try (var input = held.body()) {
                assertThat(input.readNBytes(Provider.EVENT.length)).isEqualTo(Provider.EVENT);
            }
            assertThat(fixture.provider.disconnected.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(fixture.awaitAttempt(held).outcome()).isEqualTo("CLIENT_CLOSED");
        }
    }

    @Test
    @Timeout(20)
    void metersOnlyOptedInBufferedNativeJsonWithoutChangingEitherWire() throws Exception {
        try (var fixture = new Fixture()) {
            var mode = LlmPassthroughMatch.BufferedUsage.RERANK;
            var policy = new LlmPassthroughMatch(null, List.of(), List.of(), mode);
            var legacy = fixture.alias("legacy-rerank", "POST /native/rank");
            String collection = "/teams/" + fixture.team + "/llm/models";
            var spec = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "metered-rerank")
                    .put("provider_id", fixture.registration.id())
                    .put("capability", "passthrough")
                    .put("provider_model", "GET /native/rank");
            spec.putObject("passthrough_match").put("buffered_usage", "rerank");
            assertThat(fixture.gateway
                            .post(collection, fixture.managementToken, spec.toString())
                            .statusCode())
                    .isEqualTo(400);
            spec.put("provider_model", "POST /native/rank");
            spec.putObject("passthrough_match").put("buffered_usage", "auto");
            assertThat(fixture.gateway
                            .post(collection, fixture.managementToken, spec.toString())
                            .statusCode())
                    .isEqualTo(400);
            spec.putObject("passthrough_match").put("buffered_usage", "rerank");
            var created = fixture.gateway.post(collection, fixture.managementToken, spec.toString());
            assertThat(created.statusCode()).isEqualTo(201);
            var model = OpenAiChatJson.JSON.readTree(created.body());
            assertThat(model.at("/passthrough_match/buffered_usage").textValue())
                    .isEqualTo("rerank");
            var rerank = fixture.registry
                    .model(fixture.team, model.path("id").textValue())
                    .orElseThrow();
            var limited = fixture.alias("limited-rerank", "POST /native/rank", policy);
            var dash = fixture.alias(
                    "metered-dash",
                    "POST /api/v1/services",
                    new LlmPassthroughMatch(
                            "/dash-metered", List.of(), List.of(), LlmPassthroughMatch.BufferedUsage.DASHSCOPE_NATIVE));
            String token = fixture.issue(fixture.team, Set.of(legacy.id(), rerank.id(), limited.id(), dash.id()));
            String restricted = fixture.issue(fixture.team, Set.of(legacy.id()));
            String rerankInput = "{\"model\":\"opaque-rerank-model\",\"query\":\"rank\",\"documents\":[\"a\"]}";
            String dashInput = "{\"model\":\"opaque-dashscope-model\",\"input\":{}}";
            String jina = "{\"usage\":{\"total_tokens\":37},\"results\":[]}\n";
            fixture.provider.mode.set("usage-json");
            fixture.provider.usageReply.set(jina.getBytes(StandardCharsets.UTF_8));
            assertThat(fixture.gateway
                            .post(PATH + rerank.name(), restricted, rerankInput)
                            .statusCode())
                    .isEqualTo(403);
            assertThat(fixture.raw("GET", "/unrelated-mount", "example.test", token))
                    .startsWith("HTTP/1.1 404");
            assertThat(fixture.provider.calls).hasValue(0);
            assertThat(fixture.awaitAttempt(fixture.gateway.post(PATH + legacy.name(), token, rerankInput))
                            .totalTokens())
                    .isNull();
            checkMetered(fixture, token, PATH + rerank.name(), rerankInput, jina, 37, 0, false);
            checkMetered(
                    fixture,
                    token,
                    PATH + rerank.name(),
                    rerankInput,
                    "{\"meta\":{\"billed_units\":{\"input_tokens\":51,\"search_units\":1}},\"results\":[]}",
                    51,
                    0,
                    true);
            checkMetered(
                    fixture,
                    token,
                    "/dash-metered/rerank",
                    dashInput,
                    "{\"usage\":{\"total_tokens\":29},\"output\":{\"results\":[]}}",
                    29,
                    0,
                    false);
            checkMetered(
                    fixture,
                    token,
                    "/dash-metered/embeddings",
                    dashInput,
                    "{\"usage\":{\"input_tokens\":44,\"image_tokens\":64,\"total_tokens\":108}}",
                    108,
                    0,
                    true);
            checkMetered(
                    fixture,
                    token,
                    "/dash-metered/embeddings",
                    dashInput,
                    "{\"usage\":{\"input_tokens\":903,\"input_tokens_details\":{\"image_tokens\":896},\"output_tokens\":3,\"total_tokens\":906}}",
                    903,
                    3,
                    false);
            checkMetered(
                    fixture,
                    token,
                    "/dash-metered/generation",
                    dashInput,
                    "{\"usage\":{\"input_tokens\":79,\"image_tokens\":66,\"output_tokens\":14,\"total_tokens\":93,"
                            + "\"prompt_tokens_details\":{\"cached_tokens\":40},\"output_tokens_details\":{\"reasoning_tokens\":6}}}",
                    79,
                    14,
                    true);
            checkMetered(
                    fixture,
                    token,
                    "/dash-metered/embeddings",
                    dashInput,
                    "{\"usage\":{\"duration\":0,\"image_count\":1,\"image_tokens\":128,\"input_tokens\":5}}",
                    133,
                    0,
                    false);
            assertThat(fixture.provider.request).hasValue("POST /upstream/api/v1/services/embeddings");
            assertThat(fixture.provider.requestBytes.get()).containsExactly(dashInput.getBytes(StandardCharsets.UTF_8));

            for (String body : List.of(
                    "{\"usage\":{\"total_tokens\":-1}}",
                    "{\"usage\":{\"total_tokens\":4294967296}}",
                    "{\"usage\":{\"total_tokens\":6,\"total_tokens\":7}}",
                    "{\"usage\":{\"total_tokens\":37,\"output_tokens\":5}}",
                    "{\"usage\":{\"total_tokens\":37,\"output_tokens\":5,\"completion_tokens\":0}}",
                    jina + "{}",
                    "{\"usage\":{\"total_tokens\":37},\"padding\":\"" + "x".repeat(270 * 1024) + "\"}")) {
                fixture.provider.usageReply.set(body.getBytes(StandardCharsets.UTF_8));
                fixture.provider.mode.set(body.length() < 1024 ? "usage-chunked" : "usage-json");
                var response = fixture.gateway.post(PATH + rerank.name(), token, rerankInput);
                assertThat(response.statusCode()).isEqualTo(202);
                assertThat(response.body()).isEqualTo(body);
                assertThat(fixture.awaitAttempt(response).totalTokens()).isNull();
            }
            fixture.provider.mode.set("usage-json");
            fixture.provider.usageReply.set(jina.getBytes(StandardCharsets.UTF_8));
            var opaque = fixture.gateway.post(PATH + rerank.name(), token, "{\"query\":\"no documents\"}");
            assertThat(opaque.body()).isEqualTo(jina);
            assertThat(fixture.awaitAttempt(opaque).totalTokens()).isNull();
            fixture.provider.mode.set("usage-sse");
            String sse = "data: " + jina + "\n";
            fixture.provider.usageReply.set(sse.getBytes(StandardCharsets.UTF_8));
            var stream = fixture.gateway.post(PATH + rerank.name(), token, rerankInput);
            assertThat(stream.body()).isEqualTo(sse);
            assertThat(fixture.awaitAttempt(stream).totalTokens()).isNull();

            var quotas = new JdbcLlmQuotaStore(fixture.db);
            quotas.replace(
                    fixture.team,
                    LlmQuotaStore.Scope.MODEL,
                    limited.id(),
                    0,
                    new LlmQuotaStore.Limits(null, null, null, 35L));
            checkMetered(fixture, token, PATH + limited.name(), rerankInput, jina, 37, 0, false);
            int previous = fixture.provider.calls.get();
            assertThat(fixture.gateway
                            .post(PATH + limited.name(), token, rerankInput)
                            .statusCode())
                    .isEqualTo(429);
            assertThat(fixture.provider.calls).hasValue(previous);
        }
    }

    @ParameterizedTest
    @CsvSource({
        "false,200,JINA,200,37",
        "true,200,JINA,200,37",
        "false,200,COHERE,200,51",
        "true,200,COHERE,200,51",
        "false,200,SEARCH,200,",
        "true,200,SEARCH,200,",
        "false,200,CONFLICT,200,",
        "true,200,CONFLICT,200,",
        "false,200,MIXED,200,37",
        "true,200,MIXED,502,",
        "false,200,NULL_ERROR,200,37",
        "true,200,NULL_ERROR,502,",
        "false,429,JINA,429,",
        "true,429,JINA,429,",
        "false,503,JINA,502,",
        "true,503,JINA,502,"
    })
    @Timeout(20)
    void comparesTypedRerankAndExplicitPassthroughBillingForTheSamePayload(
            boolean typed, int upstreamStatus, String envelope, int status, Long tokens) throws Exception {
        String billedModel = typed ? "registered-model" : "POST /rerank";
        try (var fixture = new Fixture()) {
            LlmRegistry.Model alias;
            if (typed) {
                alias = new LlmRegistry.Model(
                        id(),
                        fixture.team,
                        "rank",
                        fixture.registration.id(),
                        billedModel,
                        true,
                        0,
                        LlmRegistry.Capability.RERANK);
                fixture.registry.createModel(alias);
            } else {
                var policy =
                        new LlmPassthroughMatch(null, List.of(), List.of(), LlmPassthroughMatch.BufferedUsage.RERANK);
                alias = fixture.alias("rank", billedModel, policy);
            }
            var token = fixture.issue(fixture.team, Set.of(alias.id()));
            var price = new LlmSpendStore.Price(
                    LlmSpendStore.Currency.USD,
                    BigDecimal.valueOf(1_000_000),
                    null,
                    BigDecimal.ZERO,
                    BigDecimal.valueOf(60));
            fixture.usage.spend().replacePricing(fixture.registration.id(), billedModel, 0, price);
            new JdbcLlmQuotaStore(fixture.db)
                    .replace(
                            fixture.team,
                            LlmQuotaStore.Scope.MODEL,
                            alias.id(),
                            0,
                            new LlmQuotaStore.Limits(null, 1L, null, 100L));

            String usage = "\"usage\":{\"total_tokens\":37}";
            String fields =
                    switch (envelope) {
                        case "JINA" -> usage;
                        case "COHERE" -> "\"meta\":{\"billed_units\":{\"input_tokens\":51,\"search_units\":1}}";
                        case "SEARCH" -> "\"meta\":{\"billed_units\":{\"search_units\":1}}";
                        case "CONFLICT" -> "\"usage\":{\"prompt_tokens\":15,\"total_tokens\":37}";
                        case "MIXED" -> "\"error\":{\"message\":\"fixture-detail\"}," + usage;
                        case "NULL_ERROR" -> "\"error\":null," + usage;
                        default -> throw new AssertionError();
                    };
            var source =
                    "{\"id\":\"upstream-only\",\"results\":[{\"index\":0,\"relevance_score\":0.9}]," + fields + "}\n";
            fixture.provider.usageReply.set(source.getBytes(StandardCharsets.UTF_8));
            fixture.provider.mode.set("rank-" + upstreamStatus);
            var input = "{\"model\":\"rank\",\"query\":\"hello\",\"documents\":[\"sample\"]}";
            String path = typed ? "/v1/rerank" : PATH + alias.name();
            assertThat(fixture.gateway.post(path, "invalid", input).statusCode())
                    .isEqualTo(401);
            assertThat(fixture.provider.calls).hasValue(0);
            assertThat(fixture.usage.aggregate(fixture.team, null, alias.id()).attempts())
                    .isZero();
            var response = fixture.gateway.post(path, token, input);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
            assertThat(fixture.provider.calls).hasValue(1);
            assertThat(fixture.provider.request).hasValue("POST /upstream/rerank");
            var forwarded = fixture.provider.requestBytes.get();
            if (typed) {
                assertThat(OpenAiChatJson.JSON.readTree(forwarded).path("model").stringValue(null))
                        .isEqualTo(billedModel);
            } else {
                assertThat(forwarded).isEqualTo(input.getBytes(StandardCharsets.UTF_8));
            }
            if (status != 200) {
                assertThat(response.body())
                        .contains(status == 429 ? "upstream_rate_limit" : "upstream_error")
                        .doesNotContain("upstream-only", "fixture-detail", "total_tokens");
            } else if (typed) {
                var body = OpenAiChatJson.JSON.readTree(response.body());
                assertThat(body.path("model").stringValue(null)).isEqualTo("rank");
                assertThat(body.has("usage")).isEqualTo(tokens != null);
                if (tokens != null)
                    assertThat(body.at("/usage/total_tokens").longValue()).isEqualTo(tokens);
                assertThat(response.body())
                        .doesNotContain("upstream-only", "billed_units", "search_units", "fixture-detail");
            } else {
                assertThat(response.body()).isEqualTo(source);
            }
            var attempt = fixture.awaitAttempt(response);
            assertThat(attempt.operation()).isEqualTo(typed ? "RERANK" : "PASSTHROUGH");
            assertThat(attempt.providerModel()).isEqualTo(billedModel);
            assertThat(attempt.alias()).isEqualTo(alias.name());
            assertThat(attempt.totalTokens()).isEqualTo(tokens);
            assertThat(attempt.outcome()).isEqualTo(status == 200 ? "SUCCESS" : "UPSTREAM_ERROR");
            assertThat(attempt.usageState())
                    .isEqualTo(status != 200 ? "incomplete" : tokens == null ? "unavailable" : "provider_reported");
            var requestId = response.headers().firstValue("x-clever-request-id").orElseThrow();
            var key = new LlmUsageStore.Key(requestId, 1);
            assertThat(fixture.usage.finish(
                            key,
                            PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS,
                            new LlmUsageStore.Counts(1, 0, null, 1),
                            1,
                            null))
                    .isFalse();
            assertThat(fixture.usage.settledUsage(List.of(key))).singleElement().satisfies(receipt -> {
                assertThat(receipt.operation()).isEqualTo(attempt.operation());
                assertThat(receipt.upstreamModel()).isEqualTo(billedModel);
                assertThat(receipt.totalTokens()).isEqualTo(tokens);
                assertThat(receipt.outcome()).isEqualTo(attempt.outcome());
            });
            // A raw path has no trusted model identity. Even a price named after the operation
            // cannot turn a quota reading into a monetary charge.
            var spend = fixture.usage.spend().totals(fixture.team, null, alias.id(), fixture.registration.id());
            if (!typed) {
                assertThat(spend).isEmpty();
                assertThat(fixture.usage.spend().totals(fixture.team, null, null, null))
                        .isEmpty();
            } else
                assertThat(spend).singleElement().satisfies(totals -> {
                    assertThat(totals.estimated())
                            .isEqualByComparingTo(BigDecimal.valueOf(tokens == null ? 0L : tokens));
                    assertThat(totals.held()).isZero();
                    assertThat(totals.uncertain()).isEqualByComparingTo(tokens == null && status != 429 ? "60" : "0");
                });
            try (var c = fixture.db.getConnection();
                    var query = c.createStatement();
                    var row = query.executeQuery("SELECT day_used FROM clever_llm_quota WHERE scope_kind='MODEL'")) {
                assertThat(row.next()).isTrue();
                assertThat(row.getBigDecimal(1)).isEqualByComparingTo(BigDecimal.valueOf(tokens == null ? 1L : tokens));
                assertThat(row.next()).isFalse();
            }
        }
    }

    @Test
    void discardsAnUnknownLengthObservationThatExceedsTheInspectionLimit() {
        var capture = LlmPassthroughUsage.response(LlmPassthroughMatch.BufferedUsage.RERANK, -1, "application/json");
        var padding = " ".repeat(16 * 1024).getBytes(StandardCharsets.UTF_8);
        capture.append("{\"usage\":{\"total_tokens\":37}}".getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 16; i++) capture.append(padding);
        assertThat(capture.counts()).isNull();
    }

    private static void checkMetered(
            Fixture fixture,
            String token,
            String path,
            String request,
            String body,
            long input,
            long output,
            boolean chunked)
            throws Exception {
        fixture.provider.mode.set(chunked ? "usage-chunked" : "usage-json");
        fixture.provider.usageReply.set(body.getBytes(StandardCharsets.UTF_8));
        var response = fixture.gateway.post(path, token, request);
        assertThat(response.statusCode()).as(path).isEqualTo(202);
        assertThat(response.body()).isEqualTo(body);
        assertThat(response.headers().allValues("content-type")).containsExactly("application/json; charset=utf-8");
        var attempt = fixture.awaitAttempt(response);
        assertThat(attempt.usageState()).isEqualTo("provider_reported");
        assertThat(attempt.inputTokens()).isEqualTo(input);
        assertThat(attempt.outputTokens()).isEqualTo(output);
        assertThat(attempt.totalTokens()).isEqualTo(input + output);
    }

    @Test
    @Timeout(20)
    void bindsOnlyTheAuthorizedPassthroughAliasAndChecksJsonAndSseBeforeDelivery() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"p","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"input-deny"},
                  {"direction":"output","action":"block","literal":"output-deny"}]}}],
                 "bindings":[{"guardrail_id":"p","scope":"passthrough_route","scope_id":"guarded-native"}]}
                """);
        try (var fixture = new Fixture(bindings)) {
            var protectedAlias = fixture.alias(
                    "guarded",
                    "POST /native/guarded",
                    new LlmPassthroughMatch("/guarded-native", List.of()),
                    "guarded-native");
            var other = fixture.alias("unguarded", "POST /native/unguarded");
            String token = fixture.issue(fixture.team, Set.of(protectedAlias.id(), other.id()));
            byte[] rejected = "{\"nested\":{\"content\":\"input-deny\"}}".getBytes(StandardCharsets.UTF_8);
            assertThat(fixture.request("POST", "guarded", token, rejected, "application/json")
                            .statusCode())
                    .isEqualTo(422);
            assertThat(fixture.provider.calls).hasValue(0);
            fixture.provider.mode.set("usage-json");
            byte[] output = "{ \"message\": \"safe output\" }".getBytes(StandardCharsets.UTF_8);
            fixture.provider.usageReply.set(output);
            var unguarded = fixture.request("POST", "unguarded", token, rejected, "application/json");
            assertThat(unguarded.body()).isEqualTo(output);
            assertThat(fixture.provider.requestBytes.get()).isEqualTo(rejected);
            byte[] ordinary = "{ \"message\": \"allowed input\" }".getBytes(StandardCharsets.UTF_8);
            var allowed = fixture.request("POST", "guarded", token, ordinary, "application/json");
            assertThat(allowed.statusCode()).isEqualTo(202);
            assertThat(allowed.body()).isEqualTo(output);
            assertThat(fixture.provider.requestBytes.get()).isEqualTo(ordinary);

            fixture.provider.usageReply.set("{\"message\":\"output-deny\"}".getBytes(StandardCharsets.UTF_8));
            var blocked = fixture.request("POST", "guarded", token, ordinary, "application/json");
            assertThat(blocked.statusCode()).isEqualTo(422);
            assertThat(new String(blocked.body(), StandardCharsets.UTF_8)).doesNotContain("output-deny");
            assertThat(fixture.raw("POST", "/guarded-native", "local.test", token))
                    .startsWith("HTTP/1.1 422")
                    .doesNotContain("output-deny");

            fixture.provider.mode.set("usage-sse");
            fixture.provider.usageReply.set(
                    """
                    data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"output-"}}]}

                    data: {"object":"chat.completion.chunk","choices":[{"index":0,"delta":{"content":"deny"}}]}

                    data: [DONE]

                    """
                            .getBytes(StandardCharsets.UTF_8));
            var streamBlocked = fixture.request("POST", "guarded", token, ordinary, "application/json");
            assertThat(streamBlocked.statusCode()).isEqualTo(422);
            assertThat(new String(streamBlocked.body(), StandardCharsets.UTF_8)).doesNotContain("output-", "[DONE]");
        }
    }

    @Test
    @Timeout(20)
    void legacyCompletionsChecksBothPhasesForAnExplicitProtocolBinding() throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"completion","local":{"mode":"enforce","rules":[
                  {"direction":"input","action":"block","literal":"input-deny"},
                  {"direction":"output","action":"block","literal":"output-deny"}]}}],
                 "bindings":[{"guardrail_id":"completion","scope":"model","scope_id":"guarded-completion",
                              "surface":"completions"}]}
                """);
        try (var fixture = new Fixture(bindings)) {
            var model = new LlmRegistry.Model(
                    "guarded-completion",
                    fixture.team,
                    "guarded",
                    fixture.registration.id(),
                    "native",
                    true,
                    0,
                    LlmRegistry.Capability.COMPLETIONS);
            fixture.registry.createModel(model);
            String token = fixture.issue(fixture.team, Set.of(model.id()));
            String path = "/v1/completions";
            assertThat(fixture.gateway
                            .post(path, token, "{\"model\":\"guarded\",\"prompt\":\"input-deny\"}")
                            .statusCode())
                    .isEqualTo(422);
            assertThat(fixture.gateway
                            .post(path, token, "{\"model\":\"guarded\",\"prompt\":[1,2]}")
                            .statusCode())
                    .isEqualTo(503);
            assertThat(fixture.provider.calls).hasValue(0);
            fixture.provider.mode.set("guard-json");
            String prompt = "{\"model\":\"guarded\",\"prompt\":\"safe input\"}";
            String response =
                    """
                    {"id":"one","created":1,"model":"native","object":"text_completion",
                     "choices":[{"text":"%s","index":0,"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}
                    """;
            fixture.provider.usageReply.set(response.formatted("allowed").getBytes(StandardCharsets.UTF_8));
            assertThat(fixture.gateway.post(path, token, prompt).statusCode()).isEqualTo(200);
            fixture.provider.usageReply.set(response.formatted("output-deny").getBytes(StandardCharsets.UTF_8));
            var blocked = fixture.gateway.post(path, token, prompt);
            assertThat(blocked.statusCode()).isEqualTo(422);
            assertThat(blocked.body()).doesNotContain("output-deny");
            assertThat(fixture.provider.calls).hasValue(2);
        }
    }

    @Test
    @Timeout(20)
    void guardedPassthroughInspectsTheFirstEventAfterUtf8Bom() throws Exception {
        String stream = "\uFEFF"
                + """
                data: {"id":"sse-test","object":"chat.completion.chunk","created":1,"model":"native","choices":[{"index":0,"delta":{"role":"assistant","content":"output-"},"finish_reason":null}]}

                data: {"id":"sse-test","object":"chat.completion.chunk","created":1,"model":"native","choices":[{"index":0,"delta":{"content":"marker"},"finish_reason":"stop"}]}

                data: [DONE]

                """;
        assertGuardedPassthroughSse(stream);
    }

    @Test
    @Timeout(20)
    void guardedPassthroughAssemblesLegacyFunctionArgumentDeltas() throws Exception {
        String stream =
                """
                data: {"id":"sse-test","object":"chat.completion.chunk","created":1,"model":"native","choices":[{"index":0,"delta":{"role":"assistant","function_call":{"name":"example","arguments":"{\\"label\\":\\"output-"}},"finish_reason":null}]}

                data: {"id":"sse-test","object":"chat.completion.chunk","created":1,"model":"native","choices":[{"index":0,"delta":{"function_call":{"arguments":"marker\\"}"}},"finish_reason":"function_call"}]}

                data: [DONE]

                """;
        assertGuardedPassthroughSse(stream);
    }

    private static void assertGuardedPassthroughSse(String rejected) throws Exception {
        var bindings = LlmGuardrailBindings.parse(
                """
                {"definitions":[{"id":"p","local":{"mode":"enforce","rules":[
                  {"direction":"output","action":"block","literal":"output-marker"}]}}],
                 "bindings":[{"guardrail_id":"p","scope":"passthrough_route","scope_id":"guarded-sse"}]}
                """);
        try (var fixture = new Fixture(bindings)) {
            var model = fixture.alias("guarded", "POST /native/guarded", null, "guarded-sse");
            String token = fixture.issue(fixture.team, Set.of(model.id()));
            byte[] input = "{}".getBytes(StandardCharsets.UTF_8);
            byte[] allowed = rejected.replace("output-", "allowed-").getBytes(StandardCharsets.UTF_8);
            fixture.provider.mode.set("usage-sse");

            fixture.provider.usageReply.set(allowed);
            var passed = fixture.request("POST", "guarded", token, input, "application/json");
            assertThat(passed.statusCode()).isEqualTo(200);
            assertThat(passed.headers().firstValue("content-type")).contains("text/event-stream");
            assertThat(passed.body()).isEqualTo(allowed);

            fixture.provider.usageReply.set(rejected.getBytes(StandardCharsets.UTF_8));
            var blocked = fixture.request("POST", "guarded", token, input, "application/json");
            assertThat(blocked.statusCode()).isEqualTo(422);
            assertThat(new String(blocked.body(), StandardCharsets.UTF_8))
                    .contains("guardrail_blocked")
                    .doesNotContain("output-", "[DONE]");
        }
    }

    private static final String REWRITES =
            """
            [{"name":"chat","hosts":["127.0.0.1"],"match":"^/(?:pjt/)?chat$","rewrite":"/v1/chat/completions"},
            {"name":"alias","hosts":["*.api.example.test"],"match":"^/legacy/(.+)$","rewrite":"/mounted/$1"},
            {"hosts":["*.api.example.test"],"match":"^/legacy/(.+)$","rewrite":"/wrong/$1"},
            {"hosts":["*.api.example.test"],"match":"^/mounted/(.+)$","rewrite":"/wrong/$1"},
            {"hosts":["*.api.example.test"],"match":"^/invalid/(.*)$","rewrite":"/mounted/$1/extra"},
            {"hosts":["*.api.example.test"],"match":"^/private/(.*)$","rewrite":"/control/$1"},
            {"hosts":["*.api.example.test"],"match":"^/(?:control/prompt/?|v1beta1/.*|v1/.*|admin/.*|mcp/.*)$","rewrite":"/mounted/sub"}]
            """;

    @Test
    @Timeout(20)
    void routesTypedAliasesThroughTheRegisteredChatHandlerOnceWithNormalGrantsAndAccounting() throws Exception {
        try (var fixture = new Fixture(LlmGuardrailBindings.parse(null), REWRITES)) {
            var model =
                    new LlmRegistry.Model(id(), fixture.team, "chat", fixture.registration.id(), "upstream", true, 0);
            fixture.registry.createModel(model);
            var other = fixture.alias("native", "GET /native/read");
            String token = fixture.issue(fixture.team, Set.of(model.id()));
            String denied = fixture.issue(fixture.team, Set.of(other.id()));
            String body =
                    """
                    {"model":"chat","messages":[{"role":"user","content":"hello"}]}
                    """;
            assertThat(fixture.gateway.post("/chat", null, body).statusCode()).isEqualTo(401);
            assertThat(fixture.gateway.post("/chat", denied, body).statusCode()).isEqualTo(403);
            assertThat(fixture.gateway.post("/chat", token, "{}").statusCode()).isEqualTo(400);
            assertThat(fixture.provider.calls).hasValue(0);
            fixture.provider.mode.set("guard-json");
            fixture.provider.usageReply.set(
                    """
                    {"id":"ok","object":"chat.completion","created":1,"model":"upstream",
                     "choices":[{"index":0,"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}],
                     "usage":{"prompt_tokens":2,"completion_tokens":1,"total_tokens":3}}
                    """
                            .getBytes(StandardCharsets.UTF_8));
            var response = fixture.gateway.post("/pjt/chat", token, body);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(fixture.provider.request).hasValue("POST /upstream/chat/completions");
            assertThat(fixture.provider.authorization.get()).containsExactly("Bearer " + PRIVATE_KEY);
            assertThat(fixture.provider.calls).hasValue(1);
            var usage = fixture.awaitAttempt(response);
            assertThat(usage.alias()).isEqualTo("chat");
            assertThat(usage.totalTokens()).isEqualTo(3);
            var key = response.headers().firstValue("x-clever-request-id").orElseThrow();
            assertThat(fixture.usage.diagnostics(fixture.team, key)).containsExactly(usage);
        }
    }

    @Test
    @Timeout(20)
    void rewritesOneOrderedHostAndPathMatchBeforeResolvingTheScopedMount() throws Exception {
        try (var fixture = new Fixture(LlmGuardrailBindings.parse(null), REWRITES)) {
            String host = "ONE.API.EXAMPLE.TEST:443";
            var model = fixture.alias(
                    "rewritten",
                    "GET /native/ordered",
                    new LlmPassthroughMatch("/mounted", List.of("*.api.example.test"), List.of("cursor", "model")));
            var other = fixture.alias("wrong", "GET /native/wrong", new LlmPassthroughMatch("/wrong", List.of()));
            String all = fixture.issue(fixture.team, Set.of(model.id(), other.id()));
            String denied = fixture.issue(fixture.team, Set.of(other.id()));
            String foreign = fixture.issue(fixture.other, Set.of());
            String path = "/legacy/files/one?model=a%2Bb&cursor=%E4%B8%AD";
            assertThat(fixture.raw("GET", path, host, null)).startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", path, host, foreign)).startsWith("HTTP/1.1 404");
            assertThat(fixture.raw("GET", path, host, denied)).startsWith("HTTP/1.1 403");
            assertThat(fixture.raw("POST", path, host, all)).startsWith("HTTP/1.1 405");
            for (String invalid : List.of("token=sensitive", "cursor=a&cursor=b", "model=%FF")) {
                assertThat(fixture.raw("GET", "/legacy/files?" + invalid, host, all))
                        .startsWith("HTTP/1.1 400")
                        .doesNotContain("sensitive");
            }
            assertThat(fixture.provider.calls).hasValue(0);
            assertThat(fixture.raw("GET", path, host, all)).startsWith("HTTP/1.1 202");
            assertThat(fixture.provider.request)
                    .hasValue("GET /upstream/native/ordered/files/one?model=a%2Bb&cursor=%E4%B8%AD");
            assertThat(fixture.provider.authorization.get()).containsExactly("Bearer " + PRIVATE_KEY);
            assertThat(fixture.provider.callerHeaders.get()).isEmpty();
            assertThat(fixture.provider.calls).hasValue(1);
        }
    }

    @Test
    @Timeout(20)
    void protectsRegisteredAndReservedRoutesOnBothSidesOfTheRewrite() throws Exception {
        try (var fixture = new Fixture(LlmGuardrailBindings.parse(null), REWRITES)) {
            String host = "one.api.example.test";
            var model = fixture.alias("protected", "GET /native/read", new LlmPassthroughMatch("/mounted", List.of()));
            String token = fixture.issue(fixture.team, Set.of(model.id()));
            for (String invalid : List.of("api.example.test", "two.one.api.example.test", "other.test")) {
                assertThat(fixture.raw("GET", "/legacy/a", invalid, token)).startsWith("HTTP/1.1 404");
            }
            assertThat(fixture.raw("GET", "/legacy/a", host + "\r\nhost: other.test", token))
                    .startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("GET", "/legacy/a", host + "\r\nauthorization: Bearer duplicate", token))
                    .startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("GET", "/legacy/a", host + "\r\norigin: null", token))
                    .startsWith("HTTP/1.1 403");
            assertThat(fixture.raw("POST", "/control/prompt", host, token)).startsWith("HTTP/1.1 204");
            for (String path : List.of(
                    "/control/prompt",
                    "/control/prompt/",
                    "/v1/unknown",
                    "/v1beta1/unknown",
                    "/admin/unknown",
                    "/legacy//a",
                    "/legacy/%61",
                    "/legacy%2Fa",
                    "/legacy/../a")) {
                assertThat(fixture.raw("GET", path, host, token)).as(path).startsWith("HTTP/1.1 404");
            }
            assertThat(fixture.raw("GET", "/invalid/", host, token)).startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("POST", "/private/prompt", host, token)).startsWith("HTTP/1.1 400");
            assertThat(fixture.raw("GET", "/private/prompt", host, token)).startsWith("HTTP/1.1 400");
            assertThat(fixture.provider.calls).hasValue(0);
        }
    }

    private static final class Fixture implements AutoCloseable {
        final HikariDataSource db = database();
        final Provider provider = new Provider();
        final ApacheLlmTransport transport = new ApacheLlmTransport(2, TIMEOUT);
        final JdbcLlmUsageStore usage = new JdbcLlmUsageStore(db);
        final OpenAiChatAdapter adapter =
                new OpenAiChatAdapter(transport, TIMEOUT, LIMIT, LIMIT, PlatformRuntimeMetrics.disabled(), usage);
        final HttpClient client =
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        final JdbcLlmRegistry registry;
        final NettyHttp1TestServer gateway;
        final URI gatewayBase;
        final String team;
        final String other;
        final String user;
        final String managementToken;
        final LlmRegistry.Provider registration;

        Fixture() throws Exception {
            this(LlmGuardrailBindings.parse(null));
        }

        Fixture(LlmGuardrailBindings bindings) throws Exception {
            this(bindings, null);
        }

        Fixture(LlmGuardrailBindings bindings, String rewrites) throws Exception {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("native-operation-user", null, null, "hash", false, List.of());
            user = owner.id();
            team = identities.createTeam("own-scope", "", user, List.of()).id();
            other = identities.createTeam("foreign-scope", "", user, List.of()).id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            registry = new JdbcLlmRegistry(db, cipher);
            registration =
                    new LlmRegistry.Provider(id(), team, "provider", provider.endpoint(), "openai", true, true, 0);
            registry.createProvider(registration, PRIVATE_KEY);
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            long now = Instant.now().getEpochSecond();
            managementToken = sessions.issue(JWT, user, null, owner.version(), now, now + 3600)
                    .token();
            var auth = new AuthService(CleverConfig.fromSystem(), JWT, new JdbcApiTokenStore(db), identities, sessions);
            var router = new Router();
            router.post("/control/prompt", r -> icu.funkye.clever.routing.GatewayResponse.empty(204));
            var policy = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            var callers = new LlmCallerAccess(auth, registry, policy);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            new LlmManagementApi(auth, registry, policy, audit).register(router, usage);
            new OpenAiApi(
                            callers,
                            adapter,
                            LIMIT,
                            LIMIT,
                            null,
                            icu.funkye.clever.observability.TelemetryTracer.disabled(),
                            new LlmChatGuardrails(null, bindings))
                    .register(router);
            LlmUrlRewrites.configure(router, rewrites);
            gateway = new NettyHttp1TestServer(router);
            gatewayBase = gateway.get("/passthrough-fixture-probe", null).uri();
        }

        LlmRegistry.Model alias(String alias, String operation) throws Exception {
            return alias(alias, operation, null);
        }

        LlmRegistry.Model alias(String alias, String operation, LlmPassthroughMatch match) throws Exception {
            return alias(alias, operation, match, id());
        }

        LlmRegistry.Model alias(String alias, String operation, LlmPassthroughMatch match, String modelId)
                throws Exception {
            var model = new LlmRegistry.Model(
                    modelId,
                    team,
                    alias,
                    registration.id(),
                    operation,
                    true,
                    0,
                    LlmRegistry.Capability.PASSTHROUGH,
                    null,
                    null,
                    java.util.Map.of(),
                    null,
                    java.util.Map.of(),
                    null,
                    LlmModelNetworks.NONE,
                    match);
            registry.createModel(model);
            assertThat(registry.model(team, model.id()).orElseThrow().passthroughMatch())
                    .isEqualTo(match);
            return model;
        }

        String raw(String method, String path, String host, String token) throws Exception {
            try (var socket = new Socket("127.0.0.1", gatewayBase.getPort())) {
                socket.setSoTimeout((int) TIMEOUT.toMillis());
                String request = method + " " + path + " HTTP/1.1\r\nHost: " + host
                        + "\r\nConnection: close\r\nCookie: caller-private\r\nX-HTTP-Method-Override: DELETE\r\n"
                        + (token == null ? "" : "Authorization: Bearer " + token + "\r\n") + "\r\n";
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                return new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            }
        }

        String issue(String scope, Set<String> grants) throws Exception {
            long now = Instant.now().getEpochSecond();
            var record = new ApiTokenRecord(
                    id(), user, id(), Set.of("llm.invoke"), Set.of(scope), false, now, now + 3600, null);
            registry.issue(record, grants);
            return JWT.issueApiToken(record);
        }

        HttpRequest.Builder call(String method, String path, String token, byte[] payload) {
            var request = HttpRequest.newBuilder(gatewayBase.resolve(PATH + path))
                    .timeout(TIMEOUT.plusSeconds(2))
                    .method(
                            method,
                            payload.length == 0
                                    ? HttpRequest.BodyPublishers.noBody()
                                    : HttpRequest.BodyPublishers.ofByteArray(payload));
            if (token != null) request.header("Authorization", "Bearer " + token);
            return request;
        }

        HttpResponse<byte[]> request(String method, String alias, String token, byte[] payload, String type)
                throws Exception {
            var request = call(method, alias, token, payload);
            if (type != null) request.header("Content-Type", type);
            return client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        }

        LlmUsageStore.Attempt awaitAttempt(HttpResponse<?> response) throws Exception {
            String id = response.headers().firstValue("x-clever-request-id").orElseThrow();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            do {
                var rows = usage.diagnostics(team, id);
                if (!rows.isEmpty() && !rows.getFirst().outcome().equals("pending")) return rows.getFirst();
                Thread.sleep(10);
            } while (System.nanoTime() < deadline);
            throw new AssertionError("Missing terminal usage record");
        }

        @Override
        public void close() {
            try (db;
                    provider;
                    transport;
                    adapter;
                    client;
                    gateway) {
                provider.releaseOverflow.countDown();
            }
        }

        private static HikariDataSource database() {
            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            config.setMaximumPoolSize(4);
            return new HikariDataSource(config);
        }
    }

    private static final class Provider implements AutoCloseable {
        static final byte[] EVENT = "data: hello\n\n".getBytes(StandardCharsets.UTF_8);
        final HttpServer server;
        final AtomicInteger calls = new AtomicInteger();
        final AtomicInteger remotePort = new AtomicInteger();
        final AtomicReference<String> request = new AtomicReference<>();
        final AtomicReference<byte[]> requestBytes = new AtomicReference<>();
        final AtomicReference<byte[]> usageReply = new AtomicReference<>();
        final AtomicReference<String> host = new AtomicReference<>();
        final AtomicReference<String> mode = new AtomicReference<>("default");
        final AtomicReference<List<String>> authorization = new AtomicReference<>();
        final AtomicReference<List<String>> callerHeaders = new AtomicReference<>();
        final CountDownLatch releaseOverflow = new CountDownLatch(1);
        final CountDownLatch disconnected = new CountDownLatch(1);

        Provider() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/upstream", this::serve);
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/upstream";
        }

        private void serve(HttpExchange exchange) throws IOException {
            calls.incrementAndGet();
            remotePort.set(exchange.getRemoteAddress().getPort());
            request.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            host.set(exchange.getRequestHeaders().getFirst("Host"));
            authorization.set(exchange.getRequestHeaders().get("Authorization"));
            callerHeaders.set(List.of("Cookie", "X-API-Key", "X-HTTP-Method-Override").stream()
                    .map(exchange.getRequestHeaders()::getFirst)
                    .filter(Objects::nonNull)
                    .toList());
            byte[] body = exchange.getRequestBody().readAllBytes();
            requestBytes.set(body);
            var headers = exchange.getResponseHeaders();
            headers.add("Set-Cookie", "provider-secret=secret-upstream-body");
            headers.add("Location", "/upstream/redirected");
            String behavior = mode.get();
            try (exchange) {
                switch (behavior) {
                    case "redirect" -> exchange.sendResponseHeaders(302, -1);
                    case "too-long" -> {
                        headers.add("Content-Type", "text/plain");
                        exchange.sendResponseHeaders(200, LIMIT + 1);
                    }
                    case "wrong-media" -> reply(exchange, 200, "text/html", EVENT);
                    case "encoded" -> {
                        headers.add("Content-Encoding", "gzip");
                        reply(exchange, 200, "text/plain", EVENT);
                    }
                    case "duplicate-media" -> {
                        headers.add("Content-Type", "text/plain");
                        reply(exchange, 200, "application/json", EVENT);
                    }
                    case "missing-media" -> reply(exchange, 200, null, EVENT);
                    case "partial" -> reply(exchange, 206, "text/plain", EVENT);
                    case "chunked", "overflow", "hold" -> chunked(exchange, behavior);
                    case "guard-json" -> reply(exchange, 200, "application/json", usageReply.get());
                    case "rank-200" -> reply(exchange, 200, "application/json", usageReply.get());
                    case "rank-429" -> reply(exchange, 429, "application/json", usageReply.get());
                    case "rank-503" -> reply(exchange, 503, "application/json", usageReply.get());
                    case "usage-json" -> reply(exchange, 202, "application/json; charset=utf-8", usageReply.get());
                    case "usage-sse" -> reply(exchange, 200, "text/event-stream", usageReply.get());
                    case "usage-chunked" -> {
                        byte[] response = usageReply.get();
                        headers.add("Content-Type", "application/json; charset=utf-8");
                        exchange.sendResponseHeaders(202, 0);
                        var output = exchange.getResponseBody();
                        int chunkBytes = Math.max(1, Math.min(8192, response.length / 2));
                        for (int offset = 0; offset < response.length; offset += chunkBytes) {
                            output.write(response, offset, Math.min(chunkBytes, response.length - offset));
                            output.flush();
                        }
                    }
                    default -> {
                        if (exchange.getRequestMethod().equals("DELETE")) exchange.sendResponseHeaders(204, -1);
                        else reply(exchange, 202, "application/octet-stream", body.length > 0 ? body : EVENT);
                    }
                }
            }
        }

        private static void reply(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
            if (type != null) exchange.getResponseHeaders().add("Content-Type", type);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }

        private void chunked(HttpExchange exchange, String behavior) throws IOException {
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream; charset=utf-8");
            exchange.sendResponseHeaders(200, 0);
            var output = exchange.getResponseBody();
            output.write(EVENT);
            output.flush();
            if (behavior.equals("chunked")) return;
            try {
                if (behavior.equals("overflow")) {
                    if (releaseOverflow.await(4, TimeUnit.SECONDS)) output.write(new byte[LIMIT + 1]);
                } else {
                    for (int index = 0; index < 70; index++) {
                        // Stay below the byte limit so only client cancellation can end the upstream exchange.
                        Thread.sleep(50);
                        output.write(EVENT);
                        output.flush();
                    }
                }
            } catch (IOException cancelled) {
                if (behavior.equals("hold")) disconnected.countDown();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
