package icu.funkye.clever.server;

/** Defines transport-adapter metadata that must never become application-controlled request headers. */
final class TransportHeaderPolicy {
    private static final String NETTY_HTTP2_EXTENSION_PREFIX = "x-http2-";

    private TransportHeaderPolicy() {}

    static boolean exposeToApplication(String lowerCaseHeaderName) {
        return lowerCaseHeaderName != null && !lowerCaseHeaderName.startsWith(NETTY_HTTP2_EXTENSION_PREFIX);
    }
}
