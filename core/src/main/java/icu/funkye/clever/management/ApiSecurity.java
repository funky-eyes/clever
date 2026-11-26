package icu.funkye.clever.management;

import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayResponse;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Shared authentication wrapper for versioned control-plane APIs. */
public final class ApiSecurity {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    private ApiSecurity() {}

    public static GatewayHandler authenticated(AuthService auth, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ApiSecurity.java:27", e);
                return unauthorized(e.getMessage());
            }
            if (!principal.authenticated()) return unauthorized("Authentication required");
            try {
                return delegate.handle(request.withPrincipal(principal));
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ApiSecurity.java:35", e);
                return error(400, e.getMessage());
            } catch (SecurityException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ApiSecurity.java:39", e);
                return error(403, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/management/ApiSecurity.java:43", e);
                return error(500, "Request failed");
            }
        };
    }

    public static GatewayHandler permission(AuthService auth, String permission, GatewayHandler delegate) {
        return authenticated(auth, request -> {
            if (!request.principal().hasPermission(permission)) {
                return error(403, "Missing permission: " + permission);
            }
            return delegate.handle(request);
        });
    }

    /** Global-only gate for control-plane resources that have no team-addressable scope. */
    public static GatewayHandler globalPermission(AuthService auth, String permission, GatewayHandler delegate) {
        return authenticated(auth, request -> {
            if (!request.principal().hasGlobalPermission(permission)) {
                return error(403, "Missing global permission: " + permission);
            }
            return delegate.handle(request);
        });
    }

    public static GatewayResponse error(int status, String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "error" : message);
        return GatewayResponse.json(status, body.toString());
    }

    public static GatewayResponse unauthorized(String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("detail", message == null ? "Authentication required" : message);
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type",
                        "application/json; charset=utf-8",
                        "www-authenticate",
                        "Bearer realm=\"clever\""),
                body.toString().getBytes(StandardCharsets.UTF_8));
    }
}
