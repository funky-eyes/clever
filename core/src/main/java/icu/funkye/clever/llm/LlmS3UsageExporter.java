package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.llm.LlmUsageExportWorker.TimedWire;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore.SettledUsage;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Best-effort, metadata-only export to an existing regional Amazon S3 bucket. */
public final class LlmS3UsageExporter implements AutoCloseable {
    private static final Set<String> REGIONS = Set.of(
            "us-east-1",
            "us-east-2",
            "us-west-1",
            "us-west-2",
            "ca-central-1",
            "eu-central-1",
            "eu-west-1",
            "eu-west-2",
            "eu-west-3",
            "eu-north-1",
            "ap-northeast-1",
            "ap-northeast-2",
            "ap-northeast-3",
            "ap-south-1",
            "ap-southeast-1",
            "ap-southeast-2",
            "sa-east-1");
    private static final Pattern BUCKET = Pattern.compile(
            "(?!xn--|sthree-)(?!.*(?:-s3alias|--ol-s3|--x-s3|--table-s3)$)[a-z0-9][a-z0-9-]{1,61}[a-z0-9]");
    static final ContentType NDJSON = ContentType.create("application/x-ndjson");

    private final LlmUsageExportWorker worker;

    public static LlmS3UsageExporter fromSystem(
            ApacheLlmTransport transport, JdbcLlmUsageStore usage, PlatformRuntimeMetrics metrics) {
        return from(RuntimeSettings.getenv(), transport, usage, metrics);
    }

    static LlmS3UsageExporter from(
            Map<String, String> settings,
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            PlatformRuntimeMetrics metrics) {
        var wire = wire(settings, transport, null);
        return wire == null
                ? null
                : new LlmS3UsageExporter(
                        transport, usage, wire, LlmUsageExportWorker.QUEUE_CAPACITY, metrics.s3Export());
    }

    static TimedWire wire(Map<String, String> settings, ApacheLlmTransport transport, URI fixture) {
        boolean cloud = LlmCloudIdentity.enabled(settings, "S3");
        String region = settings.getOrDefault("CLEVER_LLM_S3_REGION", "");
        String bucket = settings.getOrDefault("CLEVER_LLM_S3_BUCKET", "");
        var format = LlmUsageObjectFormat.from(settings, "S3", bucket);
        String key = settings.getOrDefault("CLEVER_LLM_S3_ACCESS_KEY_ID", "");
        String secret = settings.getOrDefault("CLEVER_LLM_S3_SECRET_ACCESS_KEY", "");
        String token = settings.getOrDefault("CLEVER_LLM_S3_SESSION_TOKEN", "");
        if (!cloud && region.isEmpty() && bucket.isEmpty() && key.isEmpty() && secret.isEmpty() && token.isEmpty())
            return null;
        var nativeOrigin = endpoint(region, bucket);
        if (fixture != null && !VertexLlm.loopback(fixture))
            throw new IllegalArgumentException("Invalid S3 fixture origin");
        URI intake = fixture == null ? nativeOrigin : fixture;
        if (cloud) {
            if (!key.isEmpty()
                    || !secret.isEmpty()
                    || !token.isEmpty()
                    || !settings.getOrDefault("CLEVER_LLM_S3_ENDPOINT", "").isEmpty())
                throw new IllegalArgumentException(
                        "S3 cloud identity requires a native destination and no explicit credential");
            return authenticated(intake, region, LlmAwsIdentity.cloud(settings, transport, region, fixture), format);
        }
        return authenticated(intake, region, LlmAwsIdentity.fixed(key, secret, token.isEmpty() ? null : token), format);
    }

    static URI endpoint(String region, String bucket) {
        if (!REGIONS.contains(region) || !BUCKET.matcher(bucket).matches())
            throw new IllegalArgumentException("Invalid Amazon S3 region or bucket");
        return URI.create("https://" + bucket + ".s3." + region + ".amazonaws.com");
    }

    LlmS3UsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            URI intake,
            String region,
            String accessKey,
            String secret,
            String token,
            int capacity,
            PlatformRuntimeMetrics.UsageExport metrics) {
        this(
                transport,
                usage,
                authenticated(
                        intake, region, LlmAwsIdentity.fixed(accessKey, secret, token), LlmUsageObjectFormat.DEFAULT),
                capacity,
                metrics);
    }

    private LlmS3UsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            TimedWire wire,
            int capacity,
            PlatformRuntimeMetrics.UsageExport metrics) {
        worker = new LlmUsageExportWorker("Amazon S3", transport, usage, capacity, wire, metrics);
    }

    private static TimedWire authenticated(
            URI intake, String region, LlmAwsIdentity identity, LlmUsageObjectFormat format) {
        return format.objectWire(
                new LlmUsageObjectFormat.Target() {
                    @Override
                    public ApacheLlmTransport.Request request(String path, byte[] body, long deadline)
                            throws IOException, InterruptedException {
                        URI target = intake.resolve(path);
                        var keys = identity.credentials(deadline);
                        return new ApacheLlmTransport.Request(
                                target,
                                signedHeaders(
                                        target,
                                        body,
                                        region,
                                        keys.id(),
                                        keys.secret(),
                                        keys.session(),
                                        Instant.now(),
                                        format.gzip()),
                                body,
                                NDJSON,
                                "PUT");
                    }

                    @Override
                    public void onUnauthorized() {
                        identity.invalidate();
                    }

                    @Override
                    public void close() {
                        identity.close();
                    }
                },
                null);
    }

    static Map<String, String> signedHeaders(
            URI uri, byte[] body, String region, String accessKey, String secret, String token, Instant now) {
        return signedHeaders(uri, body, region, accessKey, secret, token, now, true);
    }

    static Map<String, String> signedHeaders(
            URI uri,
            byte[] body,
            String region,
            String accessKey,
            String secret,
            String token,
            Instant now,
            boolean gzip) {
        var fields = new TreeMap<String, String>();
        if (gzip) fields.put("content-encoding", "gzip");
        fields.put("content-type", NDJSON.getMimeType());
        fields.put("if-none-match", "*");
        // S3 signs the exact escaped path, with no second encoding pass.
        return BedrockSigV4.sign(
                "PUT", "s3", uri, uri.getRawPath(), fields, body, region, accessKey, secret, token, now);
    }

    static byte[] encode(List<SettledUsage> events) throws IOException {
        return encode(events, true);
    }

    static byte[] encode(List<SettledUsage> events, boolean gzip) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (var event : events) {
            var line = JSON.createObjectNode();
            line.put("schema_version", "1.0");
            line.put("occurred_at", Instant.ofEpochMilli(event.startedMillis()).toString());
            line.put("outcome", event.outcome().toLowerCase(Locale.ROOT));
            line.put("usage_state", event.usageState());
            line.put("stream", event.streaming());
            line.put("duration_ns", event.durationNanos());
            if (event.operation() != null)
                line.put("operation", event.operation().toLowerCase(Locale.ROOT));
            line.put("provider", event.adapter());
            if (LlmUsageAttempt.traceModel(event.upstreamModel())) line.put("model_id", event.upstreamModel());
            line.put("fallback", event.fallback());
            line.put("first_content_ns", event.firstContentNanos());
            if (event.usageState().startsWith("estimated")) {
                line.put("estimated_input_tokens", event.inputTokens());
                line.put("estimated_output_tokens", event.outputTokens());
                line.put("estimated_total_tokens", event.totalTokens());
            } else {
                line.put("prompt_tokens", event.inputTokens());
                line.put("completion_tokens", event.outputTokens());
                line.put("total_tokens", event.totalTokens());
                line.put("cache_read_tokens", event.cachedTokens());
                line.put("cache_creation_tokens", event.cacheCreationTokens());
            }
            line.put("audio_duration_ms", event.audioDurationMillis());
            bytes.writeBytes(JSON.writeValueAsBytes(line.removeIf(JsonNode::isNull)));
            bytes.write('\n');
        }
        return gzip ? LlmUsageExportWorker.gzip(bytes.toByteArray()) : bytes.toByteArray();
    }

    @Override
    public void close() throws InterruptedException {
        worker.close();
    }
}
