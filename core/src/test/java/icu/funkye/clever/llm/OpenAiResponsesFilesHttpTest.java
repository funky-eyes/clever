package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LlmOidcCallers;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmFileStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmProviderAccountStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;
import static org.assertj.core.api.Assertions.assertThat;

class OpenAiResponsesFilesHttpTest {
    private static final String PDF = "%PDF-1.7\n%%EOF";
    private static final String FILE = "file-provider-private";

    @Test
    void projectsOnlyCurrentOwnedPdfHandlesAndRechecksAfterAdmission() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        Duration timeout = Duration.ofSeconds(5);
        try (var upstream = new Provider();
                var db = new HikariDataSource(config);
                var transport = new ApacheLlmTransport(2, timeout);
                var client = HttpClient.newHttpClient()) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser(id(), null, null, "hash", false, List.of());
            String team = identities.createTeam(id(), "", owner.id(), List.of()).id();
            String other =
                    identities.createTeam(id(), "", owner.id(), List.of()).id();
            var provider = new LlmRegistry.Provider(
                    id(), LlmRegistry.PLATFORM, "bound", upstream.origin("/bound"), "openai", true, true, 0);
            registry.createProvider(provider, "test-only");
            var accounts = new JdbcLlmProviderAccountStore(db, cipher);
            accounts.replaceSecondary(provider.id(), 0, 0, true, true, "secondary-test-only");
            var unbound = new LlmRegistry.Provider(
                    id(), LlmRegistry.PLATFORM, "unbound", upstream.origin("/unbound"), "openai", true, true, 0);
            registry.createProvider(unbound, "test-only");
            var catalog = model(registry, LlmRegistry.PLATFORM, "files", provider.id(), LlmRegistry.Capability.FILES);
            var response =
                    model(registry, LlmRegistry.PLATFORM, "respond", provider.id(), LlmRegistry.Capability.RESPONSES);
            var bridge = model(
                    registry, LlmRegistry.PLATFORM, "bridge", provider.id(), LlmRegistry.Capability.RESPONSES_BRIDGE);
            var wrong =
                    model(registry, LlmRegistry.PLATFORM, "unbound", unbound.id(), LlmRegistry.Capability.RESPONSES);
            var mixed =
                    model(registry, LlmRegistry.PLATFORM, "mixed", unbound.id(), LlmRegistry.Capability.RESPONSES_AUTO);
            var state = model(
                    registry, LlmRegistry.PLATFORM, "state", unbound.id(), LlmRegistry.Capability.RESPONSES_STATE);
            for (var routed : List.of(mixed, state)) {
                registry.replaceFallbacks(
                        LlmRegistry.PLATFORM, routed.id(), 0, List.of(new LlmRegistry.Target(provider.id(), "gpt-4o")));
            }
            for (var model : List.of(catalog, response, bridge, wrong, mixed, state)) {
                registry.grantModel(model.id(), team);
                registry.grantModel(model.id(), other);
            }
            var ownedFiles = registry.models(team, "", 10).stream()
                    .filter(m -> m.name().equals("files"))
                    .findFirst()
                    .orElseThrow();
            var ownGrants = registry.models(team, "", 10).stream()
                    .map(LlmRegistry.Model::id)
                    .collect(java.util.stream.Collectors.toSet());
            var otherGrants = registry.models(other, "", 10).stream()
                    .map(LlmRegistry.Model::id)
                    .collect(java.util.stream.Collectors.toSet());
            var caller = token(owner.id(), team);
            var outsider = token(owner.id(), other);
            registry.issue(caller, ownGrants);
            registry.issue(outsider, otherGrants);
            var withoutFiles = new java.util.HashSet<>(ownGrants);
            withoutFiles.remove(ownedFiles.id());
            var jwt = new LocalJwtService(Optional.of("responses-file-tests-only-signing-key"));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var files = new JdbcLlmFileStore(db);
            var usage = new AdmissionHook(new JdbcLlmUsageStore(db));
            try (var adapter =
                    new OpenAiChatAdapter(transport, timeout, 65536, 65536, PlatformRuntimeMetrics.disabled(), usage)) {
                var router = new Router();
                new OpenAiApi(
                                new LlmCallerAccess(
                                        auth,
                                        registry,
                                        new UpstreamTargetPolicy(Set.of("127.0.0.1"), false),
                                        LlmOidcCallers.disabled(),
                                        registry,
                                        accounts),
                                adapter,
                                65536,
                                cipher)
                        .register(router, files);
                var bearer = jwt.issueApiToken(caller);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    var uri = gateway.get("/v1/models", bearer).uri().resolve("/v1/files");
                    var uploaded = client.send(upload(uri, bearer), HttpResponse.BodyHandlers.ofString());
                    assertThat(uploaded.statusCode()).as(uploaded.body()).isEqualTo(200);
                    String handle = JSON.readTree(uploaded.body()).path("id").textValue();
                    assertThat(handle).startsWith("file-").isNotEqualTo(FILE);
                    checkDispatch(
                            gateway, bearer, upstream, "respond", handle, "/bound/responses", "/input/0/content/0");
                    checkDispatch(
                            gateway,
                            bearer,
                            upstream,
                            "bridge",
                            handle,
                            "/bound/chat/completions",
                            "/messages/0/content/0/file");
                    checkDispatch(
                            gateway, bearer, upstream, mixed.name(), handle, "/bound/responses", "/input/0/content/0");
                    checkStoredFileAffinity(gateway, bearer, upstream, handle);

                    String foreign = jwt.issueApiToken(outsider);
                    for (var alias : List.of(response, bridge, mixed, state)) {
                        var input = request(alias.name(), handle);
                        for (boolean stream : List.of(false, true)) {
                            var denied = gateway.post(
                                    "/v1/responses",
                                    foreign,
                                    input.put("stream", stream).toString());
                            assertThat(denied.statusCode()).isEqualTo(404);
                            assertThat(JSON.readTree(denied.body())
                                            .at("/error/code")
                                            .textValue())
                                    .isEqualTo("file_not_found");
                            assertThat(denied.body()).doesNotContain(FILE, handle);
                        }
                    }
                    assertThat(upstream.attempts).isEmpty();
                    reject(gateway, bearer, wrong.name(), handle, 404);
                    reject(gateway, bearer, "respond", FILE, 404);
                    String wrongClass = stored(files, ownedFiles, "wrong.pdf", "batch", 100);
                    String wrongType = stored(files, ownedFiles, "notes.txt", "user_data", 100);
                    String huge = stored(files, ownedFiles, "huge.pdf", "user_data", 50_000_000);
                    for (String unusable : List.of(wrongClass, wrongType, huge))
                        reject(gateway, bearer, "respond", unusable, 404);
                    String large = stored(files, ownedFiles, "large.pdf", "user_data", 26_000_000);
                    assertThat(gateway.post(
                                            "/v1/responses",
                                            bearer,
                                            request("bridge", large, large).toString())
                                    .statusCode())
                            .isEqualTo(400);
                    assertThat(upstream.attempts).isEmpty();

                    usage.duringAdmission.set(() -> registry.update(caller, 0, withoutFiles, null));
                    reject(gateway, bearer, "bridge", handle, 404);
                    assertThat(usage.duringAdmission).hasValue(null);
                    reject(gateway, bearer, "respond", handle, 404);
                    assertThat(upstream.attempts).isEmpty();
                    registry.update(caller, 1, ownGrants, null);
                    checkDispatch(
                            gateway, bearer, upstream, "respond", handle, "/bound/responses", "/input/0/content/0");

                    usage.duringAdmission.set(() -> catalogNetworks(db, catalog.id(), "[\"192.0.2.0/24\"]"));
                    reject(gateway, bearer, "bridge", handle, 404);
                    assertThat(usage.duringAdmission).hasValue(null);
                    reject(gateway, bearer, "respond", handle, 404);
                    assertThat(upstream.attempts).isEmpty();
                    catalogNetworks(db, catalog.id(), null);
                    checkDispatch(
                            gateway, bearer, upstream, "respond", handle, "/bound/responses", "/input/0/content/0");

                    upstream.throttlePrimary = true;
                    reject(gateway, bearer, "respond", handle, 429);
                    assertThat(upstream.attempts.remove().authorization()).isEqualTo("Bearer test-only");
                    assertThat(upstream.attempts).isEmpty();

                    registry.updateProvider(provider, true, "rotated-test-only");
                    reject(gateway, bearer, "respond", handle, 404);
                    assertThat(upstream.attempts).isEmpty();

                    // An inline PDF uses the provider fence after admission, without a stored file binding.
                    var route = registry.resolve(team, "bridge");
                    var primary = accounts.plan(route).choices().getFirst();
                    assertThat(primary.cooldownRemainingMillis()).isZero();
                    usage.duringAdmission.set(() -> accounts.limited(route, primary, 60_000, "rate_limited"));
                    var inline = gateway.post(
                            "/v1/responses",
                            bearer,
                            """
                            {"model":"bridge","input":[{"role":"user","content":[
                            {"type":"input_file","file_data":"data:application/pdf;base64,JVBERi0xLjcK"}]}]}
                            """);
                    assertThat(inline.statusCode()).as(inline.body()).isEqualTo(200);
                    assertThat(upstream.attempts.remove().authorization()).isEqualTo("Bearer secondary-test-only");
                    assertThat(upstream.attempts).isEmpty();
                    var receipt =
                            inline.headers().firstValue("x-clever-request-id").orElseThrow();
                    assertThat(usage.store().diagnostics(team, receipt))
                            .extracting(LlmUsageStore.Attempt::ordinal)
                            .containsExactly(1, 2);
                }
            }
        }
    }

    private static void checkStoredFileAffinity(
            NettyHttp1TestServer gateway, String bearer, Provider upstream, String handle) throws Exception {
        // The file is usable on the fallback, but a conversation started on the primary must stay there.
        checkDispatch(gateway, bearer, upstream, "state", handle, "/bound/responses", "/input/0/content/0");
        var initial = JSON.createObjectNode().put("model", "state").put("input", "Start");
        var started = gateway.post("/v1/responses", bearer, initial.toString());
        assertThat(started.statusCode()).as(started.body()).isEqualTo(200);
        String previous = JSON.readTree(started.body()).path("id").textValue();
        assertThat(previous).startsWith("resp_clever");
        assertThat(upstream.attempts.remove().path()).isEqualTo("/unbound/responses");

        var conflict = request("state", handle).put("previous_response_id", previous);
        for (boolean stream : List.of(false, true)) {
            var denied = gateway.post(
                    "/v1/responses", bearer, conflict.put("stream", stream).toString());
            assertThat(denied.statusCode()).isEqualTo(404);
            assertThat(JSON.readTree(denied.body()).at("/error/code").textValue())
                    .isEqualTo("previous_response_not_found");
            assertThat(denied.body()).doesNotContain(FILE, handle, previous, "resp_native");
        }
        assertThat(upstream.attempts).isEmpty();

        var followUp = initial.put("input", "Continue").put("previous_response_id", previous);
        var resumed = gateway.post("/v1/responses", bearer, followUp.toString());
        assertThat(resumed.statusCode()).as(resumed.body()).isEqualTo(200);
        assertThat(JSON.readTree(resumed.body()).path("previous_response_id").textValue())
                .isEqualTo(previous);
        var attempt = upstream.attempts.remove();
        assertThat(attempt.path()).isEqualTo("/unbound/responses");
        assertThat(attempt.body().path("previous_response_id").textValue()).isEqualTo("resp_native");
        assertThat(upstream.attempts).isEmpty();
    }

    private static void catalogNetworks(HikariDataSource db, String modelId, String policy) throws SQLException {
        try (var connection = db.getConnection();
                var update = connection.prepareStatement("UPDATE clever_llm_model SET allowed_cidrs=? WHERE id=?")) {
            update.setString(1, policy);
            update.setString(2, modelId);
            assertThat(update.executeUpdate()).isEqualTo(1);
        }
    }

    private static void checkDispatch(
            NettyHttp1TestServer gateway,
            String bearer,
            Provider provider,
            String alias,
            String handle,
            String path,
            String pointer)
            throws Exception {
        var response =
                gateway.post("/v1/responses", bearer, request(alias, handle).toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        var attempt = provider.attempts.remove();
        assertThat(attempt.path()).isEqualTo(path);
        assertThat(attempt.body().at(pointer + "/file_id").textValue()).isEqualTo(FILE);
        assertThat(attempt.body().toString()).doesNotContain(handle);
        assertThat(provider.attempts).isEmpty();
    }

    private static void reject(NettyHttp1TestServer gateway, String bearer, String alias, String handle, int status)
            throws Exception {
        var response =
                gateway.post("/v1/responses", bearer, request(alias, handle).toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        assertThat(response.body()).doesNotContain(FILE, handle);
    }

    private static ObjectNode request(String alias, String... handles) {
        var request = JSON.createObjectNode().put("model", alias);
        var content = request.putArray("input").addObject().put("role", "user").putArray("content");
        for (String handle : handles)
            content.addObject().put("type", "input_file").put("file_id", handle);
        return request;
    }

    static HttpRequest upload(java.net.URI uri, String bearer) {
        String body = "--pdf\r\nContent-Disposition: form-data; name=\"purpose\"\r\n\r\nuser_data\r\n"
                + "--pdf\r\nContent-Disposition: form-data; name=\"file\"; filename=\"input.pdf\"\r\n"
                + "Content-Type: application/pdf\r\n\r\n" + PDF + "\r\n--pdf--\r\n";
        return HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + bearer)
                .header("Content-Type", "multipart/form-data; boundary=pdf")
                .header("X-Clever-Model", "files")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry, String team, String name, String provider, LlmRegistry.Capability capability)
            throws SQLException {
        var model = new LlmRegistry.Model(id(), team, name, provider, "gpt-4o", true, 0, capability);
        registry.createModel(model);
        return model;
    }

    private static String stored(
            LlmFileStore store, LlmRegistry.Model model, String filename, String purpose, long bytes)
            throws SQLException {
        String id = "file-" + id().replace("-", "");
        store.insert(new LlmFileStore.Entry(
                id,
                model.teamId(),
                model.name(),
                model.id(),
                model.providerId(),
                0,
                "vendor-" + id,
                filename,
                purpose,
                bytes,
                Instant.now().getEpochSecond(),
                "processed",
                null));
        return id;
    }

    private static ApiTokenRecord token(String owner, String team) {
        long now = Instant.now().getEpochSecond();
        return new ApiTokenRecord(id(), owner, id(), Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }

    @FunctionalInterface
    private interface SqlHook {
        void run() throws SQLException;
    }

    private record AdmissionHook(JdbcLlmUsageStore store, AtomicReference<SqlHook> duringAdmission)
            implements LlmUsageStore {
        AdmissionHook(JdbcLlmUsageStore store) {
            this(store, new AtomicReference<>());
        }

        @Override
        public boolean begin(Key key, String credential, LlmRegistry.Model model, boolean streaming, long started)
                throws SQLException {
            var reserved = store.begin(key, credential, model, streaming, started);
            var hook = duringAdmission.getAndSet(null);
            if (hook != null) hook.run();
            return reserved;
        }

        @Override
        public boolean finish(Key key, LlmStreamOutcome outcome, Counts counts, long duration, Long first)
                throws SQLException {
            return store.finish(key, outcome, counts, duration, first);
        }

        @Override
        public Aggregate aggregate(String team, String caller, String model, String provider) throws SQLException {
            return store.aggregate(team, caller, model, provider);
        }
    }

    private record Attempt(String path, String authorization, JsonNode body) {}

    static final class Provider implements AutoCloseable {
        private final HttpServer server;
        private final LinkedBlockingQueue<Attempt> attempts = new LinkedBlockingQueue<>();
        final java.util.concurrent.atomic.AtomicInteger fileCalls = new java.util.concurrent.atomic.AtomicInteger();
        private volatile boolean throttlePrimary;

        Provider() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        String origin(String prefix) {
            return "http://127.0.0.1:" + server.getAddress().getPort() + prefix;
        }

        void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                byte[] request = exchange.getRequestBody().readAllBytes();
                String body;
                if ("DELETE".equals(exchange.getRequestMethod()) && path.endsWith("/files/" + FILE)) {
                    fileCalls.incrementAndGet();
                    body = JSON.createObjectNode()
                            .put("id", FILE)
                            .put("object", "file")
                            .put("deleted", true)
                            .toString();
                } else if (path.endsWith("/files")) {
                    fileCalls.incrementAndGet();
                    body = JSON.createObjectNode()
                            .put("id", FILE)
                            .put("object", "file")
                            .put("filename", "input.pdf")
                            .put("purpose", "user_data")
                            .put("bytes", PDF.length())
                            .put("created_at", 1)
                            .put("status", "processed")
                            .toString();
                } else {
                    String authorization = exchange.getRequestHeaders().getFirst("Authorization");
                    attempts.add(new Attempt(path, authorization, JSON.readTree(request)));
                    if (throttlePrimary && "Bearer test-only".equals(authorization)) {
                        exchange.getResponseHeaders().set("Retry-After", "1");
                        exchange.sendResponseHeaders(429, -1);
                        return;
                    }
                    body = path.endsWith("/responses")
                            ? """
                            {"id":"resp_native","object":"response","created_at":1,"model":"gpt-4o","status":"completed",
                             "output":[{"type":"message","id":"msg_native","status":"completed","role":"assistant",
                             "content":[{"type":"output_text","text":"Read."}]}]}
                            """
                            : """
                            {"id":"chatcmpl-native","object":"chat.completion","created":1,"model":"gpt-4o",
                             "choices":[{"index":0,"message":{"role":"assistant","content":"Read."},"finish_reason":"stop"}]}
                            """;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
