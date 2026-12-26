package icu.funkye.clever.llm;

import icu.funkye.clever.upstream.ApacheAsyncHttpTransport;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.BoundedHttpClient;
import org.apache.hc.core5.ssl.SSLContexts;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Map;

/** One exporter worker owns its direct transport for fixed link-local metadata services. */
final class LlmCloudIdentity implements AutoCloseable {
    private ApacheAsyncHttpTransport direct;

    static boolean enabled(Map<String, String> settings, String sink) {
        String key = "CLEVER_LLM_" + sink + "_AUTH_MODE";
        String mode = settings.getOrDefault(key, "credential_ref");
        if (mode.equals("credential_ref")) return false;
        if (mode.equals("cloud_identity") && (sink.equals("S3") || sink.equals("GCS"))) return true;
        throw new IllegalArgumentException("Unsupported " + key);
    }

    static Duration remaining(long deadline) throws HttpTimeoutException {
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0) throw new HttpTimeoutException("Cloud identity deadline exceeded");
        return Duration.ofNanos(nanos);
    }

    ApacheLlmTransport.Response metadata(HttpRequest request, long deadline) throws IOException, InterruptedException {
        // Metadata requests must not traverse the JVM proxy or inherit upload credentials.
        if (direct == null)
            direct = new ApacheAsyncHttpTransport(
                    1, Duration.ofSeconds(2), SSLContexts.createSystemDefault(), null, false);
        BoundedHttpClient client = direct::send;
        var response = client.send(request, remaining(deadline), 32768);
        return new ApacheLlmTransport.Response(response.statusCode(), response.headers(), response.body());
    }

    @Override
    public void close() {
        if (direct != null) direct.close();
    }
}
