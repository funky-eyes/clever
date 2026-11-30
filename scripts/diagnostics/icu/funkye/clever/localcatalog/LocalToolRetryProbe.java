package icu.funkye.clever.localcatalog;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import javax.net.ssl.SSLContext;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Loopback-only diagnostic. Exit 2 indicates a dispatch that bypassed the callback. */
public class LocalToolRetryProbe {
    public static void main(String[] args) throws Exception {
        ObjectMapper json = JsonMapper.builderWithJackson2Defaults().build();
        int exitCode = 0;
        try (ServerSocket server = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))) {
            server.setSoTimeout(3000);
            AtomicInteger requests = new AtomicInteger();
            AtomicInteger checks = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(1);
            Thread.ofPlatform().start(() -> {
                try {
                    while (requests.get() < 2) {
                        try (var socket = server.accept()) {
                            socket.setSoTimeout(3000);
                            var input = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                            String line = input.readLine();
                            if (line == null) continue;
                            while ((line = input.readLine()) != null && !line.isEmpty()) {
                                // Synthetic request only; never print or retain headers.
                            }
                            if (requests.incrementAndGet() == 2) {
                                socket.getOutputStream().write(("HTTP/1.0 200 OK\r\n"
                                                + "Content-Type: application/json\r\nContent-Length: 2\r\n"
                                                + "Connection: close\r\n\r\n{}")
                                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                                socket.getOutputStream().flush();
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // Closing the server after the one-request outcome stops accept.
                } finally {
                    done.countDown();
                }
            });
            int port = server.getLocalPort();
            String url = "http://127.0.0.1:" + port + "/tool";
            LocalToolRecord tool = new LocalToolRecord(
                    "tool-1", "tool", null, url, "GET", null, null,
                    json.createObjectNode().put("type", "object"), null, null, null,
                    json.createArrayNode(), null, null, null, 5000L, null, null,
                    json.createObjectNode(), json.createObjectNode(), true,
                    json.createArrayNode().add("127.0.0.1:" + port),
                    json.createArrayNode(), json.createArrayNode(), true, Visibility.PUBLIC,
                    null, null, 1, 1, 0);
            try (LocalToolExecutor executor = new LocalToolExecutor(
                    new ApacheAsyncHttpTransport(1, Duration.ofSeconds(5), SSLContext.getDefault(), null, false), Duration.ofSeconds(5),
                            1024 * 1024, new UpstreamTargetPolicy(Set.of("127.0.0.1"), false))) {
                String outcome = "error";
                try {
                    if (!executor.execute(tool, json.createObjectNode(), checks::incrementAndGet)
                            .path("isError").asBoolean()) outcome = "success";
                } catch (Exception ignored) {
                    // No exception messages, requests, or credentials are published.
                }
                done.await(4, TimeUnit.SECONDS);
                System.out.println("RESULT outcome=" + outcome + " upstream_requests=" + requests.get()
                        + " predispatch_checks=" + checks.get());
                if (requests.get() > 1) exitCode = 2;
                else if (requests.get() != 1 || checks.get() != 1 || !"error".equals(outcome)) exitCode = 3;
            }
        }
        if (exitCode != 0) System.exit(exitCode);
    }
}
