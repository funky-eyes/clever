package icu.funkye.clever.audit;

import icu.funkye.clever.config.RuntimeSettings;
import icu.funkye.clever.routing.GatewayHandler;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestBinding;

import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/** Records terminal security outcomes with bounded authenticated identifiers and credential-free metadata. */
public final class SecurityAuditService {
    private static final RequestBinding<DecisionContext> DECISION = new RequestBinding<>();

    private static final SecurityAuditService DISABLED = new SecurityAuditService(null, false, false);

    public enum Operation {
        LOCAL_LOGIN,
        LOCAL_SESSION,
        PASSWORD_RESET,
        MCP,
        APPBRIDGE,
        A2A,
        LLM
    }

    public enum Outcome {
        LOGIN_SUCCEEDED("authentication", 200),
        CREDENTIAL_REJECTED("authentication", 401),
        ACCESS_DENIED("authorization", 403),
        LOGIN_LOCKED("rate_limit", 401),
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

    private static final class DecisionContext {
        final Operation operation;
        Outcome outcome;

        DecisionContext(Operation operation) {
            this.operation = operation;
        }
    }

    /** Bind a single ingress request; nested operations retain the ingress operation and emit at most one decision. */
    public GatewayHandler decisions(Operation operation, GatewayHandler handler) {
        if (!enabled) return handler;
        return request -> {
            if (DECISION.current() != null) return handler.handle(request);
            var context = new DecisionContext(operation);
            var response = DECISION.call(context, () -> handler.handle(request));
            // A later snapshot or dependency failure can supersede the policy decision.
            if (context.outcome != null && response != null && response.status() < 500 && response.status() != 401) {
                record(context.operation, context.outcome, null, null, false);
            }
            return response;
        };
    }

    /** Called at a verified terminal local decision, never for a generic status or plugin error. */
    public static void localDecision(Outcome outcome) {
        var context = DECISION.current();
        if (context == null) return;
        if (context.outcome == null) context.outcome = outcome;
    }

    /** For routes whose HTTP 401 always represents ingress credential rejection. */
    public GatewayHandler authentication(Operation operation, GatewayHandler handler) {
        if (!enabled) return handler;
        return decisions(operation, request -> {
            var response = handler.handle(request);
            if (response != null && response.status() == 401) record(operation, Outcome.CREDENTIAL_REJECTED);
            return response;
        });
    }

    public void record(Operation operation, Outcome outcome) {
        record(operation, outcome, null, null);
    }

    /** Called only after password verification and successful session issuance. */
    public GatewayResponse loginSucceeded(String userId, GatewayResponse response) {
        if (!enabled || !loginSuccess) return response;
        String correlationId = UUID.randomUUID().toString();
        record(Operation.LOCAL_LOGIN, Outcome.LOGIN_SUCCEEDED, userId, correlationId);
        var headers = new java.util.HashMap<>(response.headers());
        headers.put("x-correlation-id", correlationId);
        return response.withHeaders(headers);
    }

    /** Subject must come from completed authentication, never submitted login data or unverified claims. */
    public void record(Operation operation, Outcome outcome, String authenticatedSubject, String correlationId) {
        record(operation, outcome, authenticatedSubject, correlationId, true);
    }

    private void record(
            Operation operation,
            Outcome outcome,
            String authenticatedSubject,
            String correlationId,
            boolean includeHttpStatus) {
        if (!enabled || (outcome == Outcome.LOGIN_SUCCEEDED && !loginSuccess)) return;
        queue.enqueueSecurity(() -> {
            String reason = outcome.name().toLowerCase(Locale.ROOT);
            var context = AuditTrailService.context();
            context.put("category", outcome.category);
            context.put("reason", reason);
            if (includeHttpStatus) context.put("http_status", outcome.status);
            String eventId = UUID.randomUUID().toString();
            return new AuditRecord(
                    eventId,
                    System.currentTimeMillis(),
                    safeIdentifier(correlationId) == null ? eventId : correlationId,
                    AuditAction.ACCESS,
                    "security_event",
                    null,
                    operation.name().toLowerCase(Locale.ROOT),
                    outcome == Outcome.CREDENTIAL_REJECTED ? null : safeIdentifier(authenticatedSubject),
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

    private static String safeIdentifier(String value) {
        if (value == null || value.isEmpty() || value.length() > 128) return null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!(c >= 'a' && c <= 'z'
                    || c >= 'A' && c <= 'Z'
                    || c >= '0' && c <= '9'
                    || c == '-'
                    || c == '_'
                    || c == '.'
                    || c == ':')) return null;
        }
        return value;
    }
}
