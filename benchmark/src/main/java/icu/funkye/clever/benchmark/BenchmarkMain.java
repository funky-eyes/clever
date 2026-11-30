package icu.funkye.clever.benchmark;

import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class BenchmarkMain {
    private static final Set<String> FLAGS = Set.of(
            "--scenario",
            "--url",
            "--approved-host",
            "--protocol",
            "--method",
            "--tool",
            "--expect-text",
            "--requests",
            "--concurrency",
            "--warmup-per-method",
            "--settle-seconds",
            "--timeout-seconds",
            "--phase-timeout-seconds",
            "--ca-file",
            "--raw-out");
    private static final Set<String> LOOPBACK = Set.of("localhost", "127.0.0.1", "::1");
    private static final String HELP =
            """
            Clever closed-loop benchmark (GraalVM JDK 25)
            --scenario mcp                 Default mcp
            --url URL                      Complete /mcp URL with an explicit port
            --approved-host HOST           Required for non-loopback targets
            --protocol h1|h2|h3            Cleartext H1 or h2c, or TLS HTTP/3
            --method tools/list|tools/call  Measured MCP method
            --tool NAME                    Call tool, including warmup (default immediate)
            --expect-text TEXT             Expected call result text (default ok)
            --requests COUNT               Measured requests (default 500000)
            --concurrency COUNT            Closed-loop workers (default 4)
            --warmup-per-method COUNT      Warmup count for each MCP method (default 15000)
            --settle-seconds SECONDS       Wait after both warmups (default 5)
            --timeout-seconds SECONDS      Per-request deadline (default 10)
            --phase-timeout-seconds SECONDS Maximum time per phase (default 1800)
            --ca-file PEM                  HTTP/3 CA certificate bundle
            --raw-out FILE                 New gzip file of signed per-request latencies
            CLEVER_MCP_BENCH_TOKEN         Bearer token for the test endpoint
            """;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private BenchmarkMain() {}

    public static void main(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            System.out.print(HELP);
            return;
        }
        Options options;
        String token;
        try {
            options = Options.parse(args);
            token = requireToken(System.getenv("CLEVER_MCP_BENCH_TOKEN"));
        } catch (IllegalArgumentException failure) {
            System.err.println(failure.getMessage());
            System.err.println("Use --help for the benchmark options.");
            System.exit(2);
            return;
        }

        try {
            int status = run(options, token);
            if (status != 0) System.exit(status);
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            System.err.println("Benchmark interrupted");
            System.exit(1);
        } catch (Exception | LinkageError failure) {
            // HTTP exceptions may contain request data. Emit only a stable error type.
            System.err.println("Benchmark failed: " + failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    static int run(Options options, String token) throws Exception {
        Map<String, Object> warmups = new LinkedHashMap<>();
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("scenario", "mcp");
        summary.put("protocol", options.protocol.flag);
        summary.put("method", options.method.rpc);
        summary.put("requests", options.requests);
        summary.put("concurrency", options.concurrency);
        summary.put("max_connections_per_worker", 1);
        summary.put("warmup_per_method", options.warmup);
        summary.put("settle_seconds", options.settleSeconds);
        summary.put("warmups", warmups);
        summary.put("client", HttpTransport.clientName(options.protocol));
        summary.put("client_version", HttpTransport.clientVersion(options.protocol));
        summary.put("java_version", Runtime.version().toString());

        try (var transport = new HttpTransport(
                options.protocol, options.endpoint, options.caFile, options.timeoutSeconds, options.concurrency)) {
            var list = McpScenario.operation(
                    transport, options.protocol, token, McpScenario.Method.LIST, options.tool, options.expectedText);
            var call = McpScenario.operation(
                    transport, options.protocol, token, McpScenario.Method.CALL, options.tool, options.expectedText);
            if (options.warmup > 0) {
                var listWarmup = BenchmarkRunner.run(
                        list, options.warmup, options.concurrency, options.phaseTimeoutSeconds, true);
                warmups.put(McpScenario.Method.LIST.rpc, listWarmup.summary());
                if (!listWarmup.errors().isEmpty()) return reportWarmupFailure(summary);

                var callWarmup = BenchmarkRunner.run(
                        call, options.warmup, options.concurrency, options.phaseTimeoutSeconds, true);
                warmups.put(McpScenario.Method.CALL.rpc, callWarmup.summary());
                if (!callWarmup.errors().isEmpty()) return reportWarmupFailure(summary);
                TimeUnit.SECONDS.sleep(options.settleSeconds);
            }

            var phase = BenchmarkRunner.run(
                    options.method == McpScenario.Method.LIST ? list : call,
                    options.requests,
                    options.concurrency,
                    options.phaseTimeoutSeconds,
                    false);
            summary.putAll(phase.summary());
            summary.put("state", "complete");
            if (options.rawOut != null) summary.put("samples", phase.saveSamples(options.rawOut));
            System.out.println(JSON.writeValueAsString(summary));
            return phase.errors().isEmpty() ? 0 : 2;
        }
    }

    private static int reportWarmupFailure(Map<String, Object> summary) {
        summary.put("state", "warmup_failed");
        System.out.println(JSON.writeValueAsString(summary));
        return 2;
    }

    private static String requireToken(String token) {
        if (token == null
                || token.isEmpty()
                || token.length() > 8192
                || token.chars().anyMatch(c -> c < 0x21 || c > 0x7e)) {
            throw new IllegalArgumentException("Set CLEVER_MCP_BENCH_TOKEN to a valid test bearer token");
        }
        return token;
    }

    record Options(
            HttpTransport.Protocol protocol,
            URI endpoint,
            McpScenario.Method method,
            String tool,
            String expectedText,
            int requests,
            int concurrency,
            int warmup,
            int settleSeconds,
            int timeoutSeconds,
            int phaseTimeoutSeconds,
            Path caFile,
            Path rawOut) {
        static Options parse(String[] args) {
            if (args.length % 2 != 0) throw new IllegalArgumentException("Every option requires a value");
            Map<String, String> flags = new HashMap<>();
            for (int i = 0; i < args.length; i += 2) {
                String flag = args[i];
                if (!FLAGS.contains(flag) || flags.putIfAbsent(flag, args[i + 1]) != null) {
                    throw new IllegalArgumentException("Unknown or repeated benchmark option");
                }
            }
            if (!"mcp".equals(flags.getOrDefault("--scenario", "mcp"))) {
                throw new IllegalArgumentException("--scenario must be mcp");
            }
            var protocol = HttpTransport.Protocol.parse(required(flags, "--protocol"));
            URI endpoint = endpoint(required(flags, "--url"), protocol, flags.get("--approved-host"));
            var method = McpScenario.Method.parse(required(flags, "--method"));
            String tool = flags.getOrDefault("--tool", "immediate");
            if (!tool.matches("[a-zA-Z0-9_.-]{1,128}")) {
                throw new IllegalArgumentException("--tool must be a synthetic tool name of 1 to 128 ASCII characters");
            }
            int count = integer(flags, "--requests", 500_000, 1, 1_000_000);
            int concurrency = integer(flags, "--concurrency", Math.min(count, 4), 1, Math.min(count, 64));
            Path caFile = flags.containsKey("--ca-file") ? Path.of(flags.get("--ca-file")) : null;
            if (protocol == HttpTransport.Protocol.H3 && (caFile == null || !Files.isRegularFile(caFile))) {
                throw new IllegalArgumentException("HTTP/3 requires a readable --ca-file");
            }
            if (protocol != HttpTransport.Protocol.H3 && caFile != null) {
                throw new IllegalArgumentException("--ca-file applies to HTTP/3");
            }
            Path rawOut = flags.containsKey("--raw-out") ? Path.of(flags.get("--raw-out")) : null;
            if (rawOut != null && Files.exists(rawOut)) {
                throw new IllegalArgumentException("--raw-out requires a new file");
            }
            return new Options(
                    protocol,
                    endpoint,
                    method,
                    tool,
                    flags.getOrDefault("--expect-text", "ok"),
                    count,
                    concurrency,
                    integer(flags, "--warmup-per-method", 15_000, 0, 100_000),
                    integer(flags, "--settle-seconds", 5, 0, 60),
                    integer(flags, "--timeout-seconds", 10, 1, 30),
                    integer(flags, "--phase-timeout-seconds", 1800, 1, 7200),
                    caFile,
                    rawOut);
        }

        private static URI endpoint(String raw, HttpTransport.Protocol protocol, String approvedHost) {
            final URI endpoint;
            try {
                endpoint = URI.create(raw);
            } catch (IllegalArgumentException failure) {
                throw new IllegalArgumentException("Invalid benchmark endpoint");
            }
            if (!protocol.scheme.equals(endpoint.getScheme())
                    || endpoint.getHost() == null
                    || endpoint.getPort() < 1
                    || endpoint.getPort() > 65535
                    || endpoint.getRawUserInfo() != null
                    || endpoint.getRawQuery() != null
                    || endpoint.getRawFragment() != null
                    || !"/mcp".equals(endpoint.getRawPath())) {
                throw new IllegalArgumentException("Use a /mcp URL with the protocol scheme and explicit port");
            }
            String host = endpoint.getHost().toLowerCase(Locale.ROOT);
            if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
            if (!LOOPBACK.contains(host) && !host.equalsIgnoreCase(approvedHost)) {
                throw new IllegalArgumentException("--approved-host must match the remote benchmark endpoint");
            }
            return endpoint;
        }

        private static String required(Map<String, String> flags, String key) {
            String value = flags.get(key);
            if (value == null || value.isEmpty()) throw new IllegalArgumentException("Missing " + key);
            return value;
        }

        private static int integer(Map<String, String> flags, String key, int fallback, int min, int max) {
            try {
                int value = Integer.parseInt(flags.getOrDefault(key, Integer.toString(fallback)));
                if (value >= min && value <= max) return value;
            } catch (NumberFormatException ignored) {
                // The range message describes every invalid input without echoing it.
            }
            throw new IllegalArgumentException(key + " must be between " + min + " and " + max);
        }
    }
}
