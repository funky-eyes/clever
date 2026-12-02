package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.auth.TokenApi;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcAuditTrailStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class AzureOpenAiMediaContractTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final int LIMIT = 65536;
    private static final String BOUNDARY = "azure-media-fixture";
    private static final String MULTIPART = "multipart/form-data; boundary=" + BOUNDARY;
    private static final String DEPLOYMENT = "media.deploy";
    private static final String PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j1ZkAAAAASUVORK5CYII=";
    private static final String ENTRA =
            """
            {"tenant_id":"11111111-1111-1111-1111-111111111111","client_id":"22222222-2222-2222-2222-222222222222","client_secret":"fixture-only"}
            """
                    .trim();
    private static final byte[] AUDIO = {0x49, 0x44, 0x33, 0x00, (byte) 0xff};
    private static final byte[] WAV = bytes("RIFF\0\0\0\0WAVE\0\1聲\r\n\0");

    @Test
    void forwardsAllFiveMediaRoutesWithAzureAuthVersionAndModelRules() throws Exception {
        try (var fixture = new Fixture()) {
            for (String version : List.of("", "2025-03-01-preview", "v1")) {
                var provider = fixture.provider(version, "fixture-key");
                String generation = fixture.alias(provider, LlmRegistry.Capability.IMAGE_GENERATION);
                String editing = fixture.alias(provider, LlmRegistry.Capability.IMAGE_EDITING);
                String speech = fixture.alias(provider, LlmRegistry.Capability.SPEECH);
                String transcription = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSCRIPTION);
                String translation = fixture.alias(provider, LlmRegistry.Capability.AUDIO_TRANSLATION);
                var caller = fixture.caller();

                var generated = json(
                        fixture.gateway.post(
                                "/v1/images/generations",
                                caller,
                                "{\"model\":\"" + generation + "\",\"prompt\":\"青\"}"),
                        200);
                assertThat(generated.path("data").path(0).path("b64_json").asText())
                        .isEqualTo(PNG);
                assertThat(generated.path("usage").path("total_tokens").intValue())
                        .isEqualTo(5);
                var generationWire = fixture.wire("images/generations", version, "2025-04-01-preview");
                var generationPayload = OpenAiChatJson.requestObject(generationWire.body());
                assertThat(generationPayload.path("prompt").asText()).isEqualTo("青");
                if ("v1".equals(version)) {
                    assertThat(generationPayload.path("model").asText()).isEqualTo(DEPLOYMENT);
                } else {
                    assertThat(generationPayload.has("model")).isFalse();
                }
                var settled = fixture.usage.aggregate(fixture.team, null, fixture.modelIds.get(generation));
                assertThat(settled.reported()).isOne();
                assertThat(settled.total()).isEqualByComparingTo("5");

                var image = file(
                        "image", "input.png", "image/png", Base64.getDecoder().decode(PNG));
                var prompt = text("prompt", "描く");
                var model = text("model", editing);
                // Verify leading and trailing removal, and replacement between two parts.
                byte[] editBody =
                        switch (version) {
                            case "" -> form(model, image, prompt);
                            case "v1" -> form(image, model, prompt);
                            default -> form(image, prompt, model);
                        };
                var edited = fixture.gateway.postBytes("/v1/images/edits", caller, MULTIPART, editBody);
                assertThat(edited.statusCode()).isEqualTo(200);
                assertThat(OpenAiChatJson.object(edited.body())
                                .path("data")
                                .path(0)
                                .path("b64_json")
                                .asText())
                        .isEqualTo(PNG);
                var editWire = fixture.wire("images/edits", version, "2025-04-01-preview");
                assertThat(editWire.contentType()).isEqualTo(MULTIPART);
                assertThat(editWire.body())
                        .isEqualTo(
                                "v1".equals(version)
                                        ? form(image, text("model", DEPLOYMENT), prompt)
                                        : form(image, prompt));

                var spoken = fixture.gateway.postBytes(
                        "/v1/audio/speech",
                        caller,
                        "application/json",
                        bytes("{\"model\":\"" + speech + "\",\"input\":\"你好\",\"voice\":\"alloy\"}"));
                assertThat(spoken.statusCode()).isEqualTo(200);
                assertThat(spoken.body()).isEqualTo(AUDIO);
                assertThat(OpenAiChatJson.requestObject(fixture.wire("audio/speech", version, "2025-04-01-preview")
                                        .body())
                                .path("model")
                                .asText())
                        .isEqualTo(DEPLOYMENT);

                fixture.assertAudio("transcriptions", transcription, caller, version);
                fixture.assertAudio("translations", translation, caller, version);

                // A granted media alias is still unusable on an unrelated route.
                json(
                        fixture.gateway.post(
                                "/v1/images/generations",
                                caller,
                                "{\"model\":\"" + speech + "\",\"prompt\":\"not an image alias\"}"),
                        403);
                assertThat(fixture.observed).isEmpty();
            }
        }
    }

    @Test
    void rechecksAzureRegistrationAfterEntraExchangeBeforeSendingMedia() throws Exception {
        try (var fixture = new Fixture()) {
            var provider = fixture.provider("v1", ENTRA);
            String model = fixture.alias(provider, LlmRegistry.Capability.IMAGE_GENERATION);
            String caller = fixture.caller();
            String input = "{\"model\":\"" + model + "\",\"prompt\":\"one\"}";

            json(fixture.gateway.post("/v1/images/generations", caller, input), 200);
            var wire = fixture.observed.remove();
            assertThat(wire.path()).isEqualTo("/openai/v1/images/generations");
            assertThat(wire.authorization()).isEqualTo("Bearer fresh-fixture");
            assertThat(wire.apiKey()).isNull();

            fixture.onExchange.set(() -> fixture.registry.updateProvider(provider, true, "rotated-fixture"));
            var rejected = fixture.gateway.post("/v1/images/generations", caller, input);
            assertThat(json(rejected, 403).path("error").path("code").asText()).isEqualTo("model_access_denied");
            assertThat(rejected.body()).doesNotContain("fresh-fixture", "fixture-only", "rotated-fixture");
            assertThat(fixture.observed).isEmpty();

            json(fixture.gateway.post("/v1/images/generations", caller, input), 200);
            assertThat(fixture.observed.remove().apiKey()).isEqualTo("rotated-fixture");
        }
    }

    private static JsonNode json(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(status);
        return OpenAiChatJson.JSON.readTree(response.body());
    }

    private static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] text(String name, String value) throws IOException {
        return part("Content-Disposition: form-data; name=\"" + name + "\"", bytes(value));
    }

    private static byte[] file(String name, String filename, String type, byte[] data) throws IOException {
        return part(
                "Content-Disposition: form-data; name=\"" + name + "\"; filename=\"" + filename + "\"\r\n"
                        + "Content-Type: " + type,
                data);
    }

    private static byte[] part(String headers, byte[] data) throws IOException {
        var out = new ByteArrayOutputStream();
        out.write(bytes("--" + BOUNDARY + "\r\n" + headers + "\r\n\r\n"));
        out.write(data);
        out.write(bytes("\r\n"));
        return out.toByteArray();
    }

    private static byte[] form(byte[]... parts) throws IOException {
        var out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part);
        out.write(bytes("--" + BOUNDARY + "--\r\n"));
        return out.toByteArray();
    }

    private static void reply(HttpExchange exchange, String mediaType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", mediaType);
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
    }

    private record Wire(String path, String apiKey, String authorization, String contentType, byte[] body) {}

    @FunctionalInterface
    private interface BeforeToken {
        void run() throws Exception;
    }

    private static final class Fixture implements AutoCloseable {
        final ConcurrentLinkedQueue<Wire> observed = new ConcurrentLinkedQueue<>();
        final AtomicReference<BeforeToken> onExchange = new AtomicReference<>();
        final LinkedHashMap<String, String> modelIds = new LinkedHashMap<>();
        final HttpServer upstream;
        final HikariDataSource db;
        final ApacheLlmTransport transport;
        final OpenAiChatAdapter adapter;
        final NettyHttp1TestServer gateway;
        final JdbcLlmRegistry registry;
        final JdbcLlmUsageStore usage;
        final String origin;
        final String team;
        final String session;

        Fixture() throws Exception {
            upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            upstream.createContext("/", this::handle);
            upstream.start();
            origin = "http://127.0.0.1:" + upstream.getAddress().getPort();

            var config = new HikariConfig();
            config.setJdbcUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
            config.setUsername("sa");
            db = new HikariDataSource(config);
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            registry = new JdbcLlmRegistry(db, cipher);
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            team = identities.createTeam("media", "", owner.id(), List.of()).id();
            var jwt = new LocalJwtService(Optional.of("fixture-azure-media-signing-key-longer-than-thirty-two"));
            var sessions = new SessionTokenService(new JdbcSessionTokenStore(db));
            var tokens = new JdbcApiTokenStore(db);
            var auth = new AuthService(CleverConfig.fromSystem(), jwt, tokens, identities, sessions);
            var audit = new AuditTrailService(new JdbcAuditTrailStore(db), identities);
            var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
            usage = new JdbcLlmUsageStore(db);
            transport = new ApacheLlmTransport(2, TIMEOUT);
            adapter = new OpenAiChatAdapter(
                    transport,
                    TIMEOUT,
                    LIMIT,
                    LIMIT,
                    PlatformRuntimeMetrics.disabled(),
                    usage,
                    new AzureOpenAi(transport, URI.create(origin)));
            var router = new Router();
            new LlmManagementApi(auth, registry, targets, audit).register(router, usage);
            new TokenApi(auth, tokens, jwt, audit, registry).register(router);
            new OpenAiApi(new LlmCallerAccess(auth, registry, targets), adapter, LIMIT).register(router);
            gateway = new NettyHttp1TestServer(router);
            long now = Instant.now().getEpochSecond();
            session = sessions.issue(jwt, owner.id(), null, owner.version(), now, now + 3600)
                    .token();
        }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                byte[] body = exchange.getRequestBody().readAllBytes();
                if (path.endsWith("/oauth2/v2.0/token")) {
                    var mutate = onExchange.getAndSet(null);
                    try {
                        if (mutate != null) mutate.run();
                    } catch (Exception e) {
                        throw new IOException(e);
                    }
                    reply(
                            exchange,
                            "application/json",
                            bytes("{\"access_token\":\"fresh-fixture\",\"expires_in\":60,\"token_type\":\"Bearer\"}"));
                    return;
                }
                var headers = exchange.getRequestHeaders();
                observed.add(new Wire(
                        exchange.getRequestURI().toASCIIString(),
                        headers.getFirst("api-key"),
                        headers.getFirst("authorization"),
                        headers.getFirst("content-type"),
                        body));
                if (path.endsWith("/audio/speech")) {
                    reply(exchange, "audio/mpeg", AUDIO);
                } else if (path.contains("/audio/")) {
                    reply(exchange, "application/json", bytes("{\"text\":\"一杯茶\"}"));
                } else {
                    reply(
                            exchange,
                            "application/json",
                            bytes(
                                    """
                            {"created":17,"data":[{"b64_json":"%s"}],
                            "usage":{"input_tokens":2,"output_tokens":3,"total_tokens":5}}
                            """
                                            .formatted(PNG)));
                }
            }
        }

        LlmRegistry.Provider provider(String version, String secret) throws Exception {
            String base = version.isEmpty() ? origin : origin + "?api-version=" + version;
            var provider = new LlmRegistry.Provider(
                    UUID.randomUUID().toString(),
                    team,
                    "azure-" + (version.isEmpty() ? "default" : version),
                    base,
                    AzureOpenAi.ADAPTER,
                    true,
                    true,
                    0);
            registry.createProvider(provider, secret);
            return provider;
        }

        String alias(LlmRegistry.Provider provider, LlmRegistry.Capability capability) throws Exception {
            String name = "alias-" + provider.name() + "-" + capability.wireName();
            var model = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", name)
                    .put("provider_id", provider.id())
                    .put("provider_model", DEPLOYMENT)
                    .put("capability", capability.wireName());
            modelIds.put(
                    name,
                    json(gateway.post("/teams/" + team + "/llm/models", session, model.toString()), 201)
                            .path("id")
                            .asText());
            return name;
        }

        String caller() throws Exception {
            var request = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("name", "media caller " + modelIds.size())
                    .put("team_id", team);
            request.putArray("permissions").add("llm.invoke");
            var ids = request.putArray("allowed_model_ids");
            modelIds.values().forEach(ids::add);
            return json(gateway.post("/tokens", session, request.toString()), 201)
                    .path("access_token")
                    .asText();
        }

        Wire wire(String operation, String version, String defaultVersion) {
            var wire = observed.remove();
            assertThat(wire.path())
                    .isEqualTo(
                            "v1".equals(version)
                                    ? "/openai/v1/" + operation
                                    : "/openai/deployments/" + DEPLOYMENT + "/" + operation + "?api-version="
                                            + (version.isEmpty() ? defaultVersion : version));
            assertThat(wire.apiKey()).isEqualTo("fixture-key");
            assertThat(wire.authorization()).isNull();
            return wire;
        }

        void assertAudio(String action, String alias, String caller, String version) throws Exception {
            var file = file("file", "input.wav", "audio/wav", WAV);
            var response =
                    gateway.postBytes("/v1/audio/" + action, caller, MULTIPART, form(text("model", alias), file));
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(OpenAiChatJson.object(response.body()).path("text").asText())
                    .isEqualTo("一杯茶");
            var audio = wire("audio/" + action, version, "2024-10-21");
            assertThat(audio.contentType()).isEqualTo(MULTIPART);
            assertThat(audio.body()).isEqualTo(form(text("model", DEPLOYMENT), file));
        }

        @Override
        public void close() {
            gateway.close();
            adapter.close();
            transport.close();
            db.close();
            upstream.stop(0);
        }
    }
}
