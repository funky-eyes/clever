package icu.funkye.clever.upstream;

import org.apache.hc.core5.ssl.SSLContexts;

import java.net.ProxySelector;
import java.net.http.HttpClient;
import java.time.Duration;

/** Low-thread-count Apache clients for real upstream fixtures. */
public final class ApacheHttpTestClients {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final ApacheHttpRuntime RUNTIME = new ApacheHttpRuntime(2);

    private ApacheHttpTestClients() {}

    public static BoundedHttpClient bounded() {
        return bounded(CONNECT_TIMEOUT);
    }

    public static BoundedHttpClient bounded(Duration timeout) {
        return BoundedHttpClient.open(RUNTIME, timeout);
    }

    public static BoundedHttpClient bounded(HttpClient settings) {
        return bounded(settings.connectTimeout().orElse(CONNECT_TIMEOUT));
    }

    public static ApacheAsyncHttpTransport transport() {
        return transport(CONNECT_TIMEOUT);
    }

    public static ApacheAsyncHttpTransport transport(Duration timeout) {
        return new ApacheAsyncHttpTransport(
                RUNTIME, timeout, SSLContexts.createSystemDefault(), ProxySelector.getDefault(), host -> false);
    }

    public static ApacheAsyncHttpTransport transport(HttpClient settings) {
        return new ApacheAsyncHttpTransport(
                RUNTIME,
                settings.connectTimeout().orElse(CONNECT_TIMEOUT),
                settings.sslContext(),
                settings.proxy().orElseGet(ProxySelector::getDefault),
                host -> false);
    }
}
