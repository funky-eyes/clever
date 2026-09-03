package icu.funkye.clever.routing;

import icu.funkye.clever.auth.AgentPrincipal;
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
        AgentPrincipal agentPrincipal) {

    public GatewayRequest(String method, String path, String query, Map<String, List<String>> headers,
                          byte[] body, SocketAddress remoteAddress) {
        this(method, path, query, headers, body, remoteAddress, Map.of(), Principal.anonymous(), null);
    }

    public GatewayRequest(String method, String path, String query, Map<String, List<String>> headers,
                          byte[] body, SocketAddress remoteAddress, Map<String, String> pathParams) {
        this(method, path, query, headers, body, remoteAddress, pathParams, Principal.anonymous(), null);
    }

    /** Compatibility constructor retained for existing authenticated call sites. */
    public GatewayRequest(String method, String path, String query, Map<String, List<String>> headers,
                          byte[] body, SocketAddress remoteAddress, Map<String, String> pathParams, Principal principal) {
        this(method, path, query, headers, body, remoteAddress, pathParams, principal, null);
    }

    public GatewayRequest {
        Map<String, List<String>> copiedHeaders = new LinkedHashMap<>();
        headers.forEach((name, values) -> copiedHeaders.put(name.toLowerCase(Locale.ROOT), List.copyOf(values)));
        headers = Collections.unmodifiableMap(copiedHeaders);
        body = body.clone();
        pathParams = Map.copyOf(pathParams);
        principal = principal == null ? Principal.anonymous() : principal;
    }

    public GatewayRequest withPathParams(Map<String, String> params) {
        return new GatewayRequest(method, path, query, headers, body, remoteAddress, params, principal, agentPrincipal);
    }

    public GatewayRequest withPrincipal(Principal value) {
        return new GatewayRequest(method, path, query, headers, body, remoteAddress, pathParams, value, agentPrincipal);
    }

    public GatewayRequest withAgentPrincipal(AgentPrincipal value) {
        return new GatewayRequest(method, path, query, headers, body, remoteAddress, pathParams, principal, value);
    }

    /** Action permission is the intersection of human and optional agent credentials. */
    public boolean hasPermission(String permission) {
        return principal.hasPermission(permission)
                && (agentPrincipal == null || agentPrincipal.hasPermission(permission));
    }

    /** Team-scoped action permission is also constrained by the agent credential's team scope. */
    public boolean hasPermission(String permission, String teamId) {
        return principal.hasPermission(permission, teamId)
                && (agentPrincipal == null
                    || (agentPrincipal.hasPermission(permission) && agentPrincipal.allowsTeam(teamId)));
    }

    public String header(String name) {
        List<String> values = headers.get(name.toLowerCase(Locale.ROOT));
        return values == null || values.isEmpty() ? null : values.getFirst();
    }
    public List<String> headerValues(String name) { List<String> values = headers.get(name.toLowerCase(Locale.ROOT)); return values == null ? List.of() : values; }
    public String pathParam(String name) { return pathParams.get(name); }
    public String queryParam(String name) { List<String> values = queryParams().get(name); return values == null || values.isEmpty() ? null : values.getFirst(); }
    public Map<String, List<String>> queryParams() {
        if (query == null || query.isBlank()) return Map.of();
        Map<String, List<String>> result = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('='); String key = decode(eq < 0 ? pair : pair.substring(0, eq)); String value = decode(eq < 0 ? "" : pair.substring(eq + 1));
            result.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
        }
        Map<String, List<String>> frozen = new LinkedHashMap<>(); result.forEach((key, value) -> frozen.put(key, List.copyOf(value))); return Collections.unmodifiableMap(frozen);
    }
    public String bodyUtf8() { return new String(body, StandardCharsets.UTF_8); }
    private static String decode(String value) { return URLDecoder.decode(value, StandardCharsets.UTF_8); }
}
