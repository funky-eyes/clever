package icu.funkye.clever.audit;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.routing.GatewayHandler;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Records terminal security outcomes using only fixed, low-cardinality fields. */
public final class SecurityAuditService {
    private static final SecurityAuditService DISABLED = new SecurityAuditService(null, false, false);

    public enum Operation {
        LOCAL_LOGIN,
        LOCAL_SESSION,
        MCP,
        APPBRIDGE,
        A2A,
        LLM
    }

    public enum Outcome {
        LOGIN_SUCCEEDED("authentication", 200),
        CREDENTIAL_REJECTED("authentication", 401),
        ACCESS_DENIED("authorization", 403),
        QUOTA_EXCEEDED("rate_limit", 429),
        BUDGET_EXCEEDED("rate_limit", 429);

        private final String category;
        private final int status;

        Outcome(String category, int status) {
            this.category = category;
            this.status = status;
        }
    }

    private final DataPlaneAuditService queue;
    private final boolean enabled;
    private final boolean loginSuccess;

    public SecurityAuditService(DataPlaneAuditService queue, boolean enabled, boolean loginSuccess) {
        this.queue = enabled ? Objects.requireNonNull(queue) : queue;
        this.enabled = enabled;
        this.loginSuccess = loginSuccess;
    }

    public static SecurityAuditService disabled() {
        return DISABLED;
    }

    public static SecurityAuditService fromSystem(DataPlaneAuditService queue) {
        String enabled = "CLEVER_SECURITY_AUDIT_ENABLED";
        String loginSuccess = "CLEVER_SECURITY_AUDIT_LOGIN_SUCCESS";
        return new SecurityAuditService(
                queue,
                DataPlaneAuditSettings.parseBooleanSetting(enabled, RuntimeSettings.getenv(enabled), false),
                DataPlaneAuditSettings.parseBooleanSetting(loginSuccess, RuntimeSettings.getenv(loginSuccess), false));
    }

    /** For routes whose HTTP 401 always represents ingress credential rejection. */
    public GatewayHandler authentication(Operation operation, GatewayHandler handler) {
        if (!enabled) return handler;
        return request -> {
            var response = handler.handle(request);
            if (response != null) {
                if (response.status() == 401) record(operation, Outcome.CREDENTIAL_REJECTED);
                if (operation == Operation.LOCAL_LOGIN && response.status() == 200)
                    record(operation, Outcome.LOGIN_SUCCEEDED);
            }
            return response;
        };
    }

    public void record(Operation operation, Outcome outcome) {
        if (!enabled || (outcome == Outcome.LOGIN_SUCCEEDED && !loginSuccess)) return;
        queue.enqueueSecurity(() -> {
            String reason = outcome.name().toLowerCase(Locale.ROOT);
            var context = AuditTrailService.context();
            context.put("category", outcome.category);
            context.put("reason", reason);
            context.put("http_status", outcome.status);
            String eventId = UUID.randomUUID().toString();
            return new AuditRecord(
                    eventId,
                    System.currentTimeMillis(),
                    eventId,
                    AuditAction.ACCESS,
                    "security_event",
                    null,
                    operation.name().toLowerCase(Locale.ROOT),
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    null,
                    "restricted",
                    false,
                    outcome == Outcome.LOGIN_SUCCEEDED,
                    null,
                    context.toString());
        });
    }
}
