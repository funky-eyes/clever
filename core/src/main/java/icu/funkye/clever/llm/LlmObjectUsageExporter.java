package icu.funkye.clever.llm;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.llm.LlmUsageExportWorker.TimedWire;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static icu.funkye.clever.llm.LlmS3UsageExporter.NDJSON;

/** Independent object sinks share Amazon S3's allowlisted projection and immutable batch keys. */
public final class LlmObjectUsageExporter {
    private static final URI GCS = URI.create("https://storage.googleapis.com");
    private static final String AZURE_VERSION = "2023-11-03";
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.ofPattern(
                    "EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC);

    private LlmObjectUsageExporter() {}

    public static AutoCloseable compatibleFromSystem(
            ApacheLlmTransport http,
            JdbcLlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            UpstreamTargetPolicy targets) {
        return start(
                "S3-compatible",
                http,
                usage,
                compatible(RuntimeSettings.getenv(), targets),
                metrics.compatibleS3Export());
    }

    public static AutoCloseable gcsFromSystem(
            ApacheLlmTransport http, JdbcLlmUsageStore usage, PlatformRuntimeMetrics metrics) {
        return gcsFromSystem(http, usage, metrics, new UpstreamTargetPolicy(Set.of(), false));
    }

    public static AutoCloseable gcsFromSystem(
            ApacheLlmTransport http,
            JdbcLlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            UpstreamTargetPolicy targets) {
        return start("GCS", http, usage, gcs(RuntimeSettings.getenv(), http, GCS, targets), metrics.gcsExport());
    }

    public static AutoCloseable azureFromSystem(
            ApacheLlmTransport http, JdbcLlmUsageStore usage, PlatformRuntimeMetrics metrics) {
        return azureFromSystem(http, usage, metrics, new UpstreamTargetPolicy(Set.of(), false));
    }

    public static AutoCloseable azureFromSystem(
            ApacheLlmTransport http,
            JdbcLlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            UpstreamTargetPolicy targets) {
        return start("Azure Blob", http, usage, azure(RuntimeSettings.getenv(), targets), metrics.azureBlobExport());
    }

    static LlmUsageExportWorker start(
            String name,
            ApacheLlmTransport http,
            JdbcLlmUsageStore usage,
            TimedWire wire,
            PlatformRuntimeMetrics.UsageExport counters) {
        return wire == null
                ? null
                : new LlmUsageExportWorker(name, http, usage, LlmUsageExportWorker.QUEUE_CAPACITY, wire, counters);
    }

    // Never route the regional AWS credentials to an operator-defined endpoint.
    static TimedWire compatible(Map<String, String> settings, UpstreamTargetPolicy targets) {
        LlmCloudIdentity.enabled(settings, "S3_COMPAT");
        String endpoint = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_ENDPOINT", "");
        String region = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_REGION", "");
        String bucket = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_BUCKET", "");
        var format = LlmUsageObjectFormat.from(settings, "S3_COMPAT", bucket);
        String key = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_ACCESS_KEY_ID", "");
        String secret = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_SECRET_ACCESS_KEY", "");
        String token = settings.getOrDefault("CLEVER_LLM_S3_COMPAT_SESSION_TOKEN", "");
        if (endpoint.isEmpty()
                && region.isEmpty()
                && bucket.isEmpty()
                && key.isEmpty()
                && secret.isEmpty()
                && token.isEmpty()) return null;
        if (!region.matches("[a-z0-9][a-z0-9-]{0,62}")
                || !bucket.matches("[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]")
                || bucket.contains("..")
                || !key.matches("[A-Za-z0-9._-]{3,128}")
                || !secret.matches("[!-~]{8,256}")
                || !token.matches("[A-Za-z0-9/+_.=-]{0,4096}"))
            throw new IllegalArgumentException("Invalid S3-compatible usage settings");
        var origin = httpsOrigin(endpoint);
        return format.objectWire(
                (path, bytes, deadline) -> {
                    URI target = origin.resolve("/" + bucket + path);
                    targets.validate(target.toASCIIString());
                    var headers = LlmS3UsageExporter.signedHeaders(
                            target,
                            bytes,
                            region,
                            key,
                            secret,
                            token.isEmpty() ? null : token,
                            Instant.now(),
                            format.gzip());
                    return new ApacheLlmTransport.Request(target, headers, bytes, NDJSON, "PUT");
                },
                targets);
    }

    private static URI httpsOrigin(String value) {
        if (value.length() <= 2048) {
            try {
                var origin = URI.create(value);
                if ("https".equals(origin.getScheme())
                        && origin.getHost() != null
                        && origin.getRawUserInfo() == null
                        && origin.getRawQuery() == null
                        && origin.getRawFragment() == null
                        && !origin.getRawAuthority().endsWith(":")
                        && (origin.getRawPath().isEmpty() || origin.getRawPath().equals("/"))
                        && origin.getPort() != 0
                        && origin.getPort() <= 65535)
                    return URI.create("https://" + origin.getHost().toLowerCase(Locale.ROOT)
                            + (origin.getPort() < 0 || origin.getPort() == 443 ? "" : ":" + origin.getPort()));
            } catch (IllegalArgumentException ignored) {
                // Parsing diagnostics may include operator-supplied secrets.
            }
        }
        throw new IllegalArgumentException("Usage export endpoint must be an HTTPS origin");
    }

    static TimedWire gcs(Map<String, String> settings, ApacheLlmTransport http, URI origin) {
        return gcs(settings, http, origin, new UpstreamTargetPolicy(Set.of(), false));
    }

    static TimedWire gcs(
            Map<String, String> settings, ApacheLlmTransport http, URI origin, UpstreamTargetPolicy targets) {
        String bucket = settings.getOrDefault("CLEVER_LLM_GCS_BUCKET", "");
        var format = LlmUsageObjectFormat.from(settings, "GCS", bucket);
        String serviceAccount = settings.getOrDefault("CLEVER_LLM_GCS_SERVICE_ACCOUNT_JSON", "");
        String endpoint = settings.getOrDefault("CLEVER_LLM_GCS_ENDPOINT", "");
        boolean customEndpoint = !endpoint.isEmpty();
        boolean cloud = LlmCloudIdentity.enabled(settings, "GCS");
        if (cloud && (customEndpoint || !serviceAccount.isEmpty()))
            throw new IllegalArgumentException(
                    "GCS cloud identity requires a native destination and no explicit credential");
        if (bucket.isEmpty() && serviceAccount.isEmpty() && !customEndpoint && !cloud) return null;
        if (!bucket.matches("[a-z0-9][a-z0-9_.-]{1,61}[a-z0-9]")
                || bucket.contains("..")
                || !GCS.equals(origin) && !VertexLlm.loopback(origin))
            throw new IllegalArgumentException("Invalid GCS usage destination");
        // Only the XML PUT may change hosts. Validate OAuth credentials against the original origin.
        var upload = customEndpoint ? httpsOrigin(endpoint) : origin;
        var access =
                cloud ? new VertexOAuth.StorageAccess(origin) : new VertexOAuth.StorageAccess(serviceAccount, origin);
        return format.objectWire(
                new LlmUsageObjectFormat.Target() {
                    @Override
                    public ApacheLlmTransport.Request request(String path, byte[] bytes, long deadline)
                            throws IOException, InterruptedException {
                        URI target = upload.resolve("/" + bucket + path);
                        if (customEndpoint) targets.validate(target.toASCIIString());
                        var headers = objectHeaders(
                                format.gzip(),
                                Map.of(
                                        "x-goog-if-generation-match",
                                        "0",
                                        "authorization",
                                        "Bearer " + access.authorize(http, deadline)));
                        return new ApacheLlmTransport.Request(target, headers, bytes, NDJSON, "PUT");
                    }

                    @Override
                    public void onUnauthorized() {
                        access.invalidate();
                    }

                    @Override
                    public void close() {
                        access.close();
                    }
                },
                customEndpoint ? targets : null);
    }

    static TimedWire azure(Map<String, String> settings, UpstreamTargetPolicy targets) {
        LlmCloudIdentity.enabled(settings, "AZURE_BLOB");
        String account = settings.getOrDefault("CLEVER_LLM_AZURE_BLOB_ACCOUNT", "");
        String container = settings.getOrDefault("CLEVER_LLM_AZURE_BLOB_CONTAINER", "");
        var format = LlmUsageObjectFormat.from(settings, "AZURE_BLOB", container);
        String secret = settings.getOrDefault("CLEVER_LLM_AZURE_BLOB_ACCOUNT_KEY", "");
        String endpoint = settings.getOrDefault("CLEVER_LLM_AZURE_BLOB_ENDPOINT", "");
        if (account.isEmpty() && container.isEmpty() && secret.isEmpty() && endpoint.isEmpty()) return null;
        if (!account.matches("[a-z0-9]{3,24}")
                || !container.matches("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]")
                || container.contains("--")
                || !secret.matches("[A-Za-z0-9+/]{86}=="))
            throw new IllegalArgumentException("Invalid Azure Blob usage settings");
        var key = new SecretKeySpec(Base64.getDecoder().decode(secret), "HmacSHA256");
        // Keep the public cloud default. Check explicit destinations before signing each batch.
        var origin = endpoint.isEmpty()
                ? URI.create("https://" + account + ".blob.core.windows.net")
                : httpsOrigin(endpoint);
        return format.objectWire(
                (path, bytes, deadline) -> {
                    URI target = origin.resolve("/" + container + path);
                    if (!endpoint.isEmpty()) targets.validate(target.toASCIIString());
                    var headers = azureHeaders(target, bytes, account, key, Instant.now(), format.gzip());
                    return new ApacheLlmTransport.Request(target, headers, bytes, NDJSON, "PUT");
                },
                endpoint.isEmpty() ? null : targets);
    }

    private static Map<String, String> objectHeaders(boolean gzip, Map<String, String> fields) {
        if (!gzip) return fields;
        var headers = new HashMap<>(fields);
        headers.put("content-encoding", "gzip");
        return Map.copyOf(headers);
    }

    static Map<String, String> azureHeaders(URI target, byte[] bytes, String account, SecretKeySpec key, Instant now) {
        return azureHeaders(target, bytes, account, key, now, true);
    }

    static Map<String, String> azureHeaders(
            URI target, byte[] bytes, String account, SecretKeySpec key, Instant now, boolean gzip) {
        String date = HTTP_DATE.format(now);
        try {
            String md5 = Base64.getEncoder()
                    .encodeToString(MessageDigest.getInstance("MD5").digest(bytes));
            // Azure Shared Key requires placeholders for every absent standard header, then sorted x-ms-* headers.
            String canonical = String.join(
                    "\n",
                    "PUT",
                    gzip ? "gzip" : "",
                    "",
                    Integer.toString(bytes.length),
                    md5,
                    NDJSON.getMimeType(),
                    "",
                    "",
                    "",
                    "*",
                    "",
                    "",
                    "x-ms-blob-type:BlockBlob",
                    "x-ms-date:" + date,
                    "x-ms-version:" + AZURE_VERSION,
                    "/" + account + target.getRawPath());
            Mac signer = Mac.getInstance("HmacSHA256");
            signer.init(key);
            String signature =
                    Base64.getEncoder().encodeToString(signer.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
            return objectHeaders(
                    gzip,
                    Map.of(
                            "content-md5",
                            md5,
                            "if-none-match",
                            "*",
                            "x-ms-blob-type",
                            "BlockBlob",
                            "x-ms-date",
                            date,
                            "x-ms-version",
                            AZURE_VERSION,
                            "authorization",
                            "SharedKey " + account + ":" + signature));
        } catch (GeneralSecurityException ignored) {
            throw new IllegalStateException("Azure Blob signing unavailable");
        }
    }
}
