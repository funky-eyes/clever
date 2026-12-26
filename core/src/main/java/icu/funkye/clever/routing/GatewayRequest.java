package icu.funkye.clever.routing;

import icu.funkye.clever.auth.Principal;

import java.net.SocketAddress;
import java.net.URLDecoder;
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
        byte[] body,
        SocketAddress remoteAddress,
        Map<String, String> pathParams,
        Principal principal,
        RequestAbortSignal requestAborted,
        String rawPath,
        List<String> transportForwardedFor,
        List<String> transportHosts) {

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
        Map<String, List<String>> combinedHeaders = new LinkedHashMap<>();
        headers.forEach((name, values) -> combinedHeaders
                .computeIfAbsent(name.toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
                .addAll(values));
        Map<String, List<String>> copiedHeaders = new LinkedHashMap<>();
        combinedHeaders.forEach((name, values) -> copiedHeaders.put(name, List.copyOf(values)));
        headers = Collections.unmodifiableMap(copiedHeaders);
        // Header transforms must not change the transport values used for source authorization.
        transportForwardedFor = transportForwardedFor == null
                ? headers.getOrDefault("x-forwarded-for", List.of())
                : List.copyOf(transportForwardedFor);
        transportHosts = transportHosts == null ? headers.getOrDefault("host", List.of()) : List.copyOf(transportHosts);
        rawPath = rawPath == null ? path : rawPath;
        body = body.clone();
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
                body,
                remoteAddress,
                Map.of(),
                principal,
                requestAborted,
                canonicalPath,
                transportForwardedFor,
                transportHosts);
    }

    public GatewayRequest withPathParams(Map<String, String> params) {
        return new GatewayRequest(
                method,
                path,
                query,
                headers,
                body,
                remoteAddress,
                params,
                principal,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts);
    }

    public GatewayRequest withPrincipal(Principal value) {
        return new GatewayRequest(
                method,
                path,
                query,
                headers,
                body,
                remoteAddress,
                pathParams,
                value,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts);
    }

    public GatewayRequest withHeaders(Map<String, List<String>> value) {
        return new GatewayRequest(
                method,
                path,
                query,
                value,
                body,
                remoteAddress,
                pathParams,
                principal,
                requestAborted,
                rawPath,
                transportForwardedFor,
                transportHosts);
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
        return new String(body, StandardCharsets.UTF_8);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, StandardCharsets.UTF_8);
    }
}
