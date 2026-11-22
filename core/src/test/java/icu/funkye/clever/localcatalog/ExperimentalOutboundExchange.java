package icu.funkye.clever.localcatalog;

import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Protocol-neutral request, response and final permit for the isolated experiment. */
final class ExperimentalOutboundExchange {
    private ExperimentalOutboundExchange() {}

    /** Must perform only non-blocking in-memory validity/generation checks. */
    @FunctionalInterface
    interface NonBlockingPermit {
        void check() throws Exception;
    }

    record Request(
            InetSocketAddress peer,
            String authority,
            String method,
            String path,
            Map<String, List<String>> headers,
            byte[] body,
            Duration deadline,
            int maxRequestBytes,
            int maxResponseBytes,
            boolean tls) {
        Request(
                InetSocketAddress peer,
                String authority,
                String method,
                String path,
                Map<String, List<String>> headers,
                byte[] body,
                Duration deadline,
                int maxRequestBytes,
                int maxResponseBytes) {
            this(peer, authority, method, path, headers, body, deadline, maxRequestBytes, maxResponseBytes, false);
        }

        Request {
            Objects.requireNonNull(peer);
            Objects.requireNonNull(authority);
            Objects.requireNonNull(method);
            Objects.requireNonNull(path);
            Objects.requireNonNull(headers);
            Objects.requireNonNull(body);
            Objects.requireNonNull(deadline);
            if (peer.isUnresolved()
                    || peer.getPort() < 1
                    || authority.isBlank()
                    || !path.startsWith("/")
                    || deadline.isNegative()
                    || deadline.isZero()
                    || maxRequestBytes < 0
                    || body.length > maxRequestBytes
                    || maxResponseBytes < 1) {
                throw new IllegalArgumentException("Invalid experimental HTTP/1 request");
            }
            for (int index = 0; index < path.length(); index++) {
                char character = path.charAt(index);
                if (character <= 0x20 || character == 0x7f || character == '#') {
                    throw new IllegalArgumentException("Invalid experimental request target");
                }
            }
            Map<String, List<String>> copy = new LinkedHashMap<>();
            headers.forEach((name, values) -> {
                String lower = name.toLowerCase(Locale.ROOT);
                if (Set.of("host", "connection", "content-length", "transfer-encoding", "upgrade")
                        .contains(lower)) {
                    throw new IllegalArgumentException("Protected experimental request header");
                }
                copy.put(name, List.copyOf(values));
            });
            headers = Map.copyOf(copy);
            body = body.clone();
            if (tls) tlsHost(authority, peer.getPort());
        }

        String tlsHost() {
            return tlsHost(authority, peer.getPort());
        }

        private static String tlsHost(String authority, int peerPort) {
            URI uri;
            try {
                uri = URI.create("https://" + authority);
            } catch (IllegalArgumentException invalid) {
                throw new IllegalArgumentException("Invalid experimental TLS authority");
            }
            if (uri.getHost() == null
                    || uri.getUserInfo() != null
                    || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null
                    || uri.getRawFragment() != null
                    || (uri.getPort() == -1 ? 443 : uri.getPort()) != peerPort) {
                throw new IllegalArgumentException("Invalid experimental TLS authority");
            }
            String host = uri.getHost();
            return host.startsWith("[") ? host.substring(1, host.length() - 1) : host;
        }

        @Override
        public byte[] body() {
            return body.clone();
        }

        int bodySize() {
            return body.length;
        }
    }

    record Response(int status, Map<String, List<String>> headers, byte[] body) {
        Response {
            Map<String, List<String>> copy = new LinkedHashMap<>();
            headers.forEach((name, values) -> copy.put(name, List.copyOf(values)));
            headers = Map.copyOf(copy);
            body = body.clone();
        }

        @Override
        public byte[] body() {
            return body.clone();
        }
    }
}
