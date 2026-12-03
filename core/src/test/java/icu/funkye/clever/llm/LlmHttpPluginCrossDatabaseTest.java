package icu.funkye.clever.llm;

import icu.funkye.clever.config.CleverConfig;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Exercises the production snapshot and HTTP hooks against disposable real databases. */
class LlmHttpPluginCrossDatabaseTest {
    @Test
    void postgres() throws Exception {
        verify("POSTGRES", "postgresql");
    }

    @Test
    void mysql() throws Exception {
        verify("MYSQL", "mysql");
    }

    private static void verify(String engine, String dialect) throws Exception {
        assumeTrue("true".equals(System.getenv("CLEVER_SNAPSHOT_ISOLATED_DB")));
        String prefix = "CLEVER_TEST_" + engine + "_";
        String url = System.getenv(prefix + "URL");
        assumeTrue(url != null && !url.isBlank());
        URI target = URI.create(url.substring("jdbc:".length()));
        int port = target.getPort() >= 0 ? target.getPort() : ("postgresql".equals(dialect) ? 5432 : 3306);
        try (var proxy = new DatabaseProxy(target.getHost(), port)) {
            String proxied = "jdbc:" + target.getScheme() + "://127.0.0.1:" + proxy.port() + target.getRawPath()
                    + (target.getRawQuery() == null ? "" : "?" + target.getRawQuery());
            var config = config(proxied, System.getenv(prefix + "USER"), System.getenv(prefix + "PASSWORD"), dialect);
            LlmDatabaseOutageHttpTest.verifyPluginOutage(config, () -> {}, proxy::disconnect, proxy::reconnect);
        }
    }

    private static CleverConfig config(String url, String user, String password, String dialect) throws Exception {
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
                case "databaseMaxPoolSize" -> 4;
                default -> components[i].getAccessor().invoke(defaults);
            };
        }
        return CleverConfig.class.getDeclaredConstructor(types).newInstance(values);
    }

    /** A reversible network partition terminates existing connections and rejects new ones. */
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
                outgoing.connect(new InetSocketAddress(host, targetPort), 2_000);
                sockets.add(outgoing);
                if (!connected.get()) return;
                Thread reverse = Thread.ofVirtual().start(() -> copy(outgoing, incoming));
                copy(incoming, outgoing);
                closeSocket(outgoing);
                reverse.join(2_000);
                sockets.remove(outgoing);
            } catch (IOException ignored) {
                // Network partition is the expected event under test.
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
            acceptor.join(2_000);
            if (acceptor.isAlive()) throw new IllegalStateException("Database proxy did not stop");
        }
    }
}
