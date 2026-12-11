package icu.funkye.clever.auth;

import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/** Context Forge-compatible public password recovery endpoints. */
public final class PasswordResetApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Map<String, String> NO_STORE = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private final PasswordResetService service;

    public PasswordResetApi(PasswordResetService service) {
        this.service = Objects.requireNonNull(service, "service");
    }

    public void register(Router router) {
        register(router, SecurityAuditService.disabled());
    }

    public void register(Router router, SecurityAuditService securityAudit) {
        router.post("/auth/email/forgot-password", request -> forgot(request, securityAudit));
        router.get("/auth/email/reset-password/{token}", this::inspect);
        router.post("/auth/email/reset-password/{token}", this::complete);
    }

    GatewayResponse forgot(GatewayRequest request) {
        return forgot(request, SecurityAuditService.disabled());
    }

    private GatewayResponse forgot(GatewayRequest request, SecurityAuditService securityAudit) {
        try {
            JsonNode body = JSON.readTree(request.body());
            if (body == null || !body.isObject() || !body.path("email").isTextual())
                return error(400, "email is required");
            PasswordResetService.RequestResult result =
                    service.request(body.path("email").asText());
            if (result.rateLimited()) {
                securityAudit.record(Operation.PASSWORD_RESET, Outcome.QUOTA_EXCEEDED);
                return new GatewayResponse(
                        429,
                        Map.of(
                                "content-type",
                                "application/json; charset=utf-8",
                                "cache-control",
                                "no-store",
                                "pragma",
                                "no-cache",
                                "retry-after",
                                Long.toString(result.retryAfterSeconds())),
                        json(false, "Too many password reset requests; try again later"));
            }
            return new GatewayResponse(
                    200,
                    NO_STORE,
                    JSON.createObjectNode()
                            .put("success", true)
                            .put("message", "If this email is registered, you will receive a reset link.")
                            .toString()
                            .getBytes(StandardCharsets.UTF_8));
        } catch (PasswordResetService.DisabledException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:63", e);
            return error(403, "Password reset is disabled");
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:67", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:71", e);
            return error(500, "Password reset service unavailable");
        }
    }

    GatewayResponse inspect(GatewayRequest request) {
        try {
            PasswordResetStore.Inspection inspection = service.inspect(request.pathParam("token"));
            return switch (inspection.state()) {
                case VALID ->
                    new GatewayResponse(
                            200,
                            NO_STORE,
                            JSON.createObjectNode()
                                    .put("valid", true)
                                    .put("message", "Reset token is valid")
                                    .put(
                                            "expires_at",
                                            Instant.ofEpochMilli(inspection.expiresAtEpochMillis())
                                                    .toString())
                                    .toString()
                                    .getBytes(StandardCharsets.UTF_8));
                case EXPIRED -> error(410, "Password reset token has expired");
                case USED, STALE, INVALID -> error(400, "Password reset token is invalid or has already been used");
            };
        } catch (PasswordResetService.DisabledException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:98", e);
            return error(403, "Password reset is disabled");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:102", e);
            return error(500, "Password reset service unavailable");
        }
    }

    GatewayResponse complete(GatewayRequest request) {
        char[] replacement = null;
        char[] confirmation = null;
        try {
            JsonNode body = JSON.readTree(request.body());
            if (body == null || !body.isObject() || !body.path("new_password").isTextual())
                return error(400, "new_password is required");
            replacement = body.path("new_password").asText().toCharArray();
            if (body.has("confirm_password")) {
                if (!body.path("confirm_password").isTextual()) return error(400, "confirm_password must be a string");
                confirmation = body.path("confirm_password").asText().toCharArray();
                if (!Arrays.equals(replacement, confirmation))
                    return error(400, "new_password and confirm_password must match");
            }
            PasswordResetStore.Completion result = service.complete(request.pathParam("token"), replacement);
            return switch (result) {
                case COMPLETED ->
                    new GatewayResponse(
                            200,
                            NO_STORE,
                            JSON.createObjectNode()
                                    .put("success", true)
                                    .put("message", "Password reset successfully")
                                    .toString()
                                    .getBytes(StandardCharsets.UTF_8));
                case EXPIRED -> error(410, "Password reset token has expired");
                case USED, STALE, INVALID -> error(400, "Password reset token is invalid or has already been used");
            };
        } catch (PasswordResetService.DisabledException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:137", e);
            return error(403, "Password reset is disabled");
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:141", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java:145", e);
            return error(500, "Password reset service unavailable");
        } finally {
            if (replacement != null) Arrays.fill(replacement, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    private static GatewayResponse error(int status, String detail) {
        return new GatewayResponse(
                status,
                NO_STORE,
                JSON.createObjectNode().put("detail", detail).toString().getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] json(boolean success, String detail) {
        return JSON.createObjectNode()
                .put("success", success)
                .put("detail", detail)
                .toString()
                .getBytes(StandardCharsets.UTF_8);
    }
}
