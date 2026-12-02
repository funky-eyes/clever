package icu.funkye.clever.upstream;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.routing.RequestAbortSignal;
import org.apache.hc.core5.ssl.SSLContexts;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

import static java.util.concurrent.TimeUnit.NANOSECONDS;

/** A dedicated direct TLS profile for publicly reachable, explicitly allowed media origins. */
public final class ApacheRemoteMediaClient implements AutoCloseable {
    private static final String IMAGE_SETTING = "CLEVER_LLM_RESPONSES_REMOTE_IMAGE_HOSTS";
    private static final String FILE_SETTING = "CLEVER_LLM_RESPONSES_REMOTE_FILE_HOSTS";

    public enum Kind {
        IMAGE("image/png, image/jpeg, image/webp, image/gif"),
        PDF("application/pdf"),
        WAV("audio/wav, audio/x-wav"),
        MP3("audio/mpeg, audio/mp3");

        final String accept;

        Kind(String accept) {
            this.accept = accept;
        }
    }

    private static final Pattern HOST =
            Pattern.compile("(?i)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)*");
    private static final Set<String> TYPES = Set.of("image/png", "image/jpeg", "image/webp", "image/gif");
    private final Semaphore requests = new Semaphore(16);
    private final Semaphore lookups = new Semaphore(16);
    private final Set<String> imageHosts;
    private final Set<String> fileHosts;
    private final ApacheAsyncHttpTransport transport;
    private final boolean testPort;

    public static ApacheRemoteMediaClient fromSystem(ApacheHttpRuntime runtime, Duration connectTimeout) {
        var imageHosts = hosts(IMAGE_SETTING);
        var fileHosts = hosts(FILE_SETTING);
        if (imageHosts.isEmpty() && fileHosts.isEmpty()) return null;
        var policy = new UpstreamTargetPolicy(Set.of(), false);
        return new ApacheRemoteMediaClient(
                runtime,
                connectTimeout,
                imageHosts,
                fileHosts,
                SSLContexts.createDefault(),
                host -> publicAddress(policy, host),
                false);
    }

    private static Set<String> hosts(String setting) {
        String raw = RuntimeSettings.getenv(setting);
        if (raw == null || raw.isBlank()) return Set.of();
        return Arrays.stream(raw.split(",", -1))
                .map(String::strip)
                .map(host -> host.toLowerCase(Locale.ROOT))
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static Set<String> validateHosts(Set<String> hosts, String setting) {
        if (hosts.size() > 100
                || hosts.stream()
                        .anyMatch(host -> host.length() > 253
                                || !HOST.matcher(host).matches()
                                || host.chars().allMatch(c -> c == '.' || c >= '0' && c <= '9')))
            throw new IllegalArgumentException("Invalid exact hostname in " + setting);
        return Set.copyOf(hosts);
    }

    ApacheRemoteMediaClient(
            ApacheHttpRuntime runtime,
            Duration connectTimeout,
            Set<String> imageHosts,
            Set<String> fileHosts,
            SSLContext tls,
            ApacheAsyncHttpTransport.Lookup lookup,
            boolean testPort) {
        this.imageHosts = validateHosts(imageHosts, IMAGE_SETTING);
        this.fileHosts = validateHosts(fileHosts, FILE_SETTING);
        this.testPort = testPort;
        transport = ApacheAsyncHttpTransport.directPinned(runtime, connectTimeout, tls, host -> {
            if (!lookups.tryAcquire()) throw failed();
            try {
                return lookup.resolve(host);
            } finally {
                lookups.release();
            }
        });
    }

    private static InetAddress publicAddress(UpstreamTargetPolicy policy, String host) {
        var resolved = policy.resolveHostPort(host, 443);
        for (var address : resolved.addresses()) {
            if (address instanceof Inet6Address) {
                byte[] bytes = address.getAddress();
                int prefix = ((bytes[0] & 255) << 8) | (bytes[1] & 255);
                if ((prefix & 0xe000) != 0x2000
                        || prefix == 0x2001 && (bytes[2] & 255) < 2
                        || prefix == 0x2002
                        || prefix == 0x3ffe
                        || prefix == 0x3fff && (bytes[2] & 0xf0) == 0)
                    throw new IllegalArgumentException("Excluded IPv6 media destination");
            }
        }
        return resolved.addresses().getFirst();
    }

    public boolean allows(String value, Kind kind) {
        var hosts = kind == Kind.IMAGE ? imageHosts : fileHosts;
        try {
            URI uri = URI.create(value);
            int port = uri.getPort();
            return value.length() <= 2048
                    && "https".equalsIgnoreCase(uri.getScheme())
                    && uri.getHost() != null
                    && hosts.contains(uri.getHost().toLowerCase(Locale.ROOT))
                    && uri.getRawUserInfo() == null
                    && uri.getRawQuery() == null
                    && uri.getRawFragment() == null
                    && (port == -1 || port == 443 || testPort && port > 0 && port <= 65535);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    public record Media(String type, byte[] bytes) {}

    private static boolean validType(Kind kind, String type) {
        return switch (kind) {
            case IMAGE -> TYPES.contains(type);
            case PDF -> "application/pdf".equals(type);
            case WAV -> "audio/wav".equals(type) || "audio/x-wav".equals(type);
            case MP3 -> "audio/mpeg".equals(type) || "audio/mp3".equals(type);
        };
    }

    public Media fetch(
            String value,
            Kind kind,
            long deadline,
            int maxBytes,
            RequestAbortSignal abort,
            ApacheAsyncHttpTransport.BeforeDispatch recheck)
            throws Exception {
        if (maxBytes <= 0 || !allows(value, kind)) throw failed();
        long nanos = deadline - System.nanoTime();
        if (nanos <= 0 || abort.isAborted() || !requests.tryAcquire()) throw failed();
        try {
            var request = HttpRequest.newBuilder(URI.create(value))
                    .GET()
                    .header("Accept", kind.accept)
                    .build();
            var future = transport.sendAsync(
                    request,
                    null,
                    Duration.ofNanos(nanos),
                    maxBytes,
                    () -> {
                        if (abort.isAborted()) throw failed();
                        try {
                            recheck.check();
                        } catch (Exception rejected) {
                            throw new Rejected(rejected);
                        }
                        if (abort.isAborted()) throw failed();
                    },
                    () -> {});
            if (abort != RequestAbortSignal.NONE) abort.whenAborted().thenRun(() -> future.cancel(true));
            ApacheAsyncHttpTransport.Response response;
            try {
                response = future.get(deadline - System.nanoTime(), NANOSECONDS);
            } catch (ExecutionException e) {
                var cause = e.getCause();
                // An authorization recheck is deliberately kept separate from network errors.
                if (cause instanceof Rejected rejection) throw rejection.failure;
                throw failed();
            } catch (TimeoutException | CancellationException e) {
                throw failed();
            } finally {
                future.cancel(true);
            }
            var types = response.headers().allValues("content-type");
            var encoding = response.headers().allValues("content-encoding");
            String type = types.size() == 1 ? types.getFirst().toLowerCase(Locale.ROOT) : "";
            if (response.statusCode() != 200
                    || !validType(kind, type)
                    || !encoding.isEmpty() && !encoding.equals(java.util.List.of("identity"))
                    || !matches(type, response.body())) throw failed();
            return new Media(type, response.body());
        } finally {
            requests.release();
        }
    }

    private static boolean matches(String type, byte[] bytes) {
        return switch (type) {
            case "application/pdf" -> prefix(bytes, 0, '%', 'P', 'D', 'F', '-');
            case "audio/wav", "audio/x-wav" ->
                prefix(bytes, 0, 'R', 'I', 'F', 'F') && prefix(bytes, 8, 'W', 'A', 'V', 'E');
            case "audio/mpeg", "audio/mp3" ->
                prefix(bytes, 0, 'I', 'D', '3')
                        || bytes.length >= 4
                                && (bytes[0] & 255) == 255
                                && (bytes[1] & 0xe0) == 0xe0
                                && (bytes[1] & 0x18) != 0x08
                                && (bytes[1] & 0x06) != 0;
            case "image/png" -> prefix(bytes, 0, 0x89, 'P', 'N', 'G', 13, 10, 26, 10);
            case "image/jpeg" -> prefix(bytes, 0, 0xff, 0xd8, 0xff);
            case "image/webp" -> prefix(bytes, 0, 'R', 'I', 'F', 'F') && prefix(bytes, 8, 'W', 'E', 'B', 'P');
            case "image/gif" ->
                prefix(bytes, 0, 'G', 'I', 'F', '8', '7', 'a') || prefix(bytes, 0, 'G', 'I', 'F', '8', '9', 'a');
            default -> false;
        };
    }

    private static boolean prefix(byte[] value, int offset, int... signature) {
        if (value.length < offset + signature.length) return false;
        for (int i = 0; i < signature.length; i++) if ((value[offset + i] & 255) != signature[i]) return false;
        return true;
    }

    private static final class Rejected extends IOException {
        private final Exception failure;

        Rejected(Exception failure) {
            super("Remote media dispatch rejected");
            this.failure = failure;
        }
    }

    private static IOException failed() {
        return new IOException("Remote media download failed");
    }

    @Override
    public void close() {
        transport.close();
    }
}
