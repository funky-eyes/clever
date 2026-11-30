package icu.funkye.clever.upstream;

import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.reactor.IOReactorConfig;
import org.apache.hc.core5.util.Timeout;

import javax.net.ssl.SSLContext;
import java.net.http.HttpHeaders;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

final class ApacheAsyncSupport {
    private static final int MAX_CONNECTIONS = 2048;

    private ApacheAsyncSupport() {}

    static HttpAsyncClientBuilder client(int threads, Duration connectTimeout, SSLContext ssl, boolean h2c) {
        var prior = TlsConfig.custom()
                .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_2)
                .build();
        var pool = PoolingAsyncClientConnectionManagerBuilder.create()
                .setMaxConnTotal(MAX_CONNECTIONS)
                .setMaxConnPerRoute(MAX_CONNECTIONS)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.of(connectTimeout))
                        .build())
                .setTlsConfigResolver(
                        host -> h2c && "http".equalsIgnoreCase(host.getSchemeName()) ? prior : TlsConfig.DEFAULT)
                .setTlsStrategy(
                        ClientTlsStrategyBuilder.create().setSslContext(ssl).buildAsync())
                .build();
        return HttpAsyncClients.custom()
                .setConnectionManager(pool)
                .setIOReactorConfig(
                        IOReactorConfig.custom().setIoThreadCount(threads).build())
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableCookieManagement()
                .disableContentCompression();
    }

    static HttpHeaders headers(HttpResponse response) {
        var values = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (var header : response.getHeaders())
            values.computeIfAbsent(header.getName(), ignored -> new ArrayList<>())
                    .add(header.getValue());
        return HttpHeaders.of(values, (name, value) -> true);
    }
}
