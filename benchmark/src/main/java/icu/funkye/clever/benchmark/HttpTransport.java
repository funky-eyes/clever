package icu.funkye.clever.benchmark;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.message.BasicHttpRequest;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.nio.entity.AsyncEntityProducers;
import org.apache.hc.core5.http.nio.support.BasicRequestProducer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;
import org.apache.hc.core5.util.VersionInfo;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

final class HttpTransport implements AutoCloseable {
    static final int RESPONSE_LIMIT = 1_048_576;

    enum Protocol {
        H1("h1", "http"),
        H2("h2", "http"),
        H3("h3", "https");

        final String flag;
        final String scheme;

        Protocol(String flag, String scheme) {
            this.flag = flag;
            this.scheme = scheme;
        }

        static Protocol parse(String value) {
            for (var protocol : values()) {
                if (protocol.flag.equals(value)) return protocol;
            }
            throw new IllegalArgumentException("--protocol must be h1, h2, or h3");
        }
    }

    record Reply(Protocol protocol, int status, List<String> contentTypes, byte[] body) {}

    private final URI endpoint;
    private final int timeoutSeconds;
    private final CloseableHttpAsyncClient apache;
    private final Http3BenchmarkClient quic;

    HttpTransport(Protocol protocol, URI endpoint, Path caFile, int timeoutSeconds, int workers) throws Exception {
        this.endpoint = endpoint;
        this.timeoutSeconds = timeoutSeconds;
        int ioThreads = Math.min(workers, Math.min(4, Runtime.getRuntime().availableProcessors()));
        if (protocol == Protocol.H3) {
            quic = new Http3BenchmarkClient(endpoint, caFile, timeoutSeconds, workers, ioThreads);
            apache = null;
        } else {
            quic = null;
            var tls = TlsConfig.custom()
                    .setVersionPolicy(
                            protocol == Protocol.H2 ? HttpVersionPolicy.FORCE_HTTP_2 : HttpVersionPolicy.FORCE_HTTP_1)
                    .build();
            var pool = PoolingAsyncClientConnectionManagerBuilder.create()
                    .setMaxConnTotal(workers)
                    .setMaxConnPerRoute(workers)
                    .setDefaultTlsConfig(tls)
                    .build();
            var timeout = Timeout.ofSeconds(timeoutSeconds);
            apache = HttpAsyncClients.custom()
                    .setConnectionManager(pool)
                    .setIOReactorConfig(
                            IOReactorConfig.custom().setIoThreadCount(ioThreads).build())
                    .setDefaultRequestConfig(RequestConfig.custom()
                            .setConnectionRequestTimeout(timeout)
                            .setResponseTimeout(timeout)
                            .setAuthenticationEnabled(false)
                            .setHardCancellationEnabled(true)
                            .build())
                    .disableAutomaticRetries()
                    .disableRedirectHandling()
                    .disableCookieManagement()
                    .disableContentCompression()
                    .build();
            apache.start();
        }
    }

    static String clientName(Protocol protocol) {
        return protocol == Protocol.H3 ? "netty-quic" : "apache-httpclient-async";
    }

    static String clientVersion(Protocol protocol) {
        if (protocol == Protocol.H3) {
            var version = io.netty.util.Version.identify().get("netty-codec-http3");
            return version == null ? null : version.artifactVersion();
        }
        var version = VersionInfo.loadVersionInfo("org.apache.hc.client5", HttpTransport.class.getClassLoader());
        return version == null ? null : version.getRelease();
    }

    Reply post(int worker, Map<String, String> headers, byte[] body)
            throws ExecutionException, InterruptedException, TimeoutException {
        if (quic != null) return quic.post(worker, headers, body);
        var request = new BasicHttpRequest("POST", endpoint);
        headers.forEach(request::setHeader);
        request.setHeader("content-type", "application/json");
        var context = HttpClientContext.create();
        // The pool binds each worker to its own connection, including cleartext HTTP/2.
        context.setUserToken(worker);
        var pending = apache.execute(
                new BasicRequestProducer(request, AsyncEntityProducers.create(body, ContentType.APPLICATION_JSON)),
                new BoundedResponse(),
                context,
                null);
        try {
            return pending.get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (InterruptedException | TimeoutException failure) {
            pending.cancel(true);
            throw failure;
        }
    }

    private static final class BoundedResponse implements AsyncResponseConsumer<Reply> {
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();
        private HttpResponse response;
        private FutureCallback<Reply> callback;

        @Override
        public void consumeResponse(
                HttpResponse response, EntityDetails entity, HttpContext context, FutureCallback<Reply> callback)
                throws IOException {
            this.response = response;
            this.callback = callback;
            if (entity == null) streamEnd(List.of());
            else if (entity.getContentLength() > RESPONSE_LIMIT) throw new IOException("Benchmark response too large");
        }

        @Override
        public void informationResponse(HttpResponse response, HttpContext context) {}

        @Override
        public void updateCapacity(CapacityChannel channel) throws IOException {
            channel.update(Math.min(8192, RESPONSE_LIMIT - body.size() + 1));
        }

        @Override
        public void consume(ByteBuffer data) throws IOException {
            if (data.remaining() > RESPONSE_LIMIT - body.size()) throw new IOException("Benchmark response too large");
            byte[] bytes = new byte[data.remaining()];
            data.get(bytes);
            body.writeBytes(bytes);
        }

        @Override
        public void streamEnd(List<? extends Header> trailers) {
            var version = response.getVersion();
            var protocol = version == null
                    ? null
                    : switch (version.getMajor()) {
                        case 1 -> version.getMinor() == 1 ? Protocol.H1 : null;
                        case 2 -> Protocol.H2;
                        default -> null;
                    };
            var contentTypes = Arrays.stream(response.getHeaders("content-type"))
                    .map(Header::getValue)
                    .toList();
            callback.completed(new Reply(protocol, response.getCode(), contentTypes, body.toByteArray()));
        }

        @Override
        public void failed(Exception failure) {
            if (callback != null) callback.failed(failure);
        }

        @Override
        public void releaseResources() {}
    }

    @Override
    public void close() {
        if (quic != null) quic.close();
        else apache.close(CloseMode.IMMEDIATE);
    }
}
