package icu.funkye.clever.upstream;

import com.sun.net.httpserver.HttpServer;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.impl.BasicEntityDetails;
import org.apache.hc.core5.http.message.BasicHttpResponse;
import org.junit.jupiter.api.Test;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApacheBufferedResponseTest implements FutureCallback<byte[]> {
    private byte[] received;

    @Test
    void preservesSliceBoundariesAndOwnsTheCompletedBody() throws Exception {
        var consumer = start(5, 5);
        var input = ByteBuffer.allocateDirect(6)
                .put(new byte[] {0, 1, 2, 3, 4, 0})
                .position(1)
                .limit(5);
        var tail = ByteBuffer.wrap(new byte[] {0, 5, 0}, 1, 1).slice().asReadOnlyBuffer();
        consumer.consume(input);
        consumer.consume(tail);
        assertThat(input.hasRemaining()).isFalse();
        assertThat(tail.hasRemaining()).isFalse();
        input.put(1, (byte) 99);
        consumer.streamEnd(List.of());
        consumer.releaseResources();
        assertThat(received).containsExactly(1, 2, 3, 4, 5);
    }

    @Test
    void usesTheActualBytesWhenTheLengthIsUnknownOrOverstated() throws Exception {
        for (int declared : new int[] {-1, 8}) {
            var consumer = start(16, declared);
            consumer.consume(ByteBuffer.wrap(new byte[] {1, 2, 3}));
            consumer.streamEnd(List.of());
            assertThat(received).containsExactly(1, 2, 3);
        }
    }

    @Test
    void limitsActualBytesBeforeConsumingOverflowEvenWhenTheDeclaredLengthIsZero() throws Exception {
        assertThatThrownBy(() -> start(5, Long.MAX_VALUE))
                .isInstanceOf(IOException.class)
                .matches(ApacheBufferedResponse::isLimitFailure);
        var consumer = start(5, 0);
        var credits = new ArrayList<Integer>();
        consumer.updateCapacity(credits::add);
        consumer.consume(ByteBuffer.wrap(new byte[] {1, 2, 3}));
        consumer.consume(ByteBuffer.wrap(new byte[] {4, 5}));
        consumer.updateCapacity(credits::add);
        assertThat(credits).containsExactly(6, 1);
        var overflow = ByteBuffer.allocateDirect(1);
        assertThatThrownBy(() -> consumer.consume(overflow))
                .isInstanceOf(IOException.class)
                .matches(ApacheBufferedResponse::isLimitFailure);
        assertThat(overflow.position()).isZero();
        assertThat(received).isNull();
    }

    @Test
    void releaseDiscardsLateDataWithoutRenewingCapacityOrPublishingAPartialResult() throws Exception {
        var consumer = start(8192, -1);
        consumer.consume(ByteBuffer.wrap(new byte[] {1, 2}));
        consumer.releaseResources();
        var late = ByteBuffer.allocateDirect(512);
        var credits = new ArrayList<Integer>();
        consumer.consume(late);
        consumer.updateCapacity(credits::add);
        consumer.streamEnd(List.of());
        assertThat(late.hasRemaining()).isFalse();
        assertThat(credits).isEmpty();
        assertThat(received).isNull();
    }

    @Test
    void deliversLargeFixedAndChunkedBodiesThroughTheSameTransport() throws Exception {
        var expected = new byte[16387];
        new Random(7).nextBytes(expected);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean chunked = exchange.getRequestURI().getPath().equals("/chunked");
                exchange.sendResponseHeaders(200, chunked ? 0 : expected.length);
                exchange.getResponseBody().write(expected);
            }
        });
        server.start();
        var timeout = Duration.ofSeconds(3);
        try (var client = new ApacheAsyncHttpTransport(1, timeout, SSLContext.getDefault(), null, false)) {
            for (var path : List.of("fixed", "chunked")) {
                var request = HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + server.getAddress().getPort() + "/" + path))
                        .build();
                var result = client.send(request, new byte[0], timeout, expected.length, () -> {}, () -> {});
                assertThat(result.body()).isEqualTo(expected);
            }
        } finally {
            server.stop(0);
        }
    }

    private ApacheBufferedResponse<byte[]> start(int limit, long length) throws IOException {
        received = null;
        var consumer = new ApacheBufferedResponse<byte[]>(limit, (status, headers, body) -> body);
        consumer.consumeResponse(
                new BasicHttpResponse(200), new BasicEntityDetails(length, ContentType.APPLICATION_JSON), null, this);
        return consumer;
    }

    @Override
    public void completed(byte[] body) {
        received = body;
    }

    @Override
    public void failed(Exception failure) {
        throw new AssertionError(failure);
    }

    @Override
    public void cancelled() {
        throw new AssertionError("unexpected cancellation");
    }
}
