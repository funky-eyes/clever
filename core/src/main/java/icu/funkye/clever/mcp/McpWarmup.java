package icu.funkye.clever.mcp;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.registry.GatewayRecord;
import icu.funkye.clever.registry.PromptRecord;
import icu.funkye.clever.registry.RegistryStore;
import icu.funkye.clever.registry.ResourceRecord;
import icu.funkye.clever.registry.ToolRecord;
import icu.funkye.clever.registry.Visibility;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.tasks.TaskStore;
import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.ApacheHttpRuntime;
import icu.funkye.clever.upstream.McpUpstreamClient;
import org.apache.hc.core5.ssl.SSLContexts;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/** One process-local warmup of the actual HTTP, MCP registry, and upstream transport paths. */
public final class McpWarmup implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    public static final String UPSTREAM_PATH = "/warm-up-mcp";
    private static final String TOOL_NAME = "__clever_mcp_warmup";
    private static final String METHOD = "tools/call";
    private static final String VERSION = McpGatewayHandler.PROTOCOL_VERSION;
    private static final int MAX_IN_FLIGHT = 256;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final Logger LOG = LoggerFactory.getLogger(McpWarmup.class);
    private static final JsonMapper JSON = JsonMapper.builderWithJackson2Defaults()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    private final int port;
    private final boolean h2c;
    private final Path certificatePath;
    private final McpUpstreamClient upstream;
    private final ApacheHttpRuntime runtime;
    private final TaskStore tasks;
    private final PlatformRuntimeMetrics metrics;
    private final int requests;
    private final long intervalNanos;
    private final CountDownLatch completed = new CountDownLatch(1);
    private final McpRequestValidator validator = new McpRequestValidator(JSON, VERSION);
    private volatile Session active;
    private Thread coordinator;
    private boolean closed;

    private record Session(byte[] auth, McpGatewayHandler handler) {
        boolean accepts(GatewayRequest request) {
            if (!(request.remoteAddress() instanceof InetSocketAddress peer)
                    || peer.getAddress() == null
                    || !peer.getAddress().isLoopbackAddress()) return false;
            List<String> values = request.headerValues("authorization");
            return values.size() == 1
                    && MessageDigest.isEqual(auth, values.getFirst().getBytes(StandardCharsets.UTF_8));
        }
    }

    public static McpWarmup fromSystem(
            CleverConfig config,
            McpUpstreamClient upstream,
            TaskStore tasks,
            PlatformRuntimeMetrics metrics,
            ApacheHttpRuntime runtime) {
        Map<String, String> env = RuntimeSettings.getenv();
        int requests = number(env, "CLEVER_MCP_WARMUP_REQUESTS", 10_000, 0, 100_000);
        int qps = number(env, "CLEVER_MCP_WARMUP_QPS", 1_000, 1, 10_000);
        return new McpWarmup(
                config.tcpPort(),
                config.h2cEnabled(),
                config.tcpTlsEnabled() ? config.tlsCert().orElseThrow() : null,
                upstream,
                tasks,
                metrics,
                requests,
                qps,
                runtime);
    }

    McpWarmup(
            int port,
            boolean h2c,
            Path certificatePath,
            McpUpstreamClient upstream,
            TaskStore tasks,
            PlatformRuntimeMetrics metrics,
            int requests,
            int qps) {
        this(port, h2c, certificatePath, upstream, tasks, metrics, requests, qps, null);
    }

    private McpWarmup(
            int port,
            boolean h2c,
            Path certificatePath,
            McpUpstreamClient upstream,
            TaskStore tasks,
            PlatformRuntimeMetrics metrics,
            int requests,
            int qps,
            ApacheHttpRuntime runtime) {
        this.runtime = runtime;
        this.port = port;
        this.h2c = h2c;
        this.certificatePath = certificatePath;
        this.upstream = upstream;
        this.tasks = tasks;
        this.metrics = metrics;
        this.requests = requests;
        this.intervalNanos = TimeUnit.SECONDS.toNanos(1) / qps;
        if (requests == 0) completed.countDown();
    }

    private static int number(Map<String, String> env, String key, int fallback, int minimum, int maximum) {
        String raw = env.get(key);
        int value = raw == null || raw.isBlank() ? fallback : Integer.parseInt(raw);
        if (value < minimum || value > maximum) {
            throw new IllegalArgumentException(key + " must be between " + minimum + " and " + maximum);
        }
        return value;
    }

    public void awaitCompletion() throws InterruptedException {
        if (completed.getCount() == 0) return;
        lock.lock();
        try {
            if (!closed && coordinator == null) {
                coordinator = Thread.ofVirtual().name("clever-mcp-warmup").start(this::run);
            }
        } finally {
            lock.unlock();
        }
        completed.await();
    }

    public GatewayResponse handleMcp(GatewayRequest request, GatewayHandler normal) throws Exception {
        Session session = active;
        if (session == null || !session.accepts(request)) return normal.handle(request);
        if (!METHOD.equals(request.header("mcp-method")) || !TOOL_NAME.equals(request.header("mcp-name"))) {
            return GatewayResponse.empty(404);
        }
        return session.handler().handle(request);
    }

    /** Prevent synthetic traffic from reaching user-configured HTTP hooks. */
    public boolean isInternalHttpRequest(GatewayRequest request) {
        Session session = active;
        return session != null
                && "POST".equals(request.method())
                && ("/mcp".equals(request.path()) || UPSTREAM_PATH.equals(request.path()))
                && session.accepts(request);
    }

    public GatewayResponse mockUpstream(GatewayRequest request) {
        Session session = active;
        if (session == null || !session.accepts(request)) return GatewayResponse.empty(404);
        try {
            McpEnvelope envelope = validator.validate(request);
            if (envelope.notification()
                    || !METHOD.equals(envelope.method())
                    || !TOOL_NAME.equals(envelope.params().path("name").asText())) return GatewayResponse.empty(404);
            var response = JSON.createObjectNode().put("jsonrpc", "2.0");
            response.set("id", envelope.id());
            response.putObject("result").put("resultType", "complete").putArray("content");
            return GatewayResponse.json(200, response.toString());
        } catch (McpProtocolException invalid) {
            return GatewayResponse.empty(400);
        }
    }

    private void run() {
        long started = System.nanoTime();
        var attempted = new AtomicInteger();
        var succeeded = new AtomicInteger();
        var firstFailure = new AtomicReference<String>();
        try (var ownedRuntime = runtime == null ? new ApacheHttpRuntime() : null) {
            ApacheHttpRuntime io = runtime == null ? ownedRuntime : runtime;
            SSLContext ssl = loopbackSslContext();
            try (var driver = new ApacheAsyncHttpTransport(io, REQUEST_TIMEOUT, ssl, null, host -> false);
                    var loopback =
                            upstream.forLoopbackWarmup(io, ssl, REQUEST_TIMEOUT, certificatePath != null, h2c, port)) {
                String base = (certificatePath != null ? "https" : "http") + "://127.0.0.1:" + port;
                byte[] secret = new byte[32];
                new SecureRandom().nextBytes(secret);
                String authorization =
                        "Bearer " + Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
                var target = new GatewayRecord(
                        TOOL_NAME,
                        TOOL_NAME,
                        base + UPSTREAM_PATH,
                        "streamable-http",
                        "static-bearer",
                        null,
                        true,
                        Visibility.PUBLIC,
                        null,
                        null,
                        Map.of("Authorization", authorization),
                        List.of(),
                        0,
                        0,
                        1,
                        1,
                        0,
                        0);
                var service = new RegistryMcpGatewayService(new WarmupRegistry(target), loopback, tasks);
                active = new Session(
                        authorization.getBytes(StandardCharsets.US_ASCII),
                        new McpGatewayHandler(service, null, false, null, null, metrics));
                URI mcp = URI.create(base + "/mcp");
                var inFlight = new Semaphore(MAX_IN_FLIGHT);
                try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                    long next = System.nanoTime();
                    for (int id = 1; id <= requests; id++) {
                        inFlight.acquire();
                        waitUntil(next);
                        int requestId = id;
                        executor.execute(() -> {
                            try {
                                attempted.incrementAndGet();
                                String failure = send(driver, mcp, authorization, requestId);
                                if (failure == null) succeeded.incrementAndGet();
                                else firstFailure.compareAndSet(null, failure);
                            } finally {
                                inFlight.release();
                            }
                        });
                        // Keep the average cadence without releasing a batch after a long JVM pause.
                        long now = System.nanoTime();
                        next = now - next > intervalNanos ? now + intervalNanos : next + intervalNanos;
                    }
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOG.warn("MCP warmup could not complete: {}", failure.getClass().getSimpleName());
        } finally {
            active = null;
            LOG.info(
                    "MCP warmup finished: requested={}, attempted={}, succeeded={}, elapsed_ms={}, first_failure={}",
                    requests,
                    attempted.get(),
                    succeeded.get(),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started),
                    firstFailure.get());
            completed.countDown();
        }
    }

    private static void waitUntil(long deadline) throws InterruptedException {
        for (long remaining; (remaining = deadline - System.nanoTime()) > 0; ) {
            LockSupport.parkNanos(remaining);
            if (Thread.interrupted()) throw new InterruptedException();
        }
    }

    private static String send(ApacheAsyncHttpTransport driver, URI uri, String authorization, int id) {
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", METHOD);
        var params = body.putObject("params");
        params.put("name", TOOL_NAME).putObject("arguments");
        var meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientInfo")
                .put("name", "clever-warmup")
                .put("version", "1");
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("authorization", authorization)
                .header("content-type", "application/json")
                .header("accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION)
                .header("MCP-Method", METHOD)
                .header("MCP-Name", TOOL_NAME)
                .POST(HttpRequest.BodyPublishers.noBody())
                .build();
        try {
            var response = driver.send(request, payload, REQUEST_TIMEOUT, 16 * 1024, () -> {}, () -> {});
            if (response.statusCode() != 200) return "HTTP " + response.statusCode();
            var json = JSON.readTree(response.body());
            return json.path("id").asInt(-1) == id
                            && json.path("result").path("content").isArray()
                            && !json.path("result").path("isError").asBoolean(false)
                    ? null
                    : "invalid MCP result";
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return stopped.getClass().getSimpleName();
        } catch (Exception failure) {
            return failure.getClass().getSimpleName();
        }
    }

    private SSLContext loopbackSslContext() throws Exception {
        if (certificatePath == null) return SSLContexts.createSystemDefault();
        X509Certificate certificate;
        try (var input = Files.newInputStream(certificatePath)) {
            certificate =
                    (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(input);
        }
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[] {new PinnedServerCertificate(certificate)}, null);
        return ssl;
    }

    @Override
    public void close() {
        lock.lock();
        try {
            closed = true;
            if (coordinator != null && completed.getCount() != 0) coordinator.interrupt();
            else completed.countDown();
        } finally {
            lock.unlock();
        }
    }

    private static final class PinnedServerCertificate extends X509ExtendedTrustManager {
        private final X509Certificate certificate;

        PinnedServerCertificate(X509Certificate certificate) {
            this.certificate = certificate;
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type) throws CertificateException {
            if (chain == null || chain.length == 0 || !certificate.equals(chain[0])) {
                throw new CertificateException(
                        "Warmup peer certificate differs from the configured server certificate");
            }
            certificate.checkValidity();
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, Socket socket)
                throws CertificateException {
            checkServerTrusted(chain, type);
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String type, SSLEngine engine)
                throws CertificateException {
            checkServerTrusted(chain, type);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type) throws CertificateException {
            throw new CertificateException("Warmup does not authenticate client certificates");
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, Socket socket)
                throws CertificateException {
            checkClientTrusted(chain, type);
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String type, SSLEngine engine)
                throws CertificateException {
            checkClientTrusted(chain, type);
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[] {certificate};
        }
    }

    /** Read-only registry visible only through the authenticated warmup handler. */
    private static final class WarmupRegistry implements RegistryStore {
        private final GatewayRecord gateway;
        private final ToolRecord tool;

        WarmupRegistry(GatewayRecord gateway) {
            this.gateway = gateway;
            var schema = JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
            tool = new ToolRecord(
                    TOOL_NAME,
                    gateway.id(),
                    TOOL_NAME,
                    "",
                    schema,
                    null,
                    null,
                    null,
                    true,
                    Visibility.PUBLIC,
                    null,
                    null,
                    0,
                    0,
                    1);
        }

        @Override
        public List<GatewayRecord> listGateways() {
            return List.of(gateway);
        }

        @Override
        public Optional<GatewayRecord> getGateway(String id) {
            return gateway.id().equals(id) ? Optional.of(gateway) : Optional.empty();
        }

        @Override
        public List<ToolRecord> listTools() {
            return List.of(tool);
        }

        @Override
        public List<ToolRecord> listTools(boolean includeInactive) {
            return listTools();
        }

        @Override
        public Optional<ToolRecord> getTool(String id) {
            return tool.id().equals(id) ? Optional.of(tool) : Optional.empty();
        }

        @Override
        public List<ToolRecord> findToolsByName(String name) {
            return tool.name().equals(name) ? listTools() : List.of();
        }

        @Override
        public List<ResourceRecord> listResources() {
            return List.of();
        }

        @Override
        public List<ResourceRecord> listResources(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<ResourceRecord> getResource(String id) {
            return Optional.empty();
        }

        @Override
        public List<ResourceRecord> findResourcesByUri(String uri) {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts() {
            return List.of();
        }

        @Override
        public List<PromptRecord> listPrompts(boolean includeInactive) {
            return List.of();
        }

        @Override
        public Optional<PromptRecord> getPrompt(String id) {
            return Optional.empty();
        }

        @Override
        public List<PromptRecord> findPromptsByName(String name) {
            return List.of();
        }

        @Override
        public GatewayRecord createGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public GatewayRecord updateGateway(GatewayRecord value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean deleteGateway(String id) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void replaceSnapshot(
                String id, List<ToolRecord> tools, List<ResourceRecord> resources, List<PromptRecord> prompts) {
            throw new UnsupportedOperationException();
        }
    }
}
