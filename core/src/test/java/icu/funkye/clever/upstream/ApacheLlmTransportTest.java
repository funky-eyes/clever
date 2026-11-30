package icu.funkye.clever.upstream;

import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class ApacheLlmTransportTest {
    @Test
    void cancelsStalledStreamOnReusedHttp1Connection() throws Exception {
        var timeout = Duration.ofSeconds(10);
        var disconnected = new CompletableFuture<Boolean>();
        try (var fixtures = Executors.newVirtualThreadPerTaskExecutor();
                var listener = new ServerSocket();
                var transport = new ApacheLlmTransport(1, timeout)) {
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
            fixtures.submit(() -> {
                try {
                    while (!listener.isClosed()) {
                        var provider = listener.accept();
                        fixtures.submit(() -> serveProvider(provider, disconnected));
                    }
                } catch (IOException failure) {
                    if (!listener.isClosed()) disconnected.completeExceptionally(failure);
                }
            });
            var request = new ApacheLlmTransport.Request(
                    URI.create("http://127.0.0.1:" + listener.getLocalPort() + "/v1/chat/completions"),
                    Map.of(),
                    new byte[0]);
            assertThat(transport
                            .send(request, timeout, 16, RequestAbortSignal.NONE)
                            .body())
                    .isEqualTo("{}".getBytes(StandardCharsets.US_ASCII));

            // The buffered completion can become visible before its lease returns to the pool.
            long deadline = System.nanoTime() + timeout.toNanos();
            while (System.nanoTime() < deadline) {
                var stream = new ApacheLlmTransport.Stream();
                transport.open(request, timeout, stream);
                var headers = stream.headers(deadline);
                assertThat(headers.statusCode()).isEqualTo(200);
                if (headers.headers().firstValue("X-Fixture-Reused").isPresent()) {
                    assertThat(stream.read(deadline).get()).isEqualTo((byte) 'x');
                    stream.cancel();
                    assertThat(disconnected.get(4, TimeUnit.SECONDS)).isTrue();
                    return;
                }
                assertThat(stream.read(deadline).remaining()).isEqualTo(2);
            }
            throw new AssertionError("Provider did not observe a reused connection");
        }
    }

    private static void serveProvider(Socket provider, CompletableFuture<Boolean> disconnected) {
        try (provider) {
            provider.setSoTimeout(5000);
            var input = new BufferedReader(new InputStreamReader(provider.getInputStream(), StandardCharsets.US_ASCII));
            var output = provider.getOutputStream();
            readRequest(input);
            output.write(("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n" + "Content-Type: application/json\r\n\r\n{}")
                    .getBytes(StandardCharsets.US_ASCII));
            output.flush();
            if (!readRequest(input)) return;

            output.write(("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nX-Fixture-Reused: true\r\n"
                            + "Content-Type: text/event-stream\r\n\r\n3\r\nx\n\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            output.flush();
            provider.setSoTimeout(3000);
            try {
                disconnected.complete(input.read() == -1);
            } catch (SocketException reset) {
                disconnected.complete(true);
            }
        } catch (IOException failure) {
            disconnected.completeExceptionally(failure);
        }
    }

    private static boolean readRequest(BufferedReader input) throws IOException {
        var request = input.readLine();
        if (request == null) return false;
        assertThat(request).startsWith("POST /v1/chat/completions HTTP/1.1");
        for (String header; (header = input.readLine()) != null; ) {
            if (header.isEmpty()) return true;
        }
        throw new IOException("Incomplete fixture request");
    }
}
