package icu.funkye.clever.upstream;

import java.io.IOException;
import java.net.http.HttpRequest;
import java.time.Duration;

/** Full-body deadline and size bounds for HTTP exchanges through Apache HttpClient Async. */
@FunctionalInterface
public interface BoundedHttpClient {
    ApacheAsyncHttpTransport.Response exchange(
            HttpRequest request,
            byte[] body,
            Duration deadline,
            int maxBytes,
            ApacheAsyncHttpTransport.BeforeDispatch check,
            Runnable dispatched)
            throws Exception;

    default ApacheAsyncHttpTransport.Response send(HttpRequest request, Duration deadline, int maxBytes)
            throws IOException, InterruptedException {
        return send(request, null, deadline, maxBytes);
    }

    default ApacheAsyncHttpTransport.Response send(HttpRequest request, byte[] body, Duration deadline, int maxBytes)
            throws IOException, InterruptedException {
        try {
            return exchange(request, body, deadline, maxBytes, () -> {}, () -> {});
        } catch (IOException | InterruptedException | RuntimeException failure) {
            throw failure;
        } catch (Exception failure) {
            throw new IOException("HTTP exchange failed", failure);
        }
    }

    static BoundedHttpClient open(ApacheHttpRuntime runtime, Duration connectTimeout) {
        return (runtime == null ? Standalone.RUNTIME : runtime).boundedClient(connectTimeout);
    }

    static boolean isResponseLimitFailure(Throwable failure) {
        return ApacheAsyncHttpTransport.isResponseLimitFailure(failure);
    }

    final class Standalone {
        private static final ApacheHttpRuntime RUNTIME = new ApacheHttpRuntime();

        private Standalone() {}
    }
}
