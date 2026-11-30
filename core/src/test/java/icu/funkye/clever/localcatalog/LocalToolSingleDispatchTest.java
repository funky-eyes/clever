package icu.funkye.clever.localcatalog;

import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.ApacheHttpTestClients;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalToolSingleDispatchTest {
    @Test
    void getIsNotReplayedWhenUpstreamClosesAfterReceivingIt() throws Exception {
        var json = JsonMapper.builderWithJackson2Defaults().build();
        try (var server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(1200);
            var requests = new AtomicInteger();
            var checks = new AtomicInteger();
            var done = new CountDownLatch(1);
            var upstream = Thread.ofVirtual().start(() -> {
                try {
                    while (true) {
                        try (var socket = server.accept()) {
                            socket.setSoTimeout(1000);
                            var input = new BufferedReader(
                                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                            String line = input.readLine();
                            if (line == null) continue;
                            while ((line = input.readLine()) != null && !line.isEmpty()) {}
                            if (requests.incrementAndGet() > 1) {
                                socket.getOutputStream()
                                        .write("HTTP/1.0 200 OK\r\nContent-Length: 2\r\n\r\n{}"
                                                .getBytes(StandardCharsets.US_ASCII));
                            }
                        }
                    }
                } catch (IOException stopped) {
                    done.countDown();
                }
            });
            int port = server.getLocalPort();
            var tool = new LocalToolRecord(
                    "tool-1",
                    "tool",
                    null,
                    "http://127.0.0.1:" + port + "/tool",
                    "GET",
                    null,
                    null,
                    json.createObjectNode().put("type", "object"),
                    null,
                    null,
                    null,
                    json.createArrayNode(),
                    null,
                    null,
                    null,
                    5000L,
                    null,
                    null,
                    json.createObjectNode(),
                    json.createObjectNode(),
                    true,
                    json.createArrayNode().add("127.0.0.1:" + port),
                    json.createArrayNode(),
                    json.createArrayNode(),
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    1,
                    1,
                    0);
            try (var jdkClient = HttpClient.newHttpClient();
                    var executor = new LocalToolExecutor(
                            ApacheHttpTestClients.transport(jdkClient),
                            Duration.ofSeconds(3),
                            1024 * 1024,
                            new UpstreamTargetPolicy(Set.of("127.0.0.1"), false))) {
                assertThatThrownBy(() -> executor.execute(tool, json.createObjectNode(), checks::incrementAndGet))
                        .isInstanceOf(Exception.class);
                assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
                assertThat(requests).hasValue(1);
                assertThat(checks).hasValue(1);
            }
            upstream.join(1000);
        }
    }
}
