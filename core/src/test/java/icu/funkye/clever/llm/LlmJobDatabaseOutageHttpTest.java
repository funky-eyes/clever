package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.auth.*;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.JdbcStorageBackend;
import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.security.SecretCipher;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.snapshot.BoundedSnapshot;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.h2.tools.Server;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class LlmJobDatabaseOutageHttpTest {
    @Test
    void batchCreationQueuesWhileDatabaseIsDownAndRecovers(@TempDir Path directory) throws Exception {
        Server database = Server.createTcpServer("-tcpPort", "0", "-baseDir", directory.toString(), "-ifNotExists")
                .start();
        int port = database.getPort();
        String url = "jdbc:h2:tcp://127.0.0.1:" + port + "/jobs;MODE=MySQL;DATABASE_TO_LOWER=TRUE";
        var cipher = SecretCipher.fromBase64(Optional.of(Base64.getEncoder().encodeToString(new byte[32])));
        var jwt = new LocalJwtService(Optional.of("test-only-job-tcp-outage-signing-key"));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var mutations = new AtomicInteger();
        byte[] input = ("{\"custom_id\":\"one\",\"method\":\"POST\",\"url\":\"/v1/chat/completions\","
                        + "\"body\":{\"model\":\"native\",\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}}\n")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] body;
                if (exchange.getRequestURI().getPath().endsWith("/content")) {
                    body = input;
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                } else {
                    if ("POST".equals(exchange.getRequestMethod())) mutations.incrementAndGet();
                    body = ("{\"id\":\"batch-native\",\"object\":\"batch\",\"input_file_id\":\"native-input\","
                                    + "\"endpoint\":\"/v1/chat/completions\",\"completion_window\":\"24h\",\"created_at\":21,\"status\":\"validating\"}")
                            .getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                }
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try (var backend = new JdbcStorageBackend(LlmSnapshotCallerTest.config(url), cipher)) {
            var stores = backend.stores();
            var identities = stores.require(IdentityStore.class);
            identities.ensureBuiltInRoles();
            var owner = identities.createUser("owner", null, null, "hash", false, List.of());
            String team =
                    identities.createTeam("team", "", owner.id(), List.of()).id();
            var registry = stores.require(LlmRegistry.class);
            registry.createProvider(
                    new LlmRegistry.Provider(
                            "provider",
                            team,
                            "provider",
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
                            "openai",
                            true,
                            true,
                            0),
                    "secret");
            registry.createModel(new LlmRegistry.Model(
                    "files", team, "files", "provider", "native", true, 0, LlmRegistry.Capability.FILES));
            registry.createModel(new LlmRegistry.Model(
                    "batch", team, "batch", "provider", "native", true, 0, LlmRegistry.Capability.BATCH));
            long now = Instant.now().getEpochSecond();
            var token = new ApiTokenRecord(
                    "caller", owner.id(), "caller", Set.of("llm.invoke"), Set.of(team), false, now, now + 3600, null);
            stores.require(LlmCallerStore.class).issue(token, Set.of("files", "batch"));
            var durableFiles = stores.require(LlmFileStore.class);
            String file = "file-" + UUID.randomUUID().toString().replace("-", "");
            durableFiles.insert(new LlmFileStore.Entry(
                    file,
                    team,
                    "files",
                    "files",
                    "provider",
                    0,
                    "native-input",
                    "input.jsonl",
                    "batch",
                    input.length,
                    now,
                    "processed",
                    null));
            var durableJobs = stores.require(LlmJobStore.class);
            var durableUsage = (JdbcLlmUsageStore) stores.require(LlmUsageStore.class);
            var loader = JdbcLlmCompositeSnapshotLoader.forVerifiedStores(stores);
            var resourceLoader = JdbcLlmResourceSnapshotLoader.forVerifiedStores(stores);
            try (var snapshot = new BoundedSnapshot<>(
                            loader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            JdbcLlmCompositeSnapshotLoader.Snapshot::sameData,
                            Duration.ofSeconds(30));
                    var resources = new BoundedSnapshot<>(
                            resourceLoader::load,
                            Duration.ofMillis(100),
                            Duration.ofSeconds(5),
                            Objects::equals,
                            Duration.ofSeconds(30));
                    var prices = new LlmPriceSnapshot(durableUsage);
                    var usageQueue = new LlmUsageWriteQueue(PlatformRuntimeMetrics.disabled());
                    var resourceQueue = new LlmResourceWriteQueue(1, Duration.ofSeconds(10));
                    var transport = new ApacheLlmTransport(2, Duration.ofSeconds(3));
                    var adapter = new OpenAiChatAdapter(
                            transport,
                            Duration.ofSeconds(5),
                            65536,
                            65536,
                            PlatformRuntimeMetrics.disabled(),
                            new LlmAsyncUsageStore(durableUsage, usageQueue, prices))) {
                snapshot.start();
                resources.start();
                long warmup = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (true) {
                    try {
                        snapshot.get();
                        resources.get();
                        break;
                    } catch (BoundedSnapshot.SnapshotUnavailableException waiting) {
                        if (System.nanoTime() >= warmup) throw waiting;
                        Thread.sleep(25);
                    }
                }
                var auth = new AuthService(
                        CleverConfig.fromSystem(),
                        jwt,
                        stores.require(ApiTokenStore.class),
                        identities,
                        new SessionTokenService(stores.require(SessionTokenStore.class)));
                var targets = new UpstreamTargetPolicy(Set.of("127.0.0.1"), false);
                var access = LlmCallerAccess.fromSystemWithSnapshot(
                        auth,
                        stores.require(LlmCallerStore.class),
                        targets,
                        LlmOidcCallers.disabled(),
                        registry,
                        stores.require(LlmProviderAccountStore.class),
                        snapshot::get,
                        new LlmAsyncUsageStore(durableUsage, usageQueue, prices));
                var files = new LlmLocalFileStore(durableFiles, resourceQueue, resources::get, snapshot::get);
                var jobs =
                        new LlmLocalJobStore(durableJobs, durableFiles, resourceQueue, resources::get, snapshot::get);
                var router = new Router();
                new OpenAiApi(access, adapter, 65536).register(router, files, jobs, targets, null);
                try (var gateway = new NettyHttp1TestServer(router)) {
                    String bearer = jwt.issueApiToken(token);
                    database.stop();
                    long stopped = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while ((snapshot.refreshFailures() == 0 || resources.refreshFailures() == 0)
                            && System.nanoTime() < stopped) Thread.sleep(25);
                    assertThat(snapshot.refreshFailures()).isPositive();
                    assertThat(resources.refreshFailures()).isPositive();
                    Thread.sleep(5200);
                    String request = "{\"input_file_id\":\"" + file
                            + "\",\"endpoint\":\"/v1/chat/completions\",\"completion_window\":\"24h\"}";
                    var created = gateway.post("/v1/batches", bearer, request);
                    assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
                    String id = OpenAiChatJson.JSON
                            .readTree(created.body())
                            .path("id")
                            .asText();
                    assertThat(gateway.get("/v1/batches/" + id, bearer).statusCode())
                            .isEqualTo(404);
                    var blocked = gateway.post("/v1/batches", bearer, request);
                    assertThat(blocked.statusCode()).as(blocked.body()).isEqualTo(503);
                    assertThat(mutations).hasValue(1);
                    database = Server.createTcpServer(
                                    "-tcpPort",
                                    Integer.toString(port),
                                    "-baseDir",
                                    directory.toString(),
                                    "-ifNotExists")
                            .start();
                    long recovery = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
                    while (System.nanoTime() < recovery) {
                        try {
                            if (durableJobs.findBound(team, "batch", id).isPresent()
                                    && jobs.findBound(team, "batch", id).isPresent()) break;
                        } catch (Exception waiting) {
                            /* retry after database recovery */
                        }
                        Thread.sleep(100);
                    }
                    assertThat(durableJobs.findBound(team, "batch", id)).isPresent();
                    var listing = gateway.get("/v1/batches", bearer);
                    while (listing.statusCode() == 503 && System.nanoTime() < recovery) {
                        Thread.sleep(100);
                        listing = gateway.get("/v1/batches", bearer);
                    }
                    assertThat(listing.statusCode()).as(listing.body()).isEqualTo(200);
                    assertThat(listing.body()).contains(id);
                }
            }
        } finally {
            database.stop();
            server.stop(0);
            assertThat(database.isRunning(false)).isFalse();
        }
    }
}
