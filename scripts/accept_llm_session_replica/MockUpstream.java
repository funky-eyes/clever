import com.sun.net.httpserver.HttpServer;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * JDK-only synthetic OpenAI-compatible upstream for the issue #436 acceptance.
 *
 * <p>Answers POST /v1/chat/completions with a fixed completion and fixed usage, and counts every
 * request with a single atomic counter exposed only through {@code /control/status}. There is no
 * shared count file, so the count can never be read out of order. A deterministic hold gate lets the
 * driver freeze the next N responses so it can mutate authoritative state (log in a new admin
 * session, or revoke the delegated token) *while a request is in flight at the upstream*:
 *
 * <pre>
 *   GET /control/reset            -> hits=0, gate open
 *   GET /control/hold?n=1         -> the next n chat requests block before responding
 *   GET /control/release          -> release every blocked request and keep the gate open
 *   GET /control/status           -> {"hits":H,"held":B,"holding":bool}
 * </pre>
 *
 * The counter is incremented at the entry of the handler (after the optional hold) so a hit means the
 * request actually reached the upstream. It prints {@code READY <port>} and {@code HIT <n>}.
 */
public final class MockUpstream {
    private static final String COMPLETION =
            "{\"id\":\"chatcmpl-mock\",\"object\":\"chat.completion\",\"created\":1,\"model\":\"vendor-native\","
            + "\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\",\"content\":\"ok\"},\"finish_reason\":\"stop\"}],"
            + "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}";

    private final AtomicLong hits = new AtomicLong();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition opened = lock.newCondition();
    private int holdRemaining = 0;
    private boolean gateOpen = true;
    private int held = 0;

    private void arm(int n) {
        lock.lock();
        try {
            holdRemaining = Math.max(0, n);
            gateOpen = false;
            held = 0;
        } finally {
            lock.unlock();
        }
    }

    private void release() {
        lock.lock();
        try {
            gateOpen = true;
            opened.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void reset() {
        lock.lock();
        try {
            hits.set(0);
            holdRemaining = 0;
            gateOpen = true;
            held = 0;
            opened.signalAll();
        } finally {
            lock.unlock();
        }
    }

    private void awaitIfHeld() throws InterruptedException {
        lock.lock();
        try {
            if (holdRemaining > 0 && !gateOpen) {
                holdRemaining--;
                held++;
                while (!gateOpen) opened.await();
            }
        } finally {
            lock.unlock();
        }
    }

    public static void main(String[] args) throws Exception {
        var app = new MockUpstream();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                app.awaitIfHeld();
                long n = app.hits.incrementAndGet();
                System.out.println("HIT " + n);
                byte[] body = COMPLETION.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(body);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.createContext("/control/reset", exchange -> control(exchange, "reset", app));
        server.createContext("/control/hold", exchange -> {
            String q = exchange.getRequestURI().getQuery();
            int n = 1;
            if (q != null && q.startsWith("n=")) n = Integer.parseInt(q.substring(2));
            app.arm(n);
            control(exchange, "hold " + n, app);
        });
        server.createContext("/control/release", exchange -> {
            app.release();
            control(exchange, "release", app);
        });
        server.createContext("/control/status", exchange -> control(exchange, "status", app));
        server.setExecutor(Executors.newFixedThreadPool(32));
        server.start();
        System.out.println("READY " + server.getAddress().getPort());
        System.out.flush();
        Thread.currentThread().join();
    }

    private static void control(com.sun.net.httpserver.HttpExchange exchange, String action, MockUpstream app)
            throws java.io.IOException {
        try (exchange) {
            exchange.getRequestBody().readAllBytes();
            if (action.equals("reset")) app.reset();
            String json;
            app.lock.lock();
            try {
                json = "{\"action\":\"" + action + "\",\"hits\":" + app.hits.get() + ",\"held\":" + app.held
                        + ",\"holding\":" + (app.holdRemaining > 0 || !app.gateOpen) + "}";
            } finally {
                app.lock.unlock();
            }
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }
}
