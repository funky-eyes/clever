package icu.funkye.clever.observability;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Environment-backed, dependency-free tracing settings for the optional OTLP/HTTP exporter. */
public record TelemetrySettings(
        boolean enabled,
        URI tracesEndpoint,
        String serviceName,
        double sampleRatio,
        int queueCapacity,
        int batchSize,
        Duration flushInterval,
        Duration exportTimeout,
        int maxRequestBytes,
        int maxResponseBytes,
        boolean gzip,
        Map<String, String> headers) {

    private static final URI DEFAULT_ENDPOINT = URI.create("http://localhost:4318/v1/traces");

    public TelemetrySettings {
        Objects.requireNonNull(tracesEndpoint, "tracesEndpoint");
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(flushInterval, "flushInterval");
        Objects.requireNonNull(exportTimeout, "exportTimeout");
        headers = Map.copyOf(Objects.requireNonNull(headers, "headers"));
        validateEndpoint(tracesEndpoint);
        serviceName = serviceName.trim();
        if (serviceName.isEmpty() || serviceName.length() > 128 || containsControl(serviceName)) {
            throw new IllegalArgumentException("OTel service name must be 1..128 printable characters");
        }
        if (!Double.isFinite(sampleRatio) || sampleRatio < 0.0 || sampleRatio > 1.0) {
            throw new IllegalArgumentException("OTel trace sample ratio must be between 0 and 1");
        }
        if (queueCapacity <= 0 || queueCapacity > 1_000_000) {
            throw new IllegalArgumentException("OTel queue capacity must be between 1 and 1000000");
        }
        if (batchSize <= 0 || batchSize > queueCapacity || batchSize > 4096) {
            throw new IllegalArgumentException("OTel batch size must be between 1 and queue capacity");
        }
        if (flushInterval.isZero()
                || flushInterval.isNegative()
                || flushInterval.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("OTel flush interval must be between 1ms and 1m");
        }
        if (exportTimeout.isZero()
                || exportTimeout.isNegative()
                || exportTimeout.compareTo(Duration.ofMinutes(1)) > 0) {
            throw new IllegalArgumentException("OTel export timeout must be between 1ms and 1m");
        }
        if (maxRequestBytes <= 0 || maxRequestBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("OTel max request bytes must be between 1 and 64MiB");
        }
        if (maxResponseBytes <= 0 || maxResponseBytes > 4 * 1024 * 1024) {
            throw new IllegalArgumentException("OTel max response bytes must be between 1 and 4MiB");
        }
    }

    public static TelemetrySettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static TelemetrySettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        boolean enabled = bool(env, "CLEVER_OTEL_ENABLED", false);
        if (!enabled) {
            return new TelemetrySettings(
                    false,
                    DEFAULT_ENDPOINT,
                    "clever",
                    0.0,
                    8192,
                    256,
                    Duration.ofSeconds(1),
                    Duration.ofSeconds(5),
                    16 * 1024 * 1024,
                    65_536,
                    false,
                    Map.of());
        }
        String protocol =
                first(env, "CLEVER_OTEL_PROTOCOL", "OTEL_EXPORTER_OTLP_TRACES_PROTOCOL", "OTEL_EXPORTER_OTLP_PROTOCOL");
        if (protocol != null && !"http/json".equalsIgnoreCase(protocol)) {
            throw new IllegalArgumentException("Clever's dependency-free OTLP exporter supports only http/json");
        }
        URI endpoint = resolveEndpoint(env);
        String service = first(env, "CLEVER_OTEL_SERVICE_NAME", "OTEL_SERVICE_NAME");
        if (service == null) service = "clever";
        double sampleRatio = decimal(env, "CLEVER_OTEL_TRACE_SAMPLE_RATIO", 1.0);
        int queueCapacity = integer(env, "CLEVER_OTEL_QUEUE_CAPACITY", 8192);
        int batchSize = integer(env, "CLEVER_OTEL_BATCH_SIZE", 256);
        Duration flush = Duration.ofMillis(integer(env, "CLEVER_OTEL_FLUSH_INTERVAL_MS", 1000));
        int timeoutMs = optionalInteger(
                env,
                "CLEVER_OTEL_EXPORT_TIMEOUT_MS",
                optionalInteger(
                        env,
                        "OTEL_EXPORTER_OTLP_TRACES_TIMEOUT",
                        optionalInteger(env, "OTEL_EXPORTER_OTLP_TIMEOUT", 5000)));
        Duration timeout = Duration.ofMillis(timeoutMs);
        int maxRequest = integer(env, "CLEVER_OTEL_MAX_REQUEST_BYTES", 16 * 1024 * 1024);
        int maxResponse = integer(env, "CLEVER_OTEL_MAX_RESPONSE_BYTES", 65_536);
        String compression = first(
                env,
                "CLEVER_OTEL_COMPRESSION",
                "OTEL_EXPORTER_OTLP_TRACES_COMPRESSION",
                "OTEL_EXPORTER_OTLP_COMPRESSION");
        boolean gzip = compression != null && "gzip".equalsIgnoreCase(compression);
        if (compression != null && !("gzip".equalsIgnoreCase(compression) || "none".equalsIgnoreCase(compression))) {
            throw new IllegalArgumentException("OTLP compression must be gzip or none");
        }
        Map<String, String> headers = parseHeaders(
                first(env, "CLEVER_OTEL_HEADERS", "OTEL_EXPORTER_OTLP_TRACES_HEADERS", "OTEL_EXPORTER_OTLP_HEADERS"));
        return new TelemetrySettings(
                enabled,
                endpoint,
                service,
                sampleRatio,
                queueCapacity,
                batchSize,
                flush,
                timeout,
                maxRequest,
                maxResponse,
                gzip,
                headers);
    }

    private static URI resolveEndpoint(Map<String, String> env) {
        String explicit = first(env, "CLEVER_OTEL_TRACES_ENDPOINT", "OTEL_EXPORTER_OTLP_TRACES_ENDPOINT");
        if (explicit != null) return parseUri(explicit);
        String base = nonBlank(env.get("OTEL_EXPORTER_OTLP_ENDPOINT"));
        if (base == null) return DEFAULT_ENDPOINT;
        URI uri = parseUri(base);
        // Query, fragment and userinfo were rejected above, so ASCII-string concatenation preserves any existing
        // percent-encoding instead of accidentally turning %2F into %252F through a multi-argument URI constructor.
        String value = uri.toASCIIString();
        if (!value.endsWith("/")) value += "/";
        return URI.create(value + "v1/traces");
    }

    private static URI parseUri(String value) {
        try {
            return URI.create(value.trim());
        } catch (RuntimeException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java:153", e);
            throw new IllegalArgumentException("Invalid OTel traces endpoint", e);
        }
    }

    private static void validateEndpoint(URI endpoint) {
        String scheme = endpoint.getScheme();
        if (!endpoint.isAbsolute()
                || scheme == null
                || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("OTel traces endpoint must be an absolute http/https URI");
        }
        if (endpoint.getHost() == null || endpoint.getHost().isBlank()) {
            throw new IllegalArgumentException("OTel traces endpoint must contain a host");
        }
        if (endpoint.getRawUserInfo() != null || endpoint.getRawFragment() != null || endpoint.getRawQuery() != null) {
            throw new IllegalArgumentException("OTel traces endpoint must not contain userinfo, query, or fragment");
        }
    }

    private static boolean bool(Map<String, String> env, String name, boolean fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes", "on" -> true;
            case "false", "0", "no", "off" -> false;
            default -> throw new IllegalArgumentException(name + " must be a boolean");
        };
    }

    private static int integer(Map<String, String> env, String name, int fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java:190", e);
            throw new IllegalArgumentException(name + " must be an integer", e);
        }
    }

    private static int optionalInteger(Map<String, String> env, String name, int fallback) {
        return integer(env, name, fallback);
    }

    private static double decimal(Map<String, String> env, String name, double fallback) {
        String value = nonBlank(env.get(name));
        if (value == null) return fallback;
        try {
            return Double.parseDouble(value);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java:206", e);
            throw new IllegalArgumentException(name + " must be a number", e);
        }
    }

    private static String first(Map<String, String> env, String... names) {
        for (String name : names) {
            String value = nonBlank(env.get(name));
            if (value != null) return value;
        }
        return null;
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static Map<String, String> parseHeaders(String encoded) {
        if (encoded == null) return Map.of();
        Map<String, String> headers = new LinkedHashMap<>();
        for (String part : encoded.split(",", -1)) {
            if (part.isBlank()) continue;
            int equals = part.indexOf('=');
            if (equals <= 0) throw new IllegalArgumentException("Invalid OTLP exporter header list");
            if (part.indexOf(';', equals + 1) >= 0) {
                throw new IllegalArgumentException("OTLP exporter header metadata separated by ';' is not supported");
            }
            String name = part.substring(0, equals).trim();
            String lower = name.toLowerCase(Locale.ROOT);
            if (!validHeaderName(name) || isStructuralHeader(lower)) {
                throw new IllegalArgumentException("Invalid or reserved OTLP exporter header: " + name);
            }
            String value;
            try {
                // URLDecoder implements percent-decoding; pre-escape '+' because W3C Baggage does not use
                // application/x-www-form-urlencoded's plus-as-space convention.
                value = URLDecoder.decode(
                        part.substring(equals + 1).trim().replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/observability/TelemetrySettings.java:246", e);
                throw new IllegalArgumentException("Invalid percent-encoding in OTLP exporter header", e);
            }
            if (value.length() > 4096 || containsControl(value)) {
                throw new IllegalArgumentException("Invalid OTLP exporter header value for " + name);
            }
            if (headers.size() >= 32 && !headers.containsKey(lower)) {
                throw new IllegalArgumentException("Too many OTLP exporter headers");
            }
            headers.put(lower, value);
        }
        return Map.copyOf(headers);
    }

    private static boolean validHeaderName(String name) {
        if (name.isEmpty() || name.length() > 128) return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!(Character.isLetterOrDigit(c) || "!#$%&'*+-.^_`|~".indexOf(c) >= 0)) return false;
        }
        return true;
    }

    private static boolean isStructuralHeader(String lower) {
        return switch (lower) {
            case "host", "connection", "content-length", "content-type", "transfer-encoding", "upgrade" -> true;
            default -> false;
        };
    }

    private static boolean containsControl(String value) {
        for (int i = 0; i < value.length(); i++) if (Character.isISOControl(value.charAt(i))) return true;
        return false;
    }
}
