package icu.funkye.clever.routing;

import icu.funkye.clever.auth.Principal;

import java.net.SocketAddress;
import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public record GatewayRequest(
        String method,
        String path,
        String query,
        Map<String, List<String>> headers,
        SocketAddress remoteAddress,
        Map<String, String> pathParams,
        Principal principal,
        RequestAbortSignal requestAborted,
        String rawPath,
        List<String> transportForwardedFor,
        List<String> transportHosts,
        Body payload) {

    /** Only these sources may create the request-owned array. No caller can supply an aliased result. */
    public sealed interface Body {
        byte[] copy();

        /** The source buffers need to remain valid only until the request constructor returns. */
        static Body fromBuffer(ByteBuffer buffer) {
            return new Segment(buffer);
        }

        static Body fromBuffers(ByteBuffer[] buffers) {
            return new Segments(buffers);
        }
    }

    private record Bytes(byte[] data) implements Body {
        @Override
        public byte[] copy() {
            return data.clone();
        }
    }

    private record Segment(ByteBuffer buffer) implements Body {
        @Override
        public byte[] copy() {
            byte[] result = new byte[buffer.remaining()];
            buffer.get(buffer.position(), result, 0, result.length);
            return result;
        }
    }

    private record Segments(ByteBuffer[] buffers) implements Body {
        @Override
        public byte[] copy() {
            int length = 0;
            for (var buffer : buffers) length = Math.addExact(length, buffer.remaining());
            byte[] result = new byte[length];
            int offset = 0;
            for (var buffer : buffers) {
                int count = buffer.remaining();
                buffer.get(buffer.position(), result, offset, count);
                offset += count;
            }
            return result;
        }
    }

    public byte[] body() {
        return ((Bytes) payload).data();
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress,
            Map<String, String> pathParams,
            Principal principal,
            RequestAbortSignal requestAborted,
            String rawPath,
            List<String> transportForwardedFor,
            List<String> transportHosts) {
        this(
                method,
                path,
                query,
                headers,
                remoteAddress,
                pathParams,
                principal,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts,
                new Bytes(body));
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress,
            Map<String, String> pathParams,
            Principal principal,
            RequestAbortSignal requestAborted,
            String rawPath) {
        this(
                method,
                path,
                query,
                headers,
                body,
                remoteAddress,
                pathParams,
                principal,
                requestAborted,
                rawPath,
                null,
                null);
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress) {
        this(method, path, query, headers, body, remoteAddress, Map.of(), Principal.anonymous());
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress,
            Map<String, String> pathParams) {
        this(method, path, query, headers, body, remoteAddress, pathParams, Principal.anonymous());
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress,
            Map<String, String> pathParams,
            Principal principal) {
        this(method, path, query, headers, body, remoteAddress, pathParams, principal, RequestAbortSignal.NONE);
    }

    public GatewayRequest(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            byte[] body,
            SocketAddress remoteAddress,
            Map<String, String> pathParams,
            Principal principal,
            RequestAbortSignal requestAborted) {
        this(
                method,
                path,
                query,
                headers,
                body,
                remoteAddress,
                pathParams,
                principal,
                requestAborted,
                path,
                null,
                null);
    }

    public GatewayRequest {
        // Different-cased spellings of one HTTP field name are still the same field.
        // Never overwrite an earlier spelling: doing so hides duplicate Authorization,
        // Host, Origin or MCP-Param values from the downstream singleton guards.
        Map<String, List<String>> combinedHeaders = LinkedHashMap.newLinkedHashMap(headers.size());
        headers.forEach((name, values) ->
                combinedHeaders.merge(name.toLowerCase(Locale.ROOT), List.copyOf(values), (prior, more) -> {
                    // Only a casing collision needs a mutable list. Both inputs are already detached.
                    var joined = prior instanceof ArrayList<?> ? prior : new ArrayList<>(prior);
                    joined.addAll(more);
                    return joined;
                }));
        combinedHeaders.replaceAll((name, values) -> List.copyOf(values));
        headers = Collections.unmodifiableMap(combinedHeaders);
        // Header transforms must not change the transport values used for source authorization.
        transportForwardedFor = transportForwardedFor == null
                ? headers.getOrDefault("x-forwarded-for", List.of())
                : List.copyOf(transportForwardedFor);
        transportHosts = transportHosts == null ? headers.getOrDefault("host", List.of()) : List.copyOf(transportHosts);
        rawPath = rawPath == null ? path : rawPath;
        payload = new Bytes(payload.copy());
        pathParams = Map.copyOf(pathParams);
        principal = principal == null ? Principal.anonymous() : principal;
        requestAborted = requestAborted == null ? RequestAbortSignal.NONE : requestAborted;
    }

    GatewayRequest withRoutedPath(String canonicalPath) {
        return new GatewayRequest(
                method,
                canonicalPath,
                query,
                headers,
                remoteAddress,
                Map.of(),
                principal,
                requestAborted,
                canonicalPath,
                transportForwardedFor,
                transportHosts,
                payload);
    }

    public GatewayRequest withPathParams(Map<String, String> params) {
        return new GatewayRequest(
                method,
                path,
                query,
                headers,
                remoteAddress,
                params,
                principal,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts,
                payload);
    }

    public GatewayRequest withPrincipal(Principal value) {
        return new GatewayRequest(
                method,
                path,
                query,
                headers,
                remoteAddress,
                pathParams,
                value,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts,
                payload);
    }

    public GatewayRequest withHeaders(Map<String, List<String>> value) {
        return new GatewayRequest(
                method,
                path,
                query,
                value,
                remoteAddress,
                pathParams,
                principal,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts,
                payload);
    }

    public String header(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    public List<String> headerValues(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null ? List.of() : values;
    }

    public String pathParam(String name) {
        return pathParams.get(name);
    }

    public String queryParam(String name) {
        List<String> values = queryParams().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    public Map<String, List<String>> queryParams() {
        if (query == null || query.isBlank()) return Map.of();
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String key = decode(eq < 0 ? pair : pair.substring(0, eq));
            String value = decode(eq < 0 ? "" : pair.substring(eq + 1));
            result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
        }
        Map<String, List<String>> frozen = new LinkedHashMap<>();
        result.forEach((key, value) -> frozen.put(key, List.copyOf(value)));
        return Collections.unmodifiableMap(frozen);
    }

    public String bodyUtf8() {
        return new String(body(), StandardCharsets.UTF_8);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
