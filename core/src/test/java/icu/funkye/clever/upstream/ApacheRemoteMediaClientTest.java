package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.auth.ApiTokenRecord;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.LocalJwtService;
import icu.funkye.clever.auth.SessionTokenService;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.llm.LlmCallerAccess;
import icu.funkye.clever.llm.LlmChatGuardrails;
import icu.funkye.clever.llm.LlmMediaAccountRefreshScenario;
import icu.funkye.clever.llm.LlmQuotaStore;
import icu.funkye.clever.llm.LlmRegistry;
import icu.funkye.clever.llm.OpenAiApi;
import icu.funkye.clever.llm.OpenAiChatAdapter;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcApiTokenStore;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmRegistry;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.IMAGE;
import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.MP3;
import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.PDF;
import static icu.funkye.clever.upstream.ApacheRemoteMediaClient.Kind.WAV;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ApacheRemoteMediaClientTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aPxQAAAAASUVORK5CYII=";
    private static final byte[] PNG_BYTES = Base64.getDecoder().decode(PNG);
    private static final byte[] WAVE = {'R', 'I', 'F', 'F', 4, 0, 0, 0, 'W', 'A', 'V', 'E'};
    private static final byte[] MPEG = {'I', 'D', '3', 4, 0, 0, 0, 0, 0, 0};
    private static final String CERT = "/icu/funkye/clever/localcatalog/tls/dns-cert.pem";
    private static final String KEY = "/icu/funkye/clever/localcatalog/tls/dns-key.pem";

    @Test
    void validatesLogicalTlsHostAndNeverUsesCredentialsRedirectsOrUnboundedBodies() throws Exception {
        try (var fixture = new ImageServer();
                var runtime = new ApacheHttpRuntime(1);
                var client = client(runtime, fixture, Set.of("localhost", "wrong.test"))) {
            var approved = new AtomicInteger();
            var image = client.fetch(
                    fixture.url("localhost", "/image"),
                    ApacheRemoteMediaClient.Kind.IMAGE,
                    deadline(),
                    128,
                    RequestAbortSignal.NONE,
                    approved::incrementAndGet);
            assertThat(image.type()).isEqualTo("image/png");
            assertThat(image.bytes()).isEqualTo(PNG_BYTES);
            assertThat(fixture.host.get()).isEqualTo("localhost:" + fixture.port());
            assertThat(fixture.receivedCredential.get()).isFalse();
            assertThat(fixture.lookups).hasValue(1);
            assertThat(approved).hasValue(1);

            assertThatThrownBy(() -> client.fetch(
                            fixture.url("wrong.test", "/image"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            approved::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(fixture.calls).hasValue(1);
            assertThat(approved).hasValue(1);

            assertThatThrownBy(() -> client.fetch(
                            fixture.url("localhost", "/redirect"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            approved::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(fixture.calls).hasValue(2);
            assertThatThrownBy(() -> client.fetch(
                            fixture.url("localhost", "/oversize"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            approved::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> client.fetch(
                            fixture.url("localhost", "/invalid"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            approved::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(fixture.calls).hasValue(4);
            var stale = new IllegalStateException("test provider changed");
            assertThatThrownBy(() -> client.fetch(
                            fixture.url("localhost", "/image"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            () -> {
                                throw stale;
                            }))
                    .isSameAs(stale);
            assertThat(fixture.calls).hasValue(4);
            fixture.resolvedAddress.set(InetAddress.getByAddress(new byte[] {127, 0, 0, 2}));
            assertThatThrownBy(() -> client.fetch(
                            fixture.url("localhost", "/image"),
                            ApacheRemoteMediaClient.Kind.IMAGE,
                            deadline(),
                            128,
                            RequestAbortSignal.NONE,
                            approved::incrementAndGet))
                    .isInstanceOf(IOException.class);
            assertThat(fixture.calls).hasValue(4);
            assertThat(client.allows(
                            fixture.url("localhost", "/image?credential=ignored"), ApacheRemoteMediaClient.Kind.IMAGE))
                    .isFalse();
            assertThat(client.allows(
                            fixture.url("localhost", "/image").replace("https:", "http:"),
                            ApacheRemoteMediaClient.Kind.IMAGE))
                    .isFalse();
            assertThatThrownBy(() -> new UpstreamTargetPolicy(Set.of(), false).resolveHostPort("localhost", 443))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void separatesFileAndImageHostsAndRejectsAmbiguousUrlsBeforeDns() throws Exception {
        try (var runtime = new ApacheHttpRuntime(1);
                var client = new ApacheRemoteMediaClient(
                        runtime,
                        TIMEOUT,
                        Set.of("image.example.test"),
                        Set.of("file.example.test"),
                        tls(false),
                        hostname -> {
                            throw new AssertionError("Rejected URL reached DNS");
                        },
                        false)) {
            for (String host : List.of("127.0.0.1", "*.example.test", "a".repeat(254), "")) {
                assertThatThrownBy(() -> new ApacheRemoteMediaClient(
                                runtime, TIMEOUT, Set.of(), Set.of(host), tls(false), InetAddress::getByName, false))
                        .isInstanceOf(IllegalArgumentException.class)
                        .hasMessageContaining("exact hostname");
            }
            var tooMany = java.util.stream.IntStream.range(0, 101)
                    .mapToObj(i -> "host" + i + ".example.test")
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            assertThatThrownBy(() -> new ApacheRemoteMediaClient(
                            runtime, TIMEOUT, tooMany, Set.of(), tls(false), InetAddress::getByName, false))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("exact hostname");
            assertThat(client.allows("https://IMAGE.example.test:443/a", IMAGE)).isTrue();
            assertThat(client.allows("https://file.example.test/a", PDF)).isTrue();
            assertThat(client.allows("https://file.example.test/a", IMAGE)).isFalse();
            assertThat(client.allows("https://image.example.test/a", WAV)).isFalse();
            for (String url : List.of(
                    "/path",
                    "https:///path",
                    "https://image.example.test/a b",
                    "https://image.example.test:444/a",
                    "https://image.example.test:0/a",
                    "https://image.example.test:65536/a",
                    "https://user@image.example.test/a",
                    "https://image.example.test/a#anchor",
                    "https://image.example.test/" + "a".repeat(2048))) {
                assertThat(client.allows(url, IMAGE)).as(url).isFalse();
                assertThatThrownBy(() -> client.fetch(url, IMAGE, deadline(), 128, RequestAbortSignal.NONE, () -> {}))
                        .isInstanceOf(IOException.class);
            }
            String allowed = "https://image.example.test/a";
            assertThatThrownBy(() -> client.fetch(allowed, IMAGE, deadline(), 0, RequestAbortSignal.NONE, () -> {}))
                    .isInstanceOf(IOException.class);
            assertThatThrownBy(() -> client.fetch(
                            allowed, IMAGE, System.nanoTime() - 1L, 128, RequestAbortSignal.NONE, () -> {}))
                    .isInstanceOf(IOException.class);
            var alreadyAborted = new Abort();
            alreadyAborted.cancel();
            assertThatThrownBy(() -> client.fetch(allowed, IMAGE, deadline(), 128, alreadyAborted, () -> {}))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void requiresOneMatchingMimeTypeAndAValidSignatureOnRealTls() throws Exception {
        try (var fixture = new ImageServer();
                var runtime = new ApacheHttpRuntime(1);
                var client = client(runtime, fixture, Set.of("localhost"))) {
            var cases = List.of(
                    new MediaFixture(IMAGE, "image/jpeg", new byte[] {(byte) 255, (byte) 216, (byte) 255}),
                    new MediaFixture(IMAGE, "image/webp", header("RIFF0000WEBP")),
                    new MediaFixture(IMAGE, "image/gif", header("GIF87a")),
                    new MediaFixture(IMAGE, "image/gif", header("GIF89a")),
                    new MediaFixture(WAV, "audio/x-wav", WAVE),
                    new MediaFixture(MP3, "audio/mpeg", new byte[] {(byte) 255, (byte) 251, (byte) 144, 0}));
            for (var media : cases) {
                fixture.override.set(new MediaReply(List.of(media.type()), "identity", media.body()));
                var response = client.fetch(
                        fixture.url("localhost", "/fixture"),
                        media.kind(),
                        deadline(),
                        128,
                        RequestAbortSignal.NONE,
                        () -> {});
                assertThat(response.type()).isEqualTo(media.type());
                assertThat(response.bytes()).containsExactly(media.body());
            }
            var rejected = List.of(
                    new MediaReply(List.of("image/png", "image/png"), null, PNG_BYTES),
                    new MediaReply(List.of(), null, PNG_BYTES),
                    new MediaReply(List.of("image/png"), "gzip", PNG_BYTES),
                    new MediaReply(List.of("application/pdf"), null, PNG_BYTES),
                    new MediaReply(List.of("image/gif"), null, header("GIF00a")),
                    new MediaReply(List.of("image/webp"), null, header("RIFF0000WAVE")));
            for (var media : rejected) {
                fixture.override.set(media);
                assertThatThrownBy(() -> client.fetch(
                                fixture.url("localhost", "/fixture"),
                                IMAGE,
                                deadline(),
                                128,
                                RequestAbortSignal.NONE,
                                () -> {}))
                        .isInstanceOf(IOException.class)
                        .hasMessage("Remote media download failed");
            }
            assertThat(fixture.calls).hasValue(cases.size() + rejected.size());
        }
    }

    @Test
    void cancellationStopsTheActiveDownloadAndAnAbortAtTheFenceWritesNothing() throws Exception {
        try (var fixture = new ImageServer();
                var runtime = new ApacheHttpRuntime(1);
                var client = client(runtime, fixture, Set.of("localhost"));
                var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            String url = fixture.url("localhost", "/image");
            var fenceAbort = new Abort();
            assertThatThrownBy(() -> client.fetch(url, IMAGE, deadline(), 128, fenceAbort, fenceAbort::cancel))
                    .isInstanceOf(IOException.class);
            assertThat(fixture.calls).hasValue(0);

            var bodyGate = new CountDownLatch(1);
            var started = new CountDownLatch(1);
            fixture.beforeBody.set(() -> {
                started.countDown();
                awaitUninterruptibly(bodyGate);
            });
            try {
                var signal = new Abort();
                var fetching = requests.submit(() -> client.fetch(url, IMAGE, deadline(), 128, signal, () -> {}));
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                signal.cancel();
                assertThatThrownBy(() -> fetching.get(2, TimeUnit.SECONDS))
                        .isInstanceOf(ExecutionException.class)
                        .hasCauseInstanceOf(IOException.class);
                assertThat(fixture.calls).hasValue(1);
            } finally {
                fixture.beforeBody.set(null);
                bodyGate.countDown();
            }
            assertThat(client.fetch(url, IMAGE, deadline(), 128, RequestAbortSignal.NONE, () -> {})
                            .bytes())
                    .containsExactly(PNG_BYTES);
        }
    }

    @Test
    void boundsConcurrentDownloadsAndLookupsEvenAfterClientsCancel() throws Exception {
        String url = "https://image.example.test/fixture";
        var started = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var lookups = new AtomicInteger();
        try (var runtime = new ApacheHttpRuntime(1);
                var client = new ApacheRemoteMediaClient(
                        runtime,
                        TIMEOUT,
                        Set.of("image.example.test"),
                        Set.of(),
                        tls(false),
                        host -> {
                            lookups.incrementAndGet();
                            started.countDown();
                            awaitUninterruptibly(release);
                            throw new IOException("fixture lookup stopped");
                        },
                        false);
                var requests = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var aborts = new ArrayList<Abort>();
                var fetching = new ArrayList<Future<ApacheRemoteMediaClient.Media>>();
                for (int i = 0; i < 16; i++) {
                    var abort = new Abort();
                    aborts.add(abort);
                    fetching.add(requests.submit(() -> client.fetch(url, IMAGE, deadline(), 128, abort, () -> {})));
                }
                assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
                assertThatThrownBy(() -> client.fetch(url, IMAGE, deadline(), 128, RequestAbortSignal.NONE, () -> {}))
                        .isInstanceOf(IOException.class);
                assertThat(lookups).hasValue(16);
                aborts.forEach(Abort::cancel);
                for (var request : fetching) {
                    assertThatThrownBy(() -> request.get(2, TimeUnit.SECONDS))
                            .isInstanceOf(ExecutionException.class)
                            .hasCauseInstanceOf(IOException.class);
                }
                assertThatThrownBy(() -> client.fetch(url, IMAGE, deadline(), 128, RequestAbortSignal.NONE, () -> {}))
                        .isInstanceOf(IOException.class);
                assertThat(lookups).hasValue(16);
            } finally {
                release.countDown();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void accountCooledDuringDownloadUsesFreshUsageAttempt(boolean database) throws Exception {
        verifyAccountRefresh(LlmMediaAccountRefreshScenario.h2(), database, LlmMediaAccountRefreshScenario.Quota.NONE);
    }

    public static void verifyAccountRefresh(CleverConfig config, boolean database) throws Exception {
        for (var quota : LlmMediaAccountRefreshScenario.Quota.values()) {
            verifyAccountRefresh(config, database, quota);
        }
    }

    public static void verifyAccountRefresh(
            CleverConfig config, boolean database, LlmMediaAccountRefreshScenario.Quota quota) throws Exception {
        String alias = "vision-" + id().substring(0, 18);
        try (var fixture = new ImageServer();
                var runtime = new ApacheHttpRuntime(2);
                var images = client(runtime, fixture, Set.of("localhost"))) {
            LlmMediaAccountRefreshScenario.verify(
                    config,
                    database,
                    quota,
                    images,
                    alias,
                    imageRequest(alias, fixture.url("localhost", "/image")),
                    fixture.beforeBody);
        }
    }

    @Test
    void fetchesOnlyAfterResponsesGrantAndQuotaThenInlinesOnNativeAndChatWires() throws Exception {
        var config = new HikariConfig();
        config.setJdbcUrl("jdbc:h2:mem:" + id() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        config.setUsername("sa");
        var upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        var received = new AtomicReference<String>();
        var azureKey = new AtomicReference<String>();
        var nativeAzureKey = new AtomicReference<String>();
        var modelAuthorization = new AtomicReference<String>();
        var vertexBearer = new AtomicReference<String>();
        var claudeKey = new AtomicReference<String>();
        var tokenCalls = new AtomicInteger();
        upstream.createContext("/token", exchange -> {
            try (exchange) {
                tokenCalls.incrementAndGet();
                byte[] bytes =
                        """
                        {"access_token":"vertex-fixture","token_type":"Bearer","expires_in":1800}
                        """
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.createContext("/", exchange -> {
            try (exchange) {
                calls.incrementAndGet();
                modelAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                if (exchange.getRequestURI().getPath().startsWith("/openai/deployments/"))
                    azureKey.set(exchange.getRequestHeaders().getFirst("api-key"));
                if (exchange.getRequestURI().toString().equals("/openai/v1/responses"))
                    nativeAzureKey.set(exchange.getRequestHeaders().getFirst("api-key"));
                received.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                String body = exchange.getRequestURI().getPath().endsWith("/responses")
                        ? """
                        {"id":"resp_fixture","object":"response","created_at":1,"model":"fixture","status":"completed",
                         "output":[{"type":"message","id":"msg_fixture","status":"completed","role":"assistant",
                            "content":[{"type":"output_text","text":"Seen"}]}],
                         "usage":{"input_tokens":3,"output_tokens":2,"total_tokens":5}}
                        """
                        : """
                        {"id":"chat_fixture","object":"chat.completion","created":1,"model":"fixture",
                         "choices":[{"index":0,"message":{"role":"assistant","content":"Seen"},"finish_reason":"stop"}],
                         "usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}
                        """;
                if (exchange.getRequestURI().getPath().endsWith("/messages")) {
                    claudeKey.set(exchange.getRequestHeaders().getFirst("x-api-key"));
                    body =
                            """
                            {"id":"msg_claude","type":"message","role":"assistant","model":"claude-sonnet-4-6",
                             "content":[{"type":"text","text":"Read the PDF"}],"stop_reason":"end_turn",
                             "usage":{"input_tokens":3,"output_tokens":2}}
                            """;
                }
                if (exchange.getRequestURI().getPath().endsWith(":generateContent")) {
                    vertexBearer.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    body =
                            """
                            {"candidates":[{"content":{"role":"model","parts":[{"text":"Heard"}]},"finishReason":"STOP"}],
                             "usageMetadata":{"promptTokenCount":3,"candidatesTokenCount":2,"totalTokenCount":5}}
                            """;
                }
                if (exchange.getRequestURI().getPath().endsWith("/converse")) {
                    body =
                            """
                            {"output":{"message":{"role":"assistant","content":[{"text":"Read with Converse"}]}},
                             "stopReason":"end_turn","usage":{"inputTokens":3,"outputTokens":2,"totalTokens":5}}
                            """;
                }
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
        try (var db = new HikariDataSource(config);
                var fixture = new ImageServer();
                var runtime = new ApacheHttpRuntime(2);
                var images = client(runtime, fixture, Set.of("localhost"));
                var transport = new ApacheLlmTransport(runtime, TIMEOUT);
                var adapter = new OpenAiChatAdapter(
                        transport, TIMEOUT, 4096, 4096, PlatformRuntimeMetrics.disabled(), new JdbcLlmUsageStore(db))) {
            new JdbcSchemaMigrator(db, StandardDatabaseDialect.H2).migrate();
            var identities = new JdbcIdentityStore(db);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("image-owner", null, null, "hash", false, List.of());
            String team = identities
                    .createTeam("image-team", "", owner.id(), List.of())
                    .id();
            var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
            var registry = new JdbcLlmRegistry(db, cipher);
            String url = "http://127.0.0.1:" + upstream.getAddress().getPort();
            var nativeModel = model(
                    registry, team, "openai", url + "/native", "native-response", LlmRegistry.Capability.RESPONSES);
            var bridgeModel = model(
                    registry, team, "openai", url + "/chat", "chat-response", LlmRegistry.Capability.RESPONSES_BRIDGE);
            var azureModel = model(
                    registry, team, "azure-openai", url, "azure-response", LlmRegistry.Capability.RESPONSES_BRIDGE);
            var azureNative = model(
                    registry, team, "azure-openai", url, "azure-native-response", LlmRegistry.Capability.RESPONSES);
            var nativePdf = model(
                    registry, team, "openai", url + "/pdf-native", "pdf-native", LlmRegistry.Capability.RESPONSES);
            var chatPdf = model(
                    registry, team, "openai", url + "/pdf-chat", "pdf-chat", LlmRegistry.Capability.RESPONSES_BRIDGE);
            var vertexAudio = vertexModel(registry, team, url);
            var claudePdf = model(
                    registry,
                    team,
                    "anthropic",
                    url + "/claude",
                    "claude-pdf",
                    LlmRegistry.Capability.RESPONSES_BRIDGE);
            var bedrock = new LlmRegistry.Provider(id(), team, "bedrock", url + "/bedrock", "bedrock", true, true, 0);
            registry.createProvider(
                    bedrock,
                    """
                    {"region":"us-east-1","access_key_id":"AKIATESTTESTTESTTEST",
                     "secret_access_key":"1234567890123456789012345678901234567890"}
                    """);
            var nova = new LlmRegistry.Model(
                    id(),
                    team,
                    "nova-pdf",
                    bedrock.id(),
                    "us.amazon.nova-lite-v1:0",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_AUTO);
            var micro = new LlmRegistry.Model(
                    id(),
                    team,
                    "micro-pdf",
                    bedrock.id(),
                    "amazon.nova-micro-v1:0",
                    true,
                    0,
                    LlmRegistry.Capability.RESPONSES_BRIDGE);
            registry.createModel(nova);
            registry.createModel(micro);
            long now = Instant.now().getEpochSecond();
            var jwt = new LocalJwtService(Optional.of("remote-images-acceptance-test-key"));
            var caller = new ApiTokenRecord(
                    id(), owner.id(), "authorized", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(
                    caller,
                    Set.of(
                            nativeModel.id(),
                            bridgeModel.id(),
                            azureModel.id(),
                            azureNative.id(),
                            nativePdf.id(),
                            chatPdf.id(),
                            vertexAudio.id(),
                            nova.id(),
                            micro.id(),
                            claudePdf.id()));
            var other = new ApiTokenRecord(
                    id(), owner.id(), "other", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            registry.issue(other, Set.of(bridgeModel.id()));
            var auth = new AuthService(
                    CleverConfig.fromSystem(),
                    jwt,
                    new JdbcApiTokenStore(db),
                    identities,
                    new SessionTokenService(new JdbcSessionTokenStore(db)));
            var access = new LlmCallerAccess(auth, registry, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false));
            var disabledRouter = new Router();
            new OpenAiApi(access, adapter, 4096).register(disabledRouter);
            var router = new Router();
            new OpenAiApi(
                            access,
                            adapter,
                            4096,
                            4096,
                            null,
                            TelemetryTracer.disabled(),
                            new LlmChatGuardrails(),
                            images)
                    .register(router);
            String bearer = jwt.issueApiToken(caller);
            String mediaUrl = fixture.url("localhost", "/image");
            try (var disabled = new NettyHttp1TestServer(disabledRouter);
                    var gateway = new NettyHttp1TestServer(router)) {
                String endpoint = "/v1/responses";
                String nativeInput = imageRequest(nativeModel.name(), mediaUrl);
                assertThat(disabled.post(endpoint, bearer, nativeInput).statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(endpoint, jwt.issueApiToken(other), nativeInput)
                                .statusCode())
                        .isEqualTo(403);
                // These exact hosts and paths succeed below without the signed query.
                String query = "?X-Amz-Signature=private-fixture-signature";
                String signedImage = mediaUrl + query;
                String signedPdf = fixture.url("localhost", "/document.pdf") + query;
                for (String body : List.of(
                        imageRequest(nativeModel.name(), signedImage),
                        imageRequest(bridgeModel.name(), signedImage),
                        fileRequest(nativePdf.name(), signedPdf),
                        fileRequest(chatPdf.name(), signedPdf))) {
                    var request = (ObjectNode) JSON.readTree(body);
                    for (boolean stream : List.of(false, true)) {
                        var rejected = gateway.post(
                                endpoint, bearer, request.put("stream", stream).toString());
                        assertThat(rejected.statusCode()).isEqualTo(400);
                        assertThat(JSON.readTree(rejected.body())
                                        .at("/error/code")
                                        .textValue())
                                .isEqualTo("invalid_request");
                        assertThat(rejected.body()).doesNotContain(signedImage, signedPdf, "private-fixture-signature");
                    }
                }
                assertThat(fixture.lookups).hasValue(0);
                assertThat(fixture.calls).hasValue(0);
                assertThat(calls).hasValue(0);
                var quota = new JdbcLlmQuotaStore(db);
                quota.replace(
                        team,
                        LlmQuotaStore.Scope.TARGET,
                        nativeModel.providerId(),
                        0,
                        new LlmQuotaStore.Limits(null, null, null, 1L));
                for (var model : List.of(nativeModel, bridgeModel, azureModel)) {
                    var response = gateway.post(
                            endpoint,
                            bearer,
                            imageRequest(model.name(), mediaUrl),
                            Map.of("cookie", List.of("private-caller-cookie")));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    assertThat(received.get())
                            .contains("data:image/png;base64," + PNG)
                            .doesNotContain(mediaUrl);
                    assertThat(adapterUsage(
                                    db,
                                    team,
                                    response.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow()))
                            .isEqualTo(1);
                }
                assertThat(fixture.receivedCredential.get()).isFalse();
                assertThat(azureKey.get()).isEqualTo("provider-credential");
                assertThat(gateway.post(endpoint, bearer, nativeInput).statusCode())
                        .isEqualTo(429);
                assertThat(fixture.calls).hasValue(3);
                assertThat(calls).hasValue(3);
                String pdfUrl = fixture.url("localhost", "/document.pdf");
                String nativePdfInput = fileRequest(nativePdf.name(), pdfUrl);
                assertThat(disabled.post(endpoint, bearer, nativePdfInput).statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(endpoint, jwt.issueApiToken(other), nativePdfInput)
                                .statusCode())
                        .isEqualTo(403);
                assertThat(fixture.calls).hasValue(3);
                for (var model : List.of(nativePdf, chatPdf)) {
                    var response = gateway.post(endpoint, bearer, fileRequest(model.name(), pdfUrl));
                    assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
                    assertThat(received.get())
                            .contains("data:application/pdf;base64,JVBERi0xLjcK", "manual.pdf")
                            .doesNotContain(pdfUrl, "file_id");
                }
                String badPdf = fixture.url("localhost", "/spoof.pdf");
                var bad = gateway.post(endpoint, bearer, fileRequest(nativePdf.name(), badPdf));
                assertThat(bad.statusCode()).isEqualTo(502);
                assertThat(bad.body()).contains("remote_file_unavailable").doesNotContain(badPdf);
                assertThat(calls).hasValue(5);
                assertThat(fixture.calls).hasValue(6);
                String wav = fixture.url("localhost", "/sample.wav");
                assertThat(gateway.post(endpoint, jwt.issueApiToken(other), audioRequest(vertexAudio.name(), wav))
                                .statusCode())
                        .isEqualTo(403);
                assertThat(gateway.post(endpoint, bearer, audioRequest(chatPdf.name(), wav))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(tokenCalls).hasValue(0);
                assertThat(fixture.calls).hasValue(6);
                String mp3 = fixture.url("localhost", "/sample.mp3");
                var wavResponse =
                        verifyAudio(gateway, endpoint, bearer, vertexAudio.name(), wav, "audio/wav", WAVE, received);
                var mp3Response =
                        verifyAudio(gateway, endpoint, bearer, vertexAudio.name(), mp3, "audio/mpeg", MPEG, received);
                for (var response : List.of(wavResponse, mp3Response))
                    assertThat(adapterUsage(
                                    db,
                                    team,
                                    response.headers()
                                            .firstValue("x-clever-request-id")
                                            .orElseThrow()))
                            .isEqualTo(1);
                assertThat(vertexBearer.get()).isEqualTo("Bearer vertex-fixture");
                assertThat(tokenCalls).hasValue(1);
                assertThat(fixture.receivedCredential.get()).isFalse();
                assertThat(fixture.calls).hasValue(8);
                assertThat(calls).hasValue(7);
                var vertexPdf = gateway.post(endpoint, bearer, fileRequest(vertexAudio.name(), pdfUrl));
                assertThat(vertexPdf.statusCode()).as(vertexPdf.body()).isEqualTo(200);
                assertThat(received.get())
                        .contains("inlineData", "application/pdf", "JVBERi0xLjcK")
                        .doesNotContain(pdfUrl);
                assertThat(fixture.calls).hasValue(9);
                assertThat(calls).hasValue(8);
                var mixed = gateway.post(
                        endpoint,
                        bearer,
                        """
                        {"model":"%s","input":[{"role":"user","content":[{"type":"input_text","text":"Summarize"},
                          {"type":"input_file","file_id":"%s"},{"type":"input_file","file_id":"%s"}]}]}
                        """
                                .formatted(vertexAudio.name(), wav, pdfUrl));
                assertThat(mixed.statusCode()).as(mixed.body()).isEqualTo(200);
                assertThat(received.get())
                        .contains("audio/wav", "application/pdf")
                        .doesNotContain(wav, pdfUrl);
                assertThat(fixture.calls).hasValue(11);
                assertThat(calls).hasValue(9);

                var claude = gateway.post(endpoint, bearer, fileRequest(claudePdf.name(), pdfUrl));
                assertThat(claude.statusCode()).as(claude.body()).isEqualTo(200);
                assertThat(claude.body()).contains("Read the PDF");
                var document = JSON.readTree(received.get()).at("/messages/0/content/0");
                assertThat(document.path("type").stringValue(null)).isEqualTo("document");
                assertThat(document.at("/source/media_type").stringValue(null)).isEqualTo("application/pdf");
                assertThat(document.at("/source/data").stringValue(null)).isEqualTo("JVBERi0xLjcK");
                assertThat(claudeKey).hasValue("provider-credential");
                assertThat(fixture.receivedCredential.get()).isFalse();
                assertThat(fixture.calls).hasValue(12);
                assertThat(calls).hasValue(10);

                var inlineClaudePdf = gateway.post(
                        endpoint,
                        bearer,
                        fileRequest(claudePdf.name(), pdfUrl)
                                .replace("file_id", "file_data")
                                .replace(pdfUrl, "data:application/pdf;base64,JVBERi0xLjcK"));
                assertThat(inlineClaudePdf.statusCode())
                        .as(inlineClaudePdf.body())
                        .isEqualTo(200);
                assertThat(JSON.readTree(received.get()).at("/messages/0/content/0"))
                        .isEqualTo(document);
                assertThat(fixture.calls).hasValue(12);
                assertThat(calls).hasValue(11);

                String imagePart = "{\"type\":\"input_image\",\"image_url\":\"" + mediaUrl + "\"}";
                String fiveImages = "{\"model\":\"chat-response\",\"input\":[{\"role\":\"user\",\"content\":["
                        + (imagePart + ",").repeat(4) + imagePart + "]}]}";
                assertThat(gateway.post(endpoint, bearer, fiveImages).statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(endpoint, bearer, nativePdfInput.replace("manual.pdf", "folder/manual.pdf"))
                                .statusCode())
                        .isEqualTo(400);
                String missingHandle =
                        "{\"type\":\"input_file\",\"file_id\":\"file-0123456789abcdef0123456789abcdef\"}";
                String mixHandles = nativePdfInput.replace("\"content\":[", "\"content\":[" + missingHandle + ",");
                assertThat(gateway.post(endpoint, bearer, mixHandles).statusCode())
                        .isEqualTo(404);
                String paddedInput = imageRequest(bridgeModel.name(), mediaUrl)
                        .replace("\"content\":[", "\"content\":[{\"type\":\"input_text\",\"text\":\"PADDING\"},");
                String nearLimit = paddedInput.replace("PADDING", "x".repeat(4096 - paddedInput.length() - 20));
                assertThat(gateway.post(endpoint, bearer, nearLimit).statusCode())
                        .isEqualTo(413);
                assertThat(fixture.calls).hasValue(12);
                assertThat(calls).hasValue(11);
                var invalidImage = gateway.post(
                        endpoint, bearer, imageRequest(bridgeModel.name(), fixture.url("localhost", "/invalid")));
                assertThat(invalidImage.statusCode()).isEqualTo(502);
                assertThat(invalidImage.body()).contains("remote_image_unavailable");
                assertThat(fixture.calls).hasValue(13);
                assertThat(calls).hasValue(11);

                var bridgeProvider =
                        registry.provider(team, bridgeModel.providerId()).orElseThrow();
                fixture.beforeBody.set(() -> {
                    fixture.beforeBody.set(null);
                    try {
                        registry.updateProvider(bridgeProvider, true, "rotated-fixture-credential");
                    } catch (java.sql.SQLException failed) {
                        throw new AssertionError(failed);
                    }
                });
                var stale = gateway.post(endpoint, bearer, imageRequest(bridgeModel.name(), mediaUrl));
                assertThat(stale.statusCode()).as(stale.body()).isEqualTo(403);
                String audited =
                        stale.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(new JdbcLlmUsageStore(db).diagnostics(team, audited))
                        .singleElement()
                        .satisfies(attempt -> assertThat(attempt.outcome()).isEqualTo("UPSTREAM_ERROR"));
                assertThat(fixture.calls).hasValue(14);
                assertThat(calls).hasValue(11);
                var retried = gateway.post(endpoint, bearer, imageRequest(bridgeModel.name(), mediaUrl));
                assertThat(retried.statusCode()).as(retried.body()).isEqualTo(200);
                assertThat(modelAuthorization).hasValue("Bearer rotated-fixture-credential");
                assertThat(fixture.receivedCredential.get()).isFalse();
                assertThat(fixture.calls).hasValue(15);
                assertThat(calls).hasValue(12);

                String novaRequest = fileRequest(nova.name(), pdfUrl);
                int lookups = fixture.lookups.get();
                assertThat(gateway.post(endpoint, jwt.issueApiToken(other), novaRequest)
                                .statusCode())
                        .isEqualTo(403);
                assertThat(disabled.post(endpoint, bearer, novaRequest).statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(endpoint, bearer, fileRequest(micro.name(), pdfUrl))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(gateway.post(
                                        endpoint,
                                        bearer,
                                        novaRequest.replace("\"filename\"", "\"detail\":\"high\",\"filename\""))
                                .statusCode())
                        .isEqualTo(400);
                String signed = fileRequest(nova.name(), pdfUrl + "?X-Amz-Signature=private-fixture-signature");
                for (boolean stream : List.of(false, true)) {
                    var rejected = gateway.post(
                            endpoint, bearer, signed.replace("\"input\":", "\"stream\":" + stream + ",\"input\":"));
                    assertThat(rejected.statusCode()).isEqualTo(400);
                    assertThat(rejected.body()).doesNotContain("private-fixture-signature", pdfUrl);
                }
                assertThat(gateway.post(
                                        endpoint,
                                        bearer,
                                        novaRequest.replace("\"content\":[", "\"content\":[" + missingHandle + ","))
                                .statusCode())
                        .isEqualTo(404);
                assertThat(fixture.lookups).hasValue(lookups);
                assertThat(fixture.calls).hasValue(15);
                assertThat(calls).hasValue(12);
                quota.replace(
                        team,
                        LlmQuotaStore.Scope.TARGET,
                        nova.providerId(),
                        0,
                        new LlmQuotaStore.Limits(null, null, null, 1L));
                var accepted =
                        gateway.post(endpoint, bearer, novaRequest, Map.of("cookie", List.of("private-caller-cookie")));
                assertThat(accepted.statusCode()).as(accepted.body()).isEqualTo(200);
                assertThat(accepted.body()).contains("Read with Converse");
                String requestId =
                        accepted.headers().firstValue("x-clever-request-id").orElseThrow();
                assertThat(new JdbcLlmUsageStore(db).diagnostics(team, requestId))
                        .singleElement()
                        .satisfies(attempt -> {
                            assertThat(attempt.providerId()).isEqualTo(nova.providerId());
                            assertThat(attempt.outcome()).isEqualTo("SUCCESS");
                            assertThat(attempt.totalTokens()).isEqualTo(5L);
                        });
                var blocks = JSON.readTree(received.get()).at("/messages/0/content");
                assertThat(blocks.at("/0/document/format").textValue()).isEqualTo("pdf");
                assertThat(blocks.at("/0/document/name").textValue()).isEqualTo("Document 1");
                assertThat(blocks.at("/0/document/source/bytes").textValue()).isEqualTo("JVBERi0xLjcK");
                assertThat(blocks.at("/1/text").textValue()).isEqualTo(".");
                assertThat(received.get()).doesNotContain(pdfUrl, "manual.pdf", "citations");
                assertThat(modelAuthorization.get()).startsWith("AWS4-HMAC-SHA256 ");
                assertThat(fixture.receivedCredential.get()).isFalse();
                int afterSuccess = fixture.lookups.get();
                assertThat(gateway.post(endpoint, bearer, novaRequest).statusCode())
                        .isEqualTo(429);
                assertThat(fixture.lookups).hasValue(afterSuccess);
                assertThat(fixture.calls).hasValue(16);
                assertThat(calls).hasValue(13);

                var image = imageRequest(azureNative.name(), mediaUrl);
                assertThat(gateway.post(endpoint, jwt.issueApiToken(other), image)
                                .statusCode())
                        .isEqualTo(403);
                assertThat(gateway.post(endpoint, bearer, fileRequest(azureNative.name(), pdfUrl))
                                .statusCode())
                        .isEqualTo(400);
                assertThat(fixture.lookups).hasValue(afterSuccess);
                var azure = gateway.post(endpoint, bearer, image);
                assertThat(azure.statusCode()).as(azure.body()).isEqualTo(200);
                assertThat(nativeAzureKey).hasValue("provider-credential");
                assertThat(modelAuthorization.get()).isNull();
                assertThat(received.get())
                        .contains("data:image/png;base64," + PNG)
                        .doesNotContain(mediaUrl);
                assertThat(fixture.receivedCredential.get()).isFalse();
                assertThat(fixture.calls).hasValue(17);
                assertThat(calls).hasValue(14);
                assertThat(adapterUsage(
                                db,
                                team,
                                azure.headers()
                                        .firstValue("x-clever-request-id")
                                        .orElseThrow()))
                        .isEqualTo(1);
            }
        } finally {
            upstream.stop(0);
        }
    }

    private static int adapterUsage(HikariDataSource db, String team, String key) throws Exception {
        return new JdbcLlmUsageStore(db).diagnostics(team, key).size();
    }

    private static ApacheRemoteMediaClient client(ApacheHttpRuntime runtime, ImageServer server, Set<String> hosts)
            throws Exception {
        return new ApacheRemoteMediaClient(
                runtime,
                TIMEOUT,
                hosts,
                hosts,
                tls(false),
                host -> {
                    server.lookups.incrementAndGet();
                    return server.resolvedAddress.get();
                },
                true);
    }

    private static String imageRequest(String alias, String url) {
        return """
                {"model":"%s","input":[{"role":"user","content":[{"type":"input_image","image_url":"%s"}]}]}
                """
                .formatted(alias, url);
    }

    private static String fileRequest(String alias, String url) {
        return """
                {"model":"%s","input":[{"role":"user","content":[{"type":"input_file","file_id":"%s","filename":"manual.pdf"}]}]}
                """
                .formatted(alias, url);
    }

    private static java.net.http.HttpResponse<String> verifyAudio(
            NettyHttp1TestServer gateway,
            String endpoint,
            String bearer,
            String alias,
            String url,
            String mime,
            byte[] data,
            AtomicReference<String> received)
            throws Exception {
        var response = gateway.post(endpoint, bearer, audioRequest(alias, url));
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertThat(response.body()).contains("Heard");
        assertThat(received.get())
                .contains("inlineData", mime, Base64.getEncoder().encodeToString(data))
                .doesNotContain(url, "fileUri", "file_id");
        return response;
    }

    private static String audioRequest(String alias, String url) {
        return """
                {"model":"%s","input":[{"role":"user","content":[{"type":"input_text","text":"Transcribe"},
                    {"type":"input_file","file_id":"%s"}]}]}
                """
                .formatted(alias, url);
    }

    private static LlmRegistry.Model vertexModel(JdbcLlmRegistry registry, String team, String origin)
            throws Exception {
        String base = origin + "/v1/projects/fixture-project/locations/us-central1";
        String key;
        try (var input = ApacheRemoteMediaClientTest.class.getResourceAsStream(KEY)) {
            key = new String(input.readAllBytes(), StandardCharsets.US_ASCII).replace("\n", "\\n");
        }
        String secret =
                """
                {"client_email":"fixture@example.iam.gserviceaccount.com","private_key":"%s","token_uri":"%s/token"}
                """
                        .formatted(key, origin);
        var provider = new LlmRegistry.Provider(id(), team, "vertex", base, "vertex", true, true, 0);
        registry.createProvider(provider, secret);
        var model = new LlmRegistry.Model(
                id(),
                team,
                "vertex-audio",
                provider.id(),
                "gemini-2.5-flash",
                true,
                0,
                LlmRegistry.Capability.RESPONSES_BRIDGE);
        registry.createModel(model);
        return model;
    }

    private static LlmRegistry.Model model(
            JdbcLlmRegistry registry,
            String team,
            String adapter,
            String base,
            String alias,
            LlmRegistry.Capability capability)
            throws Exception {
        var provider = new LlmRegistry.Provider(id(), team, alias, base, adapter, true, true, 0);
        registry.createProvider(provider, "provider-credential");
        String providerModel =
                "anthropic".equals(adapter) ? "claude-sonnet-4-6" : alias.startsWith("pdf-") ? "gpt-4o" : "fixture";
        var model = new LlmRegistry.Model(id(), team, alias, provider.id(), providerModel, true, 0, capability);
        registry.createModel(model);
        return model;
    }

    private static SSLContext tls(boolean server) throws Exception {
        Certificate cert;
        try (var input = ApacheRemoteMediaClientTest.class.getResourceAsStream(CERT)) {
            cert = CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        var store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null);
        var tls = SSLContext.getInstance("TLS");
        if (server) {
            var password = new char[0];
            byte[] encoded;
            try (var input = ApacheRemoteMediaClientTest.class.getResourceAsStream(KEY)) {
                String pem = new String(input.readAllBytes(), StandardCharsets.US_ASCII);
                encoded = Base64.getMimeDecoder()
                        .decode(pem.replace("-----BEGIN PRIVATE KEY-----", "")
                                .replace("-----END PRIVATE KEY-----", ""));
            }
            var key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(encoded));
            store.setKeyEntry("fixture", key, password, new Certificate[] {cert});
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(store, password);
            tls.init(managers.getKeyManagers(), null, null);
        } else {
            store.setCertificateEntry("fixture", cert);
            var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            managers.init(store);
            tls.init(null, managers.getTrustManagers(), null);
        }
        return tls;
    }

    private record MediaFixture(ApacheRemoteMediaClient.Kind kind, String type, byte[] body) {}

    private record MediaReply(List<String> types, String encoding, byte[] body) {}

    private static byte[] header(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static void awaitUninterruptibly(CountDownLatch latch) {
        boolean interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException cancelled) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    private static final class Abort implements RequestAbortSignal {
        private final CompletableFuture<Void> stopped = new CompletableFuture<>();

        void cancel() {
            stopped.complete(null);
        }

        @Override
        public boolean isAborted() {
            return stopped.isDone();
        }

        @Override
        public CompletionStage<Void> whenAborted() {
            return stopped;
        }
    }

    private static final class ImageServer implements AutoCloseable {
        private final HttpsServer server;
        private final AtomicInteger calls = new AtomicInteger();
        private final AtomicInteger lookups = new AtomicInteger();
        private final AtomicReference<InetAddress> resolvedAddress = new AtomicReference<>();
        private final AtomicReference<String> host = new AtomicReference<>();
        private final AtomicReference<MediaReply> override = new AtomicReference<>();
        private final AtomicReference<Runnable> beforeBody = new AtomicReference<>();
        private final AtomicReference<Boolean> receivedCredential = new AtomicReference<>(false);

        ImageServer() throws Exception {
            resolvedAddress.set(InetAddress.getByAddress(new byte[] {127, 0, 0, 1}));
            server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setHttpsConfigurator(new HttpsConfigurator(tls(true)));
            server.createContext("/", exchange -> {
                try (exchange) {
                    calls.incrementAndGet();
                    var headers = exchange.getRequestHeaders();
                    host.set(headers.getFirst("host"));
                    if (headers.getFirst("authorization") != null
                            || headers.getFirst("cookie") != null
                            || headers.getFirst("api-key") != null) receivedCredential.set(true);
                    var path = exchange.getRequestURI().getPath();
                    if ("/redirect".equals(path)) {
                        exchange.getResponseHeaders().add("Location", "/image");
                        exchange.sendResponseHeaders(302, -1);
                        return;
                    }
                    byte[] body = "/oversize".equals(path)
                            ? new byte[256]
                            : "/invalid".equals(path) ? new byte[] {0, 1, 2} : PNG_BYTES;
                    if ("/document.pdf".equals(path)) body = "%PDF-1.7\n".getBytes(StandardCharsets.US_ASCII);
                    String mime = path.endsWith(".pdf") ? "application/pdf" : "image/png";
                    if ("/sample.wav".equals(path)) {
                        body = WAVE;
                        mime = "audio/wav";
                    }
                    if ("/sample.mp3".equals(path)) {
                        body = MPEG;
                        mime = "audio/mp3";
                    }
                    var reply = override.get();
                    var outgoing = exchange.getResponseHeaders();
                    if (reply == null) outgoing.add("Content-Type", mime);
                    else {
                        for (String type : reply.types()) outgoing.add("Content-Type", type);
                        if (reply.encoding() != null) outgoing.add("Content-Encoding", reply.encoding());
                        body = reply.body();
                    }
                    exchange.sendResponseHeaders(200, body.length);
                    var gate = beforeBody.get();
                    if (gate != null) gate.run();
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String url(String name, String path) {
            return "https://" + name + ":" + port() + path;
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static long deadline() {
        return System.nanoTime() + TIMEOUT.toNanos();
    }

    private static String id() {
        return UUID.randomUUID().toString();
    }
}
