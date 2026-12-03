package icu.funkye.clever;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/** A reversible network partition terminates existing connections and rejects new ones. */
final class SnapshotDatabaseProxy implements AutoCloseable {
    private final ServerSocket listener = new ServerSocket();
    private final String host;
    private final int targetPort;
    private final AtomicBoolean connected = new AtomicBoolean(true);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final Thread acceptor;

    SnapshotDatabaseProxy(String host, int targetPort) throws IOException {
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
        sockets.forEach(SnapshotDatabaseProxy::closeSocket);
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
