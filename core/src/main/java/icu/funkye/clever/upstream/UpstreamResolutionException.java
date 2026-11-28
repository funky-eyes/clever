package icu.funkye.clever.upstream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.util.Locale;

/** Server-side failure raised when DNS cannot resolve an outbound target. */
public final class UpstreamResolutionException extends IllegalArgumentException {
    private static final Logger LOG = LoggerFactory.getLogger(UpstreamResolutionException.class);

    private final String address;

    private UpstreamResolutionException(String address, Throwable cause) {
        super("Upstream host could not be resolved", cause);
        this.address = address;
        LOG.error("DNS resolution failed for outbound address={}", address, cause);
    }

    public String address() {
        return address;
    }

    public static UpstreamResolutionException forUri(URI uri, Throwable cause) {
        String scheme = uri.getScheme() == null ? "unknown" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost();
        if (host == null || host.isBlank()) host = "unknown";
        if (host.indexOf(':') >= 0 && !(host.startsWith("[") && host.endsWith("]"))) host = "[" + host + "]";
        int port = uri.getPort();
        if (port < 0) port = "https".equals(scheme) ? 443 : 80;
        return new UpstreamResolutionException(scheme + "://" + host + ":" + port, cause);
    }

    public static UpstreamResolutionException forHostPort(String host, int port, Throwable cause) {
        String safeHost = host == null || host.isBlank() ? "unknown" : host;
        if (safeHost.indexOf(':') >= 0 && !(safeHost.startsWith("[") && safeHost.endsWith("]"))) {
            safeHost = "[" + safeHost + "]";
        }
        return new UpstreamResolutionException(safeHost + ":" + port, cause);
    }

    public static UpstreamResolutionException forUnknownHost(String host, Throwable cause) {
        String safeHost = host == null || host.isBlank() ? "unknown" : host;
        safeHost = safeHost.replaceAll("[\\p{Cc}]", "?");
        if (safeHost.length() > 256) safeHost = safeHost.substring(0, 256);
        return new UpstreamResolutionException(safeHost, cause);
    }
}
