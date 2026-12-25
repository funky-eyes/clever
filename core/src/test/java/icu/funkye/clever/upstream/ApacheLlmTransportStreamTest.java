package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheLlmTransportStreamTest {
    private static final Duration LIMIT = Duration.ofSeconds(5);

    @Test
    void batchesDeliveriesInOrderAndReturnsCapacityOnlyAfterDrain() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        var credits = new ArrayList<Integer>();
        stream.updateCapacity(credits::add);
        assertThat(credits).hasSize(1);
        int initialCredit = credits.getFirst();
        assertThat(initialCredit).isPositive();
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();

        stream.consume(bytes("abcd"));
        stream.updateCapacity(credits::add);
        stream.consume(bytes("e"));
        stream.consume(bytes("f"));
        assertThat(credits).containsExactly(initialCredit);

        var first = stream.read(deadline);
        assertThat(first).isEqualTo(bytes("abcdef"));
        assertThat(credits).containsExactly(initialCredit, initialCredit);

        stream.consume(bytes("gh"));
        assertThat(stream.read(deadline)).isEqualTo(bytes("gh"));
        assertThat(first).isEqualTo(bytes("abcdef"));
        assertThat(credits).containsExactly(initialCredit, initialCredit);
    }

    @Test
    void rejectsDeliveryBeyondTheCombinedBatchLimitBeforeConsumingIt() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        byte[] chunk = new byte[ApacheLlmTransport.MAX_BATCH_BYTES / 2];
        chunk[0] = 42;
        stream.consume(ByteBuffer.wrap(chunk));
        stream.consume(ByteBuffer.wrap(chunk));

        var overflow = bytes("x");
        assertThatThrownBy(() -> stream.consume(overflow))
                .isInstanceOf(IOException.class)
                .hasMessage("Provider stream delivery exceeded limit");
        assertThat(overflow.position()).isZero();

        var batch = stream.read(System.nanoTime() + Duration.ofSeconds(2).toNanos());
        assertThat(batch.remaining()).isEqualTo(ApacheLlmTransport.MAX_BATCH_BYTES);
        assertThat(batch.get(0)).isEqualTo((byte) 42);
        assertThat(batch.get(chunk.length)).isEqualTo((byte) 42);
    }

    @Test
    void cancellationDropsBufferedAndLateBytesWithoutRenewingCapacity() throws Exception {
        var stream = new ApacheLlmTransport.Stream();
        var credits = new ArrayList<Integer>();
        stream.consume(bytes("buffered"));
        stream.updateCapacity(credits::add);

        stream.cancel();
        var late = bytes("late");
        stream.consume(late);
        stream.updateCapacity(credits::add);

        assertThat(late.hasRemaining()).isFalse();
        assertThat(credits).isEmpty();
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        assertThatThrownBy(() -> stream.readOrEnd(deadline))
                .isInstanceOf(IOException.class)
                .hasMessage("Provider stream closed before its terminal event");
    }

    @Test
    void missingTargetFailsHeadersAndReadersBeforeTheirDeadline() throws Exception {
        try (var transport = new ApacheLlmTransport(1, LIMIT)) {
            var stream = new ApacheLlmTransport.Stream();
            // Apache can complete the exchange with a routing error before open attaches its future.
            var request = new ApacheLlmTransport.Request(URI.create("/missing-host"), Map.of(), new byte[0]);
            transport.open(request, LIMIT, stream);
            long deadline = System.nanoTime() + LIMIT.toNanos();
            assertThatThrownBy(() -> stream.headers(deadline))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Provider request failed");
            assertThatThrownBy(() -> stream.readOrEnd(deadline))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Provider request failed");
        }
    }

    @Test
    void drainsTheWholeResponseWhenOpenReturnsBeforeDelivery() throws Exception {
        byte[] body = "data: first\n\ndata: second\n\n".getBytes(StandardCharsets.UTF_8);
        var release = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            try (exchange) {
                if (!release.await(LIMIT.toMillis(), TimeUnit.MILLISECONDS)) return;
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, LIMIT)) {
            var stream = new ApacheLlmTransport.Stream();
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/chat");
            transport.open(new ApacheLlmTransport.Request(uri, Map.of(), new byte[0]), LIMIT, stream);
            release.countDown();
            long deadline = System.nanoTime() + LIMIT.toNanos();
            assertThat(stream.headers(deadline).statusCode()).isEqualTo(200);
            var received = new ByteArrayOutputStream();
            for (ByteBuffer batch; (batch = stream.readOrEnd(deadline)) != null; ) {
                byte[] fragment = new byte[batch.remaining()];
                batch.get(fragment);
                received.writeBytes(fragment);
            }
            assertThat(received.toByteArray()).isEqualTo(body);
        } finally {
            release.countDown();
            server.stop(0);
        }
    }

    @Test
    void cancelWhileCopyingHeadersNeverReachesTheUpstreamAndKeepsTheTransportUsable() throws Exception {
        var cancelCalls = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cancel", exchange -> {
            try (exchange) {
                cancelCalls.incrementAndGet();
                exchange.sendResponseHeaders(200, -1);
            }
        });
        server.createContext("/healthy", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        try (var transport = new ApacheLlmTransport(1, LIMIT)) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var stream = new ApacheLlmTransport.Stream();
            var headers = new LinkedHashMap<String, String>() {
                @Override
                public void forEach(BiConsumer<? super String, ? super String> action) {
                    super.forEach(action);
                    // open has checked closed(), but its exchange future is not yet attached.
                    stream.cancel();
                }
            };
            headers.put("X-Probe", "one");
            transport.open(
                    new ApacheLlmTransport.Request(URI.create(base + "/cancel"), headers, new byte[0]), LIMIT, stream);
            long deadline = System.nanoTime() + LIMIT.toNanos();
            assertThatThrownBy(() -> stream.headers(deadline))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Provider request cancelled");
            assertThatThrownBy(() -> stream.readOrEnd(deadline))
                    .isInstanceOf(IOException.class)
                    .hasMessage("Provider stream closed before its terminal event");
            var healthy = new ApacheLlmTransport.Stream();
            transport.open(
                    new ApacheLlmTransport.Request(URI.create(base + "/healthy"), Map.of(), new byte[0]),
                    LIMIT,
                    healthy);
            long healthyDeadline = System.nanoTime() + LIMIT.toNanos();
            assertThat(healthy.headers(healthyDeadline).statusCode()).isEqualTo(204);
            assertThat(healthy.readOrEnd(healthyDeadline)).isNull();
            assertThat(cancelCalls).hasValue(0);
        } finally {
            server.stop(0);
        }
    }

    private static ByteBuffer bytes(String value) {
        return StandardCharsets.UTF_8.encode(value);
    }
}
