package icu.funkye.clever;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.IMetricsTracker;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.plugins.CleverPlugin;
import icu.funkye.clever.plugins.McpPreRequestContext;
import icu.funkye.clever.plugins.PluginDecision;
import icu.funkye.clever.plugins.PluginExecutionSettings;
import icu.funkye.clever.plugins.PluginHook;
import icu.funkye.clever.plugins.PluginPipeline;
import icu.funkye.clever.plugins.PluginRegistry;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.server.NettyHttp1TestServer;
import icu.funkye.clever.servers.ServerRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Requires dedicated disposable databases: the production snapshot scans all identities and policy. */
class McpNotificationPluginCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        verify("POSTGRES", "postgresql");
    }

    @Test
    void mysql() throws Exception {
        verify("MYSQL", "mysql");
    }

    private static void verify(String engine, String dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")), "dedicated database required");
        String prefix = "CLEVER_TEST_" + engine + "_";
        String originalUrl = System.getenv(prefix + "URL");
        assumeTrue(originalUrl != null && !originalUrl.isBlank(), "dedicated database URL required");
        URI target = URI.create(originalUrl.substring("jdbc:".length()));
        int port = target.getPort() >= 0 ? target.getPort() : (dialect.equals("mysql") ? 3306 : 5432);
        try (var proxy = new DatabaseProxy(target.getHost(), port)) {
            String rawUrl = "jdbc:" + target.getScheme() + "://127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            var driver = new ApplicationRoutesSnapshotTest.ProbeDriver(rawUrl);
            DriverManager.registerDriver(driver);
            try (var lifecycle = new ApplicationLifecycle()) {
                var config = config(
                        "jdbc:clever-probe:" + rawUrl,
                        dialect,
                        System.getenv(prefix + "USER"),
                        System.getenv(prefix + "PASSWORD"));
                var core = ApplicationComponents.openCore(lifecycle, config);
                var pool = icu.funkye.clever.persistence.jdbc.JdbcCompositeSnapshotStoreDomain.verify(core.stores())
                        .primary()
                        .unwrap(HikariDataSource.class);
                pool.setMetricsTrackerFactory((name, stats) -> new IMetricsTracker() {
                    @Override
                    public void recordConnectionAcquiredNanos(long elapsed) {
                        if (driver.measuring.get()
                                && !Thread.currentThread().getName().equals("clever-snapshot-refresh")
                                && !Thread.currentThread().getName().equals("clever-data-plane-audit")
                                && !Thread.currentThread().getName().equals("clever-llm-price-snapshot"))
                            driver.borrows.incrementAndGet();
                    }
                });
                var identity = ApplicationComponents.openIdentity(core, lifecycle);
                var user = identity.identities()
                        .createUser("notification-" + UUID.randomUUID(), null, null, "hash", true, List.of());
                long now = Instant.now().getEpochSecond();
                String credential = identity.sessions()
                        .issue(identity.jwt(), user.id(), null, user.version(), now, now + 3600)
                        .token();
                String serverId = UUID.randomUUID().toString();
                core.serverStore()
                        .create(new ServerRecord(
                                serverId,
                                serverId,
                                null,
                                null,
                                List.of(),
                                true,
                                Visibility.PUBLIC,
                                null,
                                null,
                                Set.of(),
                                Set.of(),
                                Set.of(),
                                now,
                                now,
                                1));
                var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
                var original = ApplicationComponents.openPlugins(core, gateway, lifecycle);
                var calls = new AtomicInteger();
                var plugin = new CleverPlugin() {
                    @Override
                    public String name() {
                        return "notification-cross-db";
                    }

                    @Override
                    public Set<PluginHook> hooks() {
                        return Set.of(PluginHook.MCP_PRE_REQUEST);
                    }

                    @Override
                    public PluginDecision onMcpPreRequest(McpPreRequestContext context) {
                        if (context.notification() && context.method().equals("notifications/progress"))
                            calls.incrementAndGet();
                        return PluginDecision.allow(null);
                    }
                };
                original.pluginRuntimeStore().setGloballyEnabled(true, "test");
                var registry = new PluginRegistry(true, List.of(plugin), original.pluginRuntimeStore());
                try (var pipeline = new PluginPipeline(
                        registry,
                        PluginExecutionSettings.fromSystem(),
                        original.toolPluginBindings(),
                        original.a2aPluginBindings())) {
                    var plugins = new ApplicationComponents.Plugins(
                            original.pluginRuntimeStore(),
                            registry,
                            original.toolPluginBindings(),
                            original.a2aPluginBindings(),
                            pipeline,
                            original.mcpAppsPolicy(),
                            original.appBridgeCleanup(),
                            original.appBridgeSessionService());
                    try (var netty = new NettyHttp1TestServer(ApplicationRoutesSnapshotTest.refreshProbeRoutes(
                                    core, identity, gateway, plugins, lifecycle)
                            .router())) {
                        ApplicationRoutesSnapshotTest.awaitRefreshes(driver, 4);
                        assertNotifications(netty, credential, serverId, driver);
                        assertThat(calls).hasValue(2);
                        proxy.disconnect();
                        try {
                            Thread.sleep(5500);
                            assertNotifications(netty, credential, serverId, driver);
                            assertThat(calls).hasValue(4);
                        } finally {
                            proxy.reconnect();
                        }
                        int refresh = driver.refreshCommits.get();
                        ApplicationRoutesSnapshotTest.awaitRefreshes(driver, refresh + 4);
                        original.pluginRuntimeStore().setGloballyEnabled(false, "test");
                        refresh = driver.refreshCommits.get();
                        ApplicationRoutesSnapshotTest.awaitRefreshes(driver, refresh + 4);
                        assertNotifications(netty, credential, serverId, driver);
                        assertThat(calls).hasValue(4);
                    }
                }
            } finally {
                driver.measuring.set(false);
                DriverManager.deregisterDriver(driver);
            }
        }
    }

    private static void assertNotifications(
            NettyHttp1TestServer netty,
            String credential,
            String serverId,
            ApplicationRoutesSnapshotTest.ProbeDriver driver)
            throws Exception {
        driver.executions.set(0);
        driver.borrows.set(0);
        driver.measuring.set(true);
        try {
            assertThat(ApplicationRoutesSnapshotTest.postNotification(netty, "/mcp", credential, null)
                            .statusCode())
                    .isEqualTo(202);
            assertThat(ApplicationRoutesSnapshotTest.postNotification(
                                    netty, "/servers/" + serverId + "/mcp", credential, "notifications/progress")
                            .statusCode())
                    .isEqualTo(202);
        } finally {
            driver.measuring.set(false);
        }
        assertThat(driver.executions).hasValue(0);
        assertThat(driver.borrows).hasValue(0);
    }

    private static CleverConfig config(String url, String dialect, String user, String password) throws Exception {
        var defaults = CleverConfig.fromSystem();
        var components = CleverConfig.class.getRecordComponents();
        Class<?>[] types = new Class<?>[components.length];
        Object[] values = new Object[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
            values[i] = switch (components[i].getName()) {
                case "databaseUrl" -> url;
                case "databaseDialect" -> dialect;
                case "databaseUser" -> user;
                case "databasePassword" -> password;
                case "databaseMaxPoolSize" -> 8;
                case "storageBackend" -> "jdbc";
                case "authRequired" -> true;
                case "jwtSecret" -> Optional.of("route-test-secret-at-least-32-characters");
                case "managementBootstrapToken",
                        "bootstrapAdminUsername",
                        "bootstrapAdminEmail",
                        "bootstrapAdminPassword" -> Optional.empty();
                case "oidcIssuer" -> Optional.of("https://oidc.example.invalid");
                case "oidcAudience" -> Optional.of("snapshot-route-test");
                case "oidcJwksUri", "exportSecret" -> Optional.empty();
                case "encryptionKey" ->
                    Optional.of(java.util.Base64.getEncoder().encodeToString(new byte[32]));
                case "oidcJitProvisioning" -> false;
                case "upstreamAllowedPrivateHosts" -> Set.of("127.0.0.1");
                case "upstreamAllowPrivateNetworks" -> true;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    /** A reversible network partition closes current connections and rejects new connections. */
    private static final class DatabaseProxy implements AutoCloseable {
        private final ServerSocket listener = new ServerSocket();
        private final String host;
        private final int targetPort;
        private final AtomicBoolean connected = new AtomicBoolean(true);
        private final AtomicBoolean closed = new AtomicBoolean();
        private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
        private final Thread acceptor;

        DatabaseProxy(String host, int targetPort) throws IOException {
            this.host = host;
            this.targetPort = targetPort;
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            acceptor = Thread.ofVirtual().start(this::accept);
        }

        int port() {
            return listener.getLocalPort();
        }

        void disconnect() {
            connected.set(false);
            sockets.forEach(DatabaseProxy::closeSocket);
        }

        void reconnect() {
            connected.set(true);
        }

        private void accept() {
            while (!closed.get()) {
                try {
                    Socket incoming = listener.accept();
                    if (!connected.get()) {
                        closeSocket(incoming);
                        continue;
                    }
                    sockets.add(incoming);
                    Thread.ofVirtual().start(() -> connect(incoming));
                } catch (IOException failure) {
                    if (!closed.get()) throw new IllegalStateException(failure);
                }
            }
        }

        private void connect(Socket incoming) {
            try (incoming;
                    Socket outgoing = new Socket()) {
                outgoing.connect(new InetSocketAddress(host, targetPort), 2000);
                sockets.add(outgoing);
                if (!connected.get()) return;
                Thread reverse = Thread.ofVirtual().start(() -> copy(outgoing, incoming));
                copy(incoming, outgoing);
                closeSocket(outgoing);
                reverse.join(2000);
                sockets.remove(outgoing);
            } catch (IOException ignored) {
                // A partition closes the connection under test.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                sockets.remove(incoming);
            }
        }

        private static void copy(Socket source, Socket target) {
            try {
                source.getInputStream().transferTo(target.getOutputStream());
            } catch (IOException ignored) {
                /* peer closed or partitioned */
            } finally {
                closeSocket(source);
                closeSocket(target);
            }
        }

        private static void closeSocket(Socket socket) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        @Override
        public void close() throws Exception {
            closed.set(true);
            disconnect();
            listener.close();
            acceptor.join(2000);
            if (acceptor.isAlive()) throw new IllegalStateException("Database proxy did not stop");
        }
    }
}
