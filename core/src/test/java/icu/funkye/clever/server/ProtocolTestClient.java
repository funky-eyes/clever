package icu.funkye.clever.server;

import org.apache.hc.client5.http.async.methods.SimpleHttpRequest;
import org.apache.hc.client5.http.async.methods.SimpleHttpResponse;
import org.apache.hc.client5.http.impl.async.CloseableHttpAsyncClient;
import org.apache.hc.client5.http.impl.async.HttpAsyncClients;
import org.apache.hc.core5.io.CloseMode;

import java.util.concurrent.Future;

final class ProtocolTestClient implements AutoCloseable {
    enum Protocol {
        HTTP11,
        H2C
    }

    private final CloseableHttpAsyncClient client;

    ProtocolTestClient(Protocol protocol) {
        client = protocol == Protocol.H2C
                ? HttpAsyncClients.customHttp2().disableAutomaticRetries().build()
                : HttpAsyncClients.custom().disableAutomaticRetries().build();
        client.start();
    }

    Future<SimpleHttpResponse> get(int port, String path) {
        return client.execute(SimpleHttpRequest.create("GET", "http://127.0.0.1:" + port + path), null);
    }

    @Override
    public void close() {
        client.close(CloseMode.IMMEDIATE);
    }
}
