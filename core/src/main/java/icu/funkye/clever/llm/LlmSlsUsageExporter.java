package icu.funkye.clever.llm;

import com.google.protobuf.CodedOutputStream;
import com.google.protobuf.WireFormat;
import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import org.apache.hc.core5.http.ContentType;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/** Best-effort delivery of committed usage metadata through the Alibaba Cloud SLS PutLogs API. */
public final class LlmSlsUsageExporter implements AutoCloseable {
    private static final Set<String> REGIONS = Set.of(
            "cn-beijing",
            "cn-chengdu",
            "cn-guangzhou",
            "cn-hangzhou",
            "cn-heyuan",
            "cn-hongkong",
            "cn-huhehaote",
            "cn-qingdao",
            "cn-shanghai",
            "cn-shenzhen",
            "cn-wulanchabu",
            "cn-zhangjiakou",
            "ap-northeast-1",
            "ap-northeast-2",
            "ap-southeast-1",
            "ap-southeast-3",
            "ap-southeast-5",
            "ap-southeast-6",
            "ap-southeast-7",
            "ap-southeast-8",
            "eu-central-1",
            "eu-west-1",
            "me-central-1",
            "me-east-1",
            "sa-east-1",
            "us-east-1",
            "us-west-1");
    private static final Pattern PROJECT = Pattern.compile("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]");
    private static final Pattern LOGSTORE = Pattern.compile("[a-z0-9][a-z0-9_-]{0,62}[a-z0-9]");
    private static final Pattern ACCESS_KEY = Pattern.compile("[A-Za-z0-9._-]{8,128}");
    private static final String MIME = "application/x-protobuf";
    private static final ContentType PROTOBUF = ContentType.create(MIME);
    private static final String MAC = "HmacSHA1";
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern(
                    "EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private final URI intake;
    private final String accessKey;
    private final String secret;
    private final String token;
    private final LlmUsageExportWorker worker;

    public static LlmSlsUsageExporter fromSystem(
            ApacheLlmTransport transport, JdbcLlmUsageStore usage, PlatformRuntimeMetrics metrics) {
        return from(RuntimeSettings.getenv(), transport, usage, metrics);
    }

    static LlmSlsUsageExporter from(
            Map<String, String> settings, ApacheLlmTransport transport, JdbcLlmUsageStore usage) {
        return from(settings, transport, usage, PlatformRuntimeMetrics.disabled());
    }

    static LlmSlsUsageExporter from(
            Map<String, String> settings,
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            PlatformRuntimeMetrics metrics) {
        String region = settings.get("CLEVER_LLM_SLS_REGION");
        String project = settings.get("CLEVER_LLM_SLS_PROJECT");
        String logstore = settings.get("CLEVER_LLM_SLS_LOGSTORE");
        String key = settings.get("CLEVER_LLM_SLS_ACCESS_KEY_ID");
        String secret = settings.get("CLEVER_LLM_SLS_ACCESS_KEY_SECRET");
        String token = settings.get("CLEVER_LLM_SLS_SECURITY_TOKEN");
        if (missing(region)
                && missing(project)
                && missing(logstore)
                && missing(key)
                && missing(secret)
                && missing(token)) return null;
        return new LlmSlsUsageExporter(
                transport,
                usage,
                endpoint(region, project, logstore),
                key,
                secret,
                missing(token) ? null : token,
                metrics.slsExport());
    }

    private static boolean missing(String value) {
        return value == null || value.isEmpty();
    }

    static URI endpoint(String region, String project, String logstore) {
        if (region == null
                || !REGIONS.contains(region)
                || project == null
                || !PROJECT.matcher(project).matches()
                || logstore == null
                || !LOGSTORE.matcher(logstore).matches())
            throw new IllegalArgumentException("Invalid Aliyun SLS region, project or Logstore");
        return URI.create(
                "https://" + project + "." + region + ".log.aliyuncs.com/logstores/" + logstore + "/shards/lb");
    }

    LlmSlsUsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            URI intake,
            String accessKey,
            String secret,
            String token) {
        this(transport, usage, intake, accessKey, secret, token, new PlatformRuntimeMetrics.UsageExport());
    }

    LlmSlsUsageExporter(
            ApacheLlmTransport transport,
            JdbcLlmUsageStore usage,
            URI intake,
            String accessKey,
            String secret,
            String token,
            PlatformRuntimeMetrics.UsageExport metrics) {
        this.intake = Objects.requireNonNull(intake);
        if (accessKey == null
                || !ACCESS_KEY.matcher(accessKey).matches()
                || !credential(secret, 8, 128)
                || token != null && !credential(token, 1, 4096))
            throw new IllegalArgumentException("Invalid Aliyun SLS usage credential");
        this.accessKey = accessKey;
        this.secret = secret;
        this.token = token;
        worker = new LlmUsageExportWorker(
                "Aliyun SLS", transport, usage, LlmUsageExportWorker.QUEUE_CAPACITY, this::request, metrics);
    }

    private static boolean credential(String value, int minimum, int maximum) {
        return value != null
                && value.length() >= minimum
                && value.length() <= maximum
                && value.chars().allMatch(c -> c >= 33 && c <= 126);
    }

    private ApacheLlmTransport.Request request(List<JdbcLlmUsageStore.SettledUsage> events) throws IOException {
        Instant now = Instant.now();
        byte[] raw = logGroup(events, now);
        byte[] compressed = LlmUsageExportWorker.gzip(raw);
        return new ApacheLlmTransport.Request(
                intake,
                signedHeaders(intake, raw.length, compressed, accessKey, secret, token, now),
                compressed,
                PROTOBUF);
    }

    /** Sign PutLogs without a query string, over the exact compressed entity sent. */
    static Map<String, String> signedHeaders(
            URI intake, int rawSize, byte[] compressed, String key, String secret, String token, Instant now) {
        var headers = new TreeMap<String, String>();
        if (token != null) headers.put("x-acs-security-token", token);
        headers.put("x-log-apiversion", "0.6.0");
        headers.put("x-log-bodyrawsize", Integer.toString(rawSize));
        headers.put("x-log-compresstype", "gzip");
        headers.put("x-log-signaturemethod", "hmac-sha1");
        String date = DATE.format(now);
        try {
            String md5 = HexFormat.of()
                    .withUpperCase()
                    .formatHex(MessageDigest.getInstance("MD5").digest(compressed));
            var signed = new StringBuilder("POST\n")
                    .append(md5)
                    .append('\n')
                    .append(MIME)
                    .append('\n')
                    .append(date)
                    .append('\n');
            headers.forEach((name, value) ->
                    signed.append(name).append(':').append(value).append('\n'));
            signed.append(intake.getRawPath());
            var mac = Mac.getInstance(MAC);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), MAC));
            var signature = Base64.getEncoder()
                    .encodeToString(mac.doFinal(signed.toString().getBytes(StandardCharsets.UTF_8)));
            headers.put("Date", date);
            headers.put("Content-MD5", md5);
            headers.put("Authorization", "LOG " + key + ":" + signature);
            return headers;
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Aliyun SLS request signing is unavailable", failure);
        }
    }

    private static byte[] logGroup(List<JdbcLlmUsageStore.SettledUsage> events, Instant now) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var group = CodedOutputStream.newInstance(buffer);
        for (var event : events) group.writeByteArray(1, log(event, now));
        group.flush();
        return buffer.toByteArray();
    }

    private static byte[] log(JdbcLlmUsageStore.SettledUsage event, Instant now) throws IOException {
        var buffer = new ByteArrayOutputStream();
        var log = CodedOutputStream.newInstance(buffer);
        log.writeUInt32(1, (int) now.getEpochSecond());
        field(log, "schema_version", "1.0");
        field(log, "occurred_at", Instant.ofEpochMilli(event.startedMillis()));
        field(log, "outcome", event.outcome().toLowerCase(Locale.ROOT));
        field(log, "usage_state", event.usageState());
        field(log, "stream", event.streaming());
        field(log, "duration_ns", event.durationNanos());
        if (event.operation() != null) field(log, "operation", event.operation().toLowerCase(Locale.ROOT));
        field(log, "provider", event.adapter());
        if (LlmUsageAttempt.traceModel(event.upstreamModel())) field(log, "model_id", event.upstreamModel());
        field(log, "fallback", event.fallback());
        field(log, "first_content_ns", event.firstContentNanos());
        if (event.usageState().startsWith("estimated")) {
            field(log, "estimated_input_tokens", event.inputTokens());
            field(log, "estimated_output_tokens", event.outputTokens());
            field(log, "estimated_total_tokens", event.totalTokens());
        } else {
            field(log, "prompt_tokens", event.inputTokens());
            field(log, "completion_tokens", event.outputTokens());
            field(log, "total_tokens", event.totalTokens());
            field(log, "cache_read_tokens", event.cachedTokens());
            field(log, "cache_creation_tokens", event.cacheCreationTokens());
        }
        field(log, "audio_duration_ms", event.audioDurationMillis());
        log.flush();
        return buffer.toByteArray();
    }

    private static void field(CodedOutputStream log, String key, Object value) throws IOException {
        if (value == null) return;
        String text = value.toString();
        int length = CodedOutputStream.computeStringSize(1, key) + CodedOutputStream.computeStringSize(2, text);
        log.writeTag(2, WireFormat.WIRETYPE_LENGTH_DELIMITED);
        log.writeUInt32NoTag(length);
        log.writeString(1, key);
        log.writeString(2, text);
    }

    @Override
    public void close() throws InterruptedException {
        worker.close();
    }
}
