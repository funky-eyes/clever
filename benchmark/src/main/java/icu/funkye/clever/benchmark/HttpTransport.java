package icu.funkye.clever.benchmark;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpVersion;
import reactor.core.publisher.Mono;
import reactor.netty.http.Http3SslContextSpec;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import reactor.netty.resources.LoopResources;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class HttpTransport implements AutoCloseable {
    private static final int RESPONSE_LIMIT = 1_048_576;

    enum Protocol {
        H1("h1", "http", HttpProtocol.HTTP11),
        H2("h2", "http", HttpProtocol.H2C),
        H3("h3", "https", HttpProtocol.HTTP3);

        final String flag;
        final String scheme;
        final HttpProtocol reactor;

        Protocol(String flag, String scheme, HttpProtocol reactor) {
            this.flag = flag;
            this.scheme = scheme;
            this.reactor = reactor;
        }

        static Protocol parse(String value) {
            for (var protocol : values()) {
                if (protocol.flag.equals(value)) return protocol;
            }
            throw new IllegalArgumentException("--protocol must be h1, h2, or h3");
        }

        static Protocol received(HttpVersion version) {
            return switch (version.majorVersion()) {
                case 1 -> HttpVersion.HTTP_1_1.equals(version) ? H1 : null;
                case 2 -> H2;
                case 3 -> H3;
                default -> null;
            };
        }
    }

    record Reply(Protocol protocol, int status, List<String> contentTypes, byte[] body) {}

    private final String endpoint;
    private final int timeoutSeconds;
    private final ConnectionProvider[] pools;
    private final HttpClient[] clients;
    private final LoopResources loops;

    HttpTransport(Protocol protocol, URI endpoint, Path caFile, int timeoutSeconds, int workers) {
        this.endpoint = endpoint.toASCIIString();
        this.timeoutSeconds = timeoutSeconds;
        loops = LoopResources.create(
                "clever-benchmark",
                Math.min(workers, Math.min(4, Runtime.getRuntime().availableProcessors())),
                true);
        pools = new ConnectionProvider[workers];
        clients = new HttpClient[workers];

        try {
            var tls = protocol == Protocol.H3
                    ? Http3SslContextSpec.forClient().configure(builder -> builder.trustManager(caFile.toFile())
                            .endpointIdentificationAlgorithm("HTTPS"))
                    : null;
            for (int worker = 0; worker < workers; worker++) {
                // One pool per worker, including one distinct parent connection for H2 and H3.
                var pool = ConnectionProvider.builder("benchmark-worker-" + worker)
                        .maxConnections(1)
                        .pendingAcquireMaxCount(1)
                        .pendingAcquireTimeout(Duration.ofSeconds(timeoutSeconds))
                        .build();
                pools[worker] = pool;
                var client = HttpClient.create(pool)
                        .protocol(protocol.reactor)
                        .disableRetry(true)
                        .followRedirect(false)
                        .runOn(loops, false)
                        .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, timeoutSeconds * 1_000);
                if (tls != null) {
                    client = client.secure(spec -> spec.sslContext(tls))
                            .http3Settings(settings -> settings.idleTimeout(Duration.ofSeconds(60))
                                    .maxData(4L * RESPONSE_LIMIT)
                                    .maxStreamDataBidirectionalLocal(RESPONSE_LIMIT));
                }
                clients[worker] = client;
            }
        } catch (RuntimeException | LinkageError failure) {
            try {
                close();
            } catch (RuntimeException suppressed) {
                failure.addSuppressed(suppressed);
            }
            throw failure;
        }
    }

    static String clientVersion() {
        return HttpClient.class.getPackage().getImplementationVersion();
    }

    Reply post(int worker, Map<String, String> headers, byte[] body)
            throws ExecutionException, InterruptedException, TimeoutException {
        var future = clients[worker]
                .headers(fields -> {
                    headers.forEach(fields::set);
                    fields.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                    fields.setInt(HttpHeaderNames.CONTENT_LENGTH, body.length);
                })
                .post()
                .uri(endpoint)
                .send(Mono.fromSupplier(() -> Unpooled.wrappedBuffer(body)))
                .response((response, content) -> {
                    var bytes = new ByteArrayOutputStream();
                    return content.doOnNext(chunk -> append(bytes, chunk))
                            .then(Mono.fromSupplier(() -> new Reply(
                                    Protocol.received(response.version()),
                                    response.status().code(),
                                    response.responseHeaders().getAll(HttpHeaderNames.CONTENT_TYPE),
                                    bytes.toByteArray())));
                })
                .single()
                .toFuture();
        try {
            return future.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException | TimeoutException failure) {
            future.cancel(true);
            throw failure;
        }
    }

    private static void append(ByteArrayOutputStream body, ByteBuf chunk) {
        int bytes = chunk.readableBytes();
        if (bytes > RESPONSE_LIMIT - body.size()) {
            throw new IllegalStateException("Response exceeds the benchmark body limit");
        }
        try {
            chunk.getBytes(chunk.readerIndex(), body, bytes);
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
    }

    @Override
    public void close() {
        try {
            Mono.when(Arrays.stream(pools)
                            .filter(pool -> pool != null)
                            .map(ConnectionProvider::disposeLater)
                            .toList())
                    .block(Duration.ofSeconds(5));
        } finally {
            loops.disposeLater(Duration.ZERO, Duration.ofSeconds(5)).block(Duration.ofSeconds(6));
        }
    }
}
