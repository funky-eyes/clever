package icu.funkye.clever.benchmark;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BenchmarkTest {
    private static final String LIST =
            """
            {"jsonrpc":"2.0","id":8,"result":{"tools":[{"name":"immediate"}]}}
            """;
    private static final String CALL =
            """
            {"jsonrpc":"2.0","id":8,"result":{"resultType":"complete","content":[{"type":"text","text":"ok"}]}}
            """;

    @Test
    void verifiesProtocolBeforeCountingSuccess() {
        assertNull(check(LIST, HttpTransport.Protocol.H2, McpScenario.Method.LIST));
        assertNull(check(CALL, HttpTransport.Protocol.H2, McpScenario.Method.CALL));
        assertEquals("protocol_mismatch", check(LIST, HttpTransport.Protocol.H1, McpScenario.Method.LIST));
        assertEquals(
                "invalid_content_type",
                McpScenario.failureKind(
                        new HttpTransport.Reply(
                                HttpTransport.Protocol.H2,
                                200,
                                List.of("application/json", "application/json"),
                                LIST.getBytes(StandardCharsets.UTF_8)),
                        HttpTransport.Protocol.H2,
                        McpScenario.Method.LIST,
                        8,
                        "ok"));
    }

    @Test
    void rejectsRpcFailuresMalformedBodiesAndUncorrelatedResponses() {
        assertEquals(
                "invalid_envelope",
                check(LIST.replace(":8", ":9"), HttpTransport.Protocol.H2, McpScenario.Method.LIST));
        assertEquals("invalid_json", check(LIST + "{}", HttpTransport.Protocol.H2, McpScenario.Method.LIST));
        assertEquals(
                "invalid_json",
                check(
                        LIST.replace("\"id\":8", "\"id\":9,\"id\":8"),
                        HttpTransport.Protocol.H2,
                        McpScenario.Method.LIST));
        assertEquals(
                "jsonrpc_error",
                check(
                        """
                {"jsonrpc":"2.0","id":8,"error":{"code":-32603,"message":"upstream error"}}
                """,
                        HttpTransport.Protocol.H2,
                        McpScenario.Method.LIST));
        assertEquals(
                "invalid_tool_result",
                check(CALL.replace("\"ok\"", "\"wrong\""), HttpTransport.Protocol.H2, McpScenario.Method.CALL));
        assertEquals(
                "tool_error",
                check(
                        CALL.replace("\"resultType\"", "\"isError\":true,\"resultType\""),
                        HttpTransport.Protocol.H2,
                        McpScenario.Method.CALL));
        assertEquals(
                "invalid_json",
                McpScenario.failureKind(
                        new HttpTransport.Reply(
                                HttpTransport.Protocol.H2,
                                200,
                                List.of("application/json"),
                                LIST.getBytes(StandardCharsets.UTF_16)),
                        HttpTransport.Protocol.H2,
                        McpScenario.Method.LIST,
                        8,
                        "ok"));
    }

    @Test
    void measuredErrorsStayOutOfSuccessfulLatencyAndSamplesPreserveSign(@TempDir Path output) throws Exception {
        var phase = BenchmarkRunner.run((worker, id) -> id % 3 == 0 ? "tool_error" : null, 10, 4, 5, false);
        assertEquals(Map.of("tool_error", 3), phase.errors());
        assertEquals(7, phase.summary().get("successes"));
        assertEquals(3, phase.summary().get("errors"));
        assertTrue(((BenchmarkRunner.Latency) phase.summary().get("latency_ms")).p999() > 0);
        var path = output.resolve("rt.gz");
        var metadata = phase.saveSamples(path);
        assertEquals(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path))),
                metadata.get("sha256"));
        try (var input = new GZIPInputStream(Files.newInputStream(path))) {
            var buffer = ByteBuffer.wrap(input.readAllBytes()).order(ByteOrder.LITTLE_ENDIAN);
            for (int id = 1; id <= 10; id++) assertEquals(id % 3 != 0, buffer.getLong() > 0);
            assertEquals(0, buffer.remaining());
        }
    }

    @Test
    void warmupStopsAfterFirstFailure() throws Exception {
        var attempts = new AtomicInteger();
        var phase = BenchmarkRunner.run(
                (worker, id) -> {
                    attempts.incrementAndGet();
                    return "invalid_envelope";
                },
                50,
                1,
                5,
                true);
        assertEquals(1, attempts.get());
        assertEquals(0, phase.summary().get("successes"));
        assertEquals(1, phase.summary().get("errors"));
    }

    @Test
    void optionsEnforceProtocolSchemeExplicitTargetAndHttp3Trust(@TempDir Path root) throws Exception {
        assertThrows(IllegalArgumentException.class, () -> parse("http://example.test:6011/mcp", "h1"));
        assertThrows(IllegalArgumentException.class, () -> parse("http://127.0.0.1:6011/mcp", "h3"));
        assertThrows(IllegalArgumentException.class, () -> parse("https://127.0.0.1:6011/mcp", "h3"));
        assertThrows(IllegalArgumentException.class, () -> parse("http://127.0.0.1:6011/mcp?token=x", "h1"));
        Path ca = Files.createFile(root.resolve("ca.pem"));
        var opts = parse(
                "https://example.test:6011/mcp", "h3", "--approved-host", "example.test", "--ca-file", ca.toString());
        assertEquals(HttpTransport.Protocol.H3, opts.protocol());
        assertEquals(4, opts.concurrency());
        assertEquals(500_000, opts.requests());
        assertEquals(15_000, opts.warmup());
        assertEquals(5, opts.settleSeconds());
    }

    private static BenchmarkMain.Options parse(String url, String protocol, String... extra) {
        var args = new java.util.ArrayList<>(List.of("--url", url, "--protocol", protocol, "--method", "tools/list"));
        args.addAll(List.of(extra));
        return BenchmarkMain.Options.parse(args.toArray(String[]::new));
    }

    private static String check(String body, HttpTransport.Protocol version, McpScenario.Method method) {
        return McpScenario.failureKind(
                new HttpTransport.Reply(
                        version,
                        200,
                        List.of("application/json; charset=utf-8"),
                        body.getBytes(StandardCharsets.UTF_8)),
                HttpTransport.Protocol.H2,
                method,
                8,
                "ok");
    }
}
