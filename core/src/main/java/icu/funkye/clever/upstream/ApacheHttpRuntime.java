package icu.funkye.clever.upstream;

import org.apache.hc.client5.http.async.AsyncExecChainHandler;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.ChainElement;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManager;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.protocol.HttpClientContext;
import org.apache.hc.client5.http.routing.HttpRoutePlanner;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.nio.AsyncRequestProducer;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.protocol.HttpContext;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.io.CloseMode;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.ssl.SSLContexts;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLContext;
import java.net.ProxySelector;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/** Owns the application's Apache HTTP client reactor. Each transport registers a separate connection pool. */
public final class ApacheHttpRuntime implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private final ApacheConnectionPools pools = new ApacheConnectionPools();
    private final CloseableHttpAsyncClient client;
    private final Map<Duration, ApacheAsyncHttpTransport> boundedTransports = new HashMap<>();
    private boolean closed;

    public ApacheHttpRuntime() {
        this(2 * Runtime.getRuntime().availableProcessors());
    }

    ApacheHttpRuntime(int threads) {
        client = HttpAsyncClients.custom()
                .setConnectionManager(pools)
                .setIOReactorConfig(
                        IOReactorConfig.custom().setIoThreadCount(threads).build())
                .setRoutePlanner((host, context) -> profile(context).routes.determineRoute(host, context))
                .addExecInterceptorBefore(
                        ChainElement.MAIN_TRANSPORT.name(),
                        "clever-dispatch",
                        (request, entity, scope, chain, callback) ->
                                profile(scope.clientContext).dispatch.execute(request, entity, scope, chain, callback))
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableContentCompression()
                .build();
    }

    BoundedHttpClient boundedClient(Duration connectTimeout) {
        lock.lock();
        try {
            if (closed) throw new IllegalStateException("Apache HTTP runtime is closed");
            return boundedTransports.computeIfAbsent(
                    connectTimeout,
                    duration -> new ApacheAsyncHttpTransport(
                            this, duration, SSLContexts.createSystemDefault(), ProxySelector.getDefault()))::send;
        } finally {
            lock.unlock();
        }
    }

    private static Profile profile(HttpContext context) {
        return (Profile) HttpClientContext.cast(context).getUserToken();
    }

    Profile openProfile(
            Duration connectTimeout,
            SSLContext sslContext,
            Predicate<String> h2cHosts,
            TlsConfig tlsConfig,
            int connections,
            HttpRoutePlanner routes,
            AsyncExecChainHandler dispatch) {
        var priorKnowledge = TlsConfig.custom()
                .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                .build();
        var pool = PoolingAsyncClientConnectionManagerBuilder.create()
                .setMaxConnTotal(connections)
                .setMaxConnPerRoute(connections)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(connectTimeout))
                        .build())
                .setTlsConfigResolver(
                        host -> "http".equalsIgnoreCase(host.getSchemeName()) && h2cHosts.test(host.getHostName())
                                ? priorKnowledge
                                : tlsConfig)
                .setTlsStrategy(ClientTlsStrategyBuilder.create()
                        .setSslContext(sslContext)
                        .buildAsync())
                .build();
        pools.register(pool);
        return new Profile(pool, routes, dispatch);
    }

    final class Profile implements AutoCloseable {
        final PoolingAsyncClientConnectionManager pool;
        private final HttpRoutePlanner routes;
        private final AsyncExecChainHandler dispatch;

        private Profile(
                PoolingAsyncClientConnectionManager pool, HttpRoutePlanner routes, AsyncExecChainHandler dispatch) {
            this.pool = pool;
            this.routes = routes;
            this.dispatch = dispatch;
        }

        <T> Future<T> execute(
                AsyncRequestProducer request,
                AsyncResponseConsumer<T> response,
                HttpClientContext context,
                FutureCallback<T> callback) {
            // Apache forwards this token to lease(). The pool is bound to the transport that built the request.
            context.setUserToken(this);
            client.start();
            return client.execute(request, response, context, callback);
        }

        @Override
        public void close() {
            pools.close(pool);
        }
    }

    @Override
    public void close() {
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            boundedTransports.values().forEach(ApacheAsyncHttpTransport::close);
            boundedTransports.clear();
        } finally {
            lock.unlock();
        }
        client.initiateShutdown();
        try {
            client.awaitShutdown(TimeValue.ofMilliseconds(250));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            client.close(CloseMode.IMMEDIATE);
        }
    }
}
