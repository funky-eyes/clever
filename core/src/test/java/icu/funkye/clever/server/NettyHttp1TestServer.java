package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Test-only real TCP listener with the same HTTP/1 codec, aggregation,
 * request adapter, security guard and dispatcher used by HttpTcpServer.
 * No hand-written HTTP handler substitutes for Netty's dispatch pipeline.
 */
public final class NettyHttp1TestServer implements AutoCloseable {
    private final NioEventLoopGroup boss = new NioEventLoopGroup(1);
    private final NioEventLoopGroup workers = new NioEventLoopGroup(1);
    private final BusinessExecutor business = new BusinessExecutor();
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private final Channel listener;
    private final URI baseUri;

    public NettyHttp1TestServer(Router router) throws Exception {
        CleverConfig config = CleverConfig.fromSystem();
        HttpSecurityGuard security = new HttpSecurityGuard(config);
        PlatformRuntimeMetrics metrics = PlatformRuntimeMetrics.disabled();
        try {
            listener = new ServerBootstrap()
                    .group(boss, workers)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel channel) {
                            channel.pipeline()
                                    .addLast("channel-metrics", new NettyChannelMetricsHandler(metrics, "tcp"));
                            channel.pipeline().addLast("http1-codec", new HttpServerCodec());
                            channel.pipeline()
                                    .addLast("http1-aggregate", new HttpObjectAggregator(config.maxRequestBytes()));
                            channel.pipeline()
                                    .addLast("dispatch", new HttpRequestDispatcher(business, security, router, "http"));
                        }
                    })
                    .bind(new InetSocketAddress("127.0.0.1", 0))
                    .sync()
                    .channel();
        } catch (Exception failure) {
            client.close();
            business.close();
            workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            throw failure;
        }
        InetSocketAddress address = (InetSocketAddress) listener.localAddress();
        baseUri = URI.create("http://127.0.0.1:" + address.getPort());
    }

    public HttpResponse<String> get(String path, String bearer) throws Exception {
        return get(path, bearer, Map.of());
    }

    public HttpResponse<String> get(String path, String bearer, Map<String, List<String>> additionalHeaders)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(15))
                .GET();
        if (bearer != null) request.header("authorization", "Bearer " + bearer);
        additionalHeaders.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<String> post(String path, String bearer, String json) throws Exception {
        return post(path, bearer, json, Map.of());
    }

    public HttpResponse<String> put(String path, String bearer, String json) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(15))
                .header("content-type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (bearer != null) request.header("authorization", "Bearer " + bearer);
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** Sends real HTTP/1 requests, preserving repeated header values. */
    public HttpResponse<String> post(
            String path, String bearer, String json, Map<String, List<String>> additionalHeaders) throws Exception {
        return post(path, bearer, json, additionalHeaders, Duration.ofSeconds(15));
    }

    public HttpResponse<String> post(
            String path, String bearer, String json, Map<String, List<String>> additionalHeaders, Duration timeout)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(timeout)
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (bearer != null) request.header("authorization", "Bearer " + bearer);
        additionalHeaders.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    public HttpResponse<byte[]> postBytes(String path, String bearer, String contentType, byte[] body)
            throws Exception {
        return postBytes(path, bearer, contentType, body, HttpResponse.BodyHandlers.ofByteArray());
    }

    public <T> HttpResponse<T> postBytes(
            String path, String bearer, String contentType, byte[] body, HttpResponse.BodyHandler<T> handler)
            throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(15))
                .header("content-type", contentType)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (bearer != null) request.header("authorization", "Bearer " + bearer);
        return client.send(request.build(), handler);
    }

    public HttpResponse<String> delete(String path, String bearer) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(15))
                .header("authorization", "Bearer " + bearer)
                .DELETE()
                .build();
        return client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * Keep an actual HTTP/1 SSE response open for protocol-level acceptance
     * tests. Callers must close the returned response body explicitly.
     */
    public HttpResponse<java.io.InputStream> postStream(
            String path, String bearer, String json, Map<String, List<String>> additionalHeaders) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(Duration.ofSeconds(20))
                .header("content-type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (bearer != null) request.header("authorization", "Bearer " + bearer);
        additionalHeaders.forEach((name, values) -> values.forEach(value -> request.header(name, value)));
        return client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
    }

    @Override
    public void close() {
        try {
            client.close();
        } finally {
            try {
                listener.close().syncUninterruptibly();
            } finally {
                business.close();
                workers.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
                boss.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
            }
        }
    }
}
