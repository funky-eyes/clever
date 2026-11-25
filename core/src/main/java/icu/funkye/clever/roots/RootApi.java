package icu.funkye.clever.roots;

import icu.funkye.clever.audit.AuditAction;
import icu.funkye.clever.audit.AuditTrailService;
import icu.funkye.clever.audit.ManagementAuditSupport;
import icu.funkye.clever.auth.AuthService;
import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.management.ApiSecurity;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.Set;

/** Root management API. Root state is intentionally process-local in v1.0.7 semantics. */
public final class RootApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private final AuthService auth;
    private final RootService roots;
    private final AuditTrailService audit;

    public RootApi(AuthService auth, RootService roots) {
        this(auth, roots, null);
    }

    public RootApi(AuthService auth, RootService roots, AuditTrailService audit) {
        this.auth = auth;
        this.roots = roots;
        this.audit = audit;
    }

    public void register(Router router) {
        router.get("/roots", secure(this::list));
        router.post("/roots", secure(AuditAction.CREATE, this::create));
        router.get("/roots/{*root_uri}", secure(this::get));
        router.put("/roots/{*root_uri}", secure(AuditAction.UPDATE, this::update));
        router.patch("/roots/{*root_uri}", secure(AuditAction.UPDATE, this::update));
        router.delete("/roots/{*root_uri}", secure(AuditAction.DELETE, this::remove));
    }

    private GatewayHandler secure(GatewayHandler delegate) {
        return secure(null, delegate);
    }

    private GatewayHandler secure(AuditAction auditAction, GatewayHandler delegate) {
        return request -> {
            Principal principal;
            try {
                principal = auth.authenticate(request);
            } catch (AuthenticationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootApi.java:59", e);
                return ApiSecurity.unauthorized(e.getMessage());
            }
            // Roots can expose filesystem/network trust boundaries. Until a dedicated roots.* matrix exists,
            // fail closed to an unrestricted interactive platform administrator; API tokens never manage roots.
            GatewayRequest authenticated = request.withPrincipal(principal);
            if (!principal.managementSession() || !principal.adminBypass()) {
                GatewayResponse denied =
                        ApiSecurity.error(403, "Unrestricted interactive platform administrator required");
                ManagementAuditSupport.record(audit, authenticated, auditAction, "root", "platform_admin", denied);
                return denied;
            }
            GatewayResponse response;
            try {
                response = delegate.handle(authenticated);
            } catch (RootService.RootNotFoundException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootApi.java:76", e);
                response = ApiSecurity.error(404, "Root not found");
            } catch (RootValidationException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootApi.java:80", e);
                ObjectNode body = JSON.createObjectNode();
                body.put("detail", "Root URI rejected by policy");
                body.put("reason_code", e.reasonCode());
                response = GatewayResponse.json(400, body.toString());
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootApi.java:87", e);
                response = ApiSecurity.error(400, e.getMessage());
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/roots/RootApi.java:91", e);
                response = ApiSecurity.error(500, "Root operation failed");
            }
            ManagementAuditSupport.record(audit, authenticated, auditAction, "root", "platform_admin", response);
            return response;
        };
    }

    private GatewayResponse list(GatewayRequest request) {
        ArrayNode response = JSON.createArrayNode();
        roots.list().forEach(r -> response.add(json(r)));
        return GatewayResponse.json(200, response.toString());
    }

    private GatewayResponse create(GatewayRequest request) throws Exception {
        ObjectNode body = strictObject(request, Set.of("uri", "name"));
        RootRecord root = roots.add(requiredText(body, "uri"), nullableText(body, "name"));
        return GatewayResponse.json(201, json(root).toString());
    }

    private GatewayResponse get(GatewayRequest request) {
        return GatewayResponse.json(
                200, json(roots.get(request.pathParam("root_uri"))).toString());
    }

    private GatewayResponse update(GatewayRequest request) throws Exception {
        ObjectNode body = strictObject(request, Set.of("name"));
        return GatewayResponse.json(
                200,
                json(roots.update(request.pathParam("root_uri"), nullableText(body, "name")))
                        .toString());
    }

    private GatewayResponse remove(GatewayRequest request) {
        roots.remove(request.pathParam("root_uri"));
        return GatewayResponse.empty(204);
    }

    private static ObjectNode json(RootRecord root) {
        ObjectNode node = JSON.createObjectNode();
        node.put("uri", root.uri());
        if (root.name() == null) node.putNull("name");
        else node.put("name", root.name());
        return node;
    }

    private static ObjectNode strictObject(GatewayRequest request, Set<String> allowed) throws Exception {
        JsonNode parsed = JSON.readTree(request.body());
        if (!(parsed instanceof ObjectNode body)) throw new IllegalArgumentException("JSON object body required");
        HashSet<String> unknown = new HashSet<>();
        body.propertyNames().iterator().forEachRemaining(name -> {
            if (!allowed.contains(name)) unknown.add(name);
        });
        if (!unknown.isEmpty()) throw new IllegalArgumentException("Unknown fields: " + String.join(",", unknown));
        return body;
    }

    private static String requiredText(JsonNode body, String field) {
        String v = nullableText(body, field);
        if (v == null || v.isBlank()) throw new IllegalArgumentException(field + " is required");
        return v;
    }

    private static String nullableText(JsonNode body, String field) {
        JsonNode v = body.get(field);
        if (v == null || v.isNull()) return null;
        if (!v.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        return v.asText();
    }
}
