package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import redis.clients.jedis.DefaultJedisClientConfig;
import redis.clients.jedis.HostAndPort;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.SslOptions;
import redis.clients.jedis.exceptions.JedisException;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class LlmRedisSentinelTest {
    private static final String CACHE_USER = "cache-app";
    private static final String CACHE_PASSWORD = "test-only-primary-password";
    private static final String DISCOVERY_USER = "cache-discovery";
    private static final String DISCOVERY_PASSWORD = "test-only-sentinel-password";
    private static final String MASTER = "clever-fixture";
    private static final String NS = "sentinel-fixture";
    private static final String WIRE_PREFIX = "clever:llm-exact:v1:" + NS + ":";
    private static final byte[] ORIGINAL = "before failover".getBytes(StandardCharsets.UTF_8);
    private static final byte[] UPDATED = "after failover".getBytes(StandardCharsets.UTF_8);
    private static final LlmExactChatCache.Key KEY = new LlmExactChatCache.Key("a".repeat(64));

    @Test
    void rejectsCredentialUrlsPlaintextAndIncompleteSettings() {
        var tls = SslOptions.defaults();
        for (String seeds : List.of(
                "redis://localhost:26379",
                "rediss://user:password@localhost",
                "rediss://localhost/0",
                "rediss://localhost#fragment",
                "rediss://localhost,rediss://localhost:26379",
                "rediss://localhost,")) {
            assertThatThrownBy(() -> LlmRedisReplyStore.openSentinel(
                            seeds, MASTER, NS, CACHE_USER, CACHE_PASSWORD, DISCOVERY_USER, DISCOVERY_PASSWORD, tls))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining("user:password");
        }
        assertThatThrownBy(() -> LlmRedisReplyStore.openSentinel(
                        "rediss://localhost", MASTER, NS, CACHE_USER, CACHE_PASSWORD, DISCOVERY_USER, null, tls))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> LlmRedisReplyStore.openSentinel(
                        "rediss://localhost",
                        "invalid master",
                        NS,
                        CACHE_USER,
                        CACHE_PASSWORD,
                        DISCOVERY_USER,
                        DISCOVERY_PASSWORD,
                        tls))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @Timeout(45)
    void realTlsSentinelSwitchesTheSameCacheToThePromotedPrimary(@TempDir Path temp) throws Exception {
        String binary = System.getenv("CLEVER_TEST_REDIS_SENTINEL_SERVER");
        if (binary == null || binary.isBlank()) binary = System.getenv("CLEVER_TEST_REDIS_VECTOR_SERVER");
        assumeTrue(binary != null && !binary.isBlank(), "Set CLEVER_TEST_REDIS_SENTINEL_SERVER to a TLS Redis binary");
        try (var redis = new RedisProcesses(binary, temp)) {
            // Both clients start before a Sentinel is present. Startup never waits for discovery.
            try (var cache = redis.cache(DISCOVERY_PASSWORD);
                    var wrongSentinel = redis.cache(CACHE_PASSWORD)) {
                assertThat(cache.put(KEY, ORIGINAL, 30)).isFalse();
                assertThat(cache.get(KEY, 128)).isNull();
                redis.start();
                await("cache discovers the current primary", () -> cache.put(KEY, ORIGINAL, 30));
                await("the replica receives the same exact entry", () -> redis.replicaHas(ORIGINAL));
                assertThat(cache.get(KEY, 128)).isEqualTo(ORIGINAL);
                assertThat(wrongSentinel.get(KEY, 128)).isNull();
                assertThat(wrongSentinel.put(KEY, UPDATED, 30)).isFalse();
                await("Sentinel observes a healthy replica", redis::readyReplica);
                try (var controller = redis.controller()) {
                    assertThat(controller.sentinelFailover(MASTER)).isEqualTo("OK");
                }
                await("Sentinel announces the promoted replica", redis::replicaPromoted);
                // The original primary remains online so the client must follow Sentinel's switch notification.
                await(
                        "cache writes through the promoted primary",
                        () -> cache.put(KEY, UPDATED, 30) && redis.replicaHas(UPDATED));
                assertThat(cache.get(KEY, 128)).isEqualTo(UPDATED);
                try (var promoted = redis.replica()) {
                    assertThat(promoted.pttl(WIRE_PREFIX + KEY.digest()))
                            .isPositive()
                            .isLessThanOrEqualTo(30_000);
                }
            }
        }
    }

    private static void await(String description, BooleanSupplier test) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
        do {
            try {
                if (test.getAsBoolean()) return;
            } catch (JedisException retry) {
                // Discovery and Redis role transitions can temporarily close a pool.
            }
            Thread.sleep(50);
        } while (deadline - System.nanoTime() > 0);
        throw new AssertionError(description);
    }

    private static final class RedisProcesses implements AutoCloseable {
        private final Path directory;
        private final String binary;
        private final SslOptions tls;
        private final int primaryPort = port();
        private final int replicaPort = port();
        private final int sentinelPort = port();
        private final List<Process> processes = new ArrayList<>();

        RedisProcesses(String binary, Path directory) throws Exception {
            this.binary = binary;
            this.directory = directory;
            var cert = directory.resolve("redis.crt");
            var key = directory.resolve("redis.key");
            var trust = directory.resolve("trust.p12");
            run(
                    "openssl",
                    "req",
                    "-x509",
                    "-newkey",
                    "rsa:2048",
                    "-nodes",
                    "-days",
                    "1",
                    "-keyout",
                    key.toString(),
                    "-out",
                    cert.toString(),
                    "-subj",
                    "/CN=localhost",
                    "-addext",
                    "subjectAltName=DNS:localhost,IP:127.0.0.1");
            run(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-importcert",
                    "-noprompt",
                    "-alias",
                    "redis",
                    "-file",
                    cert.toString(),
                    "-keystore",
                    trust.toString(),
                    "-storetype",
                    "PKCS12",
                    "-storepass",
                    "test-only-trust-pass");
            tls = SslOptions.builder()
                    .truststore(trust.toFile(), "test-only-trust-pass".toCharArray())
                    .build();
        }

        private void run(String... command) throws Exception {
            var process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(
                            directory.resolve("tls.log").toFile()))
                    .start();
            try {
                if (!process.waitFor(8, TimeUnit.SECONDS) || process.exitValue() != 0)
                    throw new IOException("Cannot create the Redis Sentinel test certificate");
            } finally {
                if (process.isAlive()) process.destroyForcibly();
            }
        }

        private static int port() throws IOException {
            try (var socket = new ServerSocket(0, 1, InetAddress.ofLiteral("127.0.0.1"))) {
                return socket.getLocalPort();
            }
        }

        private String tlsConfig(int port) {
            return """
                    bind 127.0.0.1
                    port 0
                    tls-port %d
                    tls-cert-file %s/redis.crt
                    tls-key-file %s/redis.key
                    tls-ca-cert-file %s/redis.crt
                    tls-auth-clients no
                    tls-replication yes
                    protected-mode yes
                    """
                    .formatted(port, directory, directory, directory);
        }

        private void launch(String name, String config, boolean sentinel) throws IOException {
            Path file = directory.resolve(name + ".conf");
            Path data = Files.createDirectory(directory.resolve(name));
            Files.writeString(file, config + "\ndir " + data + "\n");
            var argv = new ArrayList<>(List.of(binary, file.toString()));
            if (sentinel) argv.add("--sentinel");
            processes.add(new ProcessBuilder(argv)
                    .redirectErrorStream(true)
                    .redirectOutput(directory.resolve(name + ".log").toFile())
                    .start());
        }

        void start() throws Exception {
            String shared =
                    """
                    appendonly no
                    save ""
                    repl-diskless-sync-delay 0
                    user default off
                    user cache-app on >test-only-primary-password ~clever:llm-exact:v1:sentinel-fixture:* +role +getrange +set +pttl +client|setinfo
                    user replication on >test-only-replication-password ~* &* +@all
                    masteruser replication
                    masterauth test-only-replication-password
                    """;
            launch("primary", tlsConfig(primaryPort) + shared, false);
            launch("replica", tlsConfig(replicaPort) + shared + "replicaof 127.0.0.1 " + primaryPort + "\n", false);
            await("the Redis replication link starts", this::replicaConnected);
            launch(
                    "sentinel",
                    tlsConfig(sentinelPort)
                            + """
                    user default off
                    user cache-discovery on >test-only-sentinel-password &+switch-master +ping +sentinel|get-master-addr-by-name +subscribe +client|setinfo
                    user fixture-controller on >test-only-controller-password &* +@all
                    sentinel monitor clever-fixture 127.0.0.1 %d 1
                    sentinel auth-user clever-fixture replication
                    sentinel auth-pass clever-fixture test-only-replication-password
                    sentinel down-after-milliseconds clever-fixture 1000
                    sentinel failover-timeout clever-fixture 5000
                    """
                                    .formatted(primaryPort),
                    true);
        }

        LlmRedisReplyStore cache(String sentinelPassword) {
            return LlmRedisReplyStore.openSentinel(
                    "rediss://localhost:" + sentinelPort,
                    MASTER,
                    NS,
                    CACHE_USER,
                    CACHE_PASSWORD,
                    DISCOVERY_USER,
                    sentinelPassword,
                    tls);
        }

        Jedis controller() {
            return connection(sentinelPort, "fixture-controller", "test-only-controller-password");
        }

        Jedis replica() {
            return connection(replicaPort, CACHE_USER, CACHE_PASSWORD);
        }

        private Jedis connection(int port, String user, String password) {
            return new Jedis(
                    new HostAndPort("localhost", port),
                    DefaultJedisClientConfig.builder()
                            .serverDefaultProtocol()
                            .connectionTimeoutMillis(200)
                            .socketTimeoutMillis(200)
                            .sslOptions(tls)
                            .user(user)
                            .password(password)
                            .build());
        }

        boolean replicaHas(byte[] expected) {
            try (var replica = replica()) {
                return java.util.Arrays.equals(
                        expected,
                        replica.getrange((WIRE_PREFIX + KEY.digest()).getBytes(StandardCharsets.US_ASCII), 0, 128));
            }
        }

        boolean replicaConnected() {
            try (var replica = replica()) {
                var role = replica.role();
                return "slave".equals(role.getFirst()) && "connected".equals(role.get(3));
            }
        }

        boolean readyReplica() {
            try (var controller = controller()) {
                return controller.sentinelReplicas(MASTER).stream()
                        .anyMatch(replica -> Integer.toString(replicaPort).equals(replica.get("port"))
                                && "ok".equals(replica.get("master-link-status"))
                                && "slave".equals(replica.get("flags")));
            }
        }

        boolean replicaPromoted() {
            try (var controller = controller();
                    var replica = replica()) {
                var master = controller.sentinelGetMasterAddrByName(MASTER);
                return master != null
                        && master.size() == 2
                        && Integer.toString(replicaPort).equals(master.get(1))
                        && "master".equals(replica.role().getFirst());
            }
        }

        @Override
        public void close() throws Exception {
            for (var process : processes.reversed()) process.destroy();
            for (var process : processes.reversed()) {
                if (!process.waitFor(3, TimeUnit.SECONDS)) {
                    process.destroyForcibly();
                    if (!process.waitFor(3, TimeUnit.SECONDS)) throw new IOException("Redis fixture did not stop");
                }
            }
        }
    }
}
