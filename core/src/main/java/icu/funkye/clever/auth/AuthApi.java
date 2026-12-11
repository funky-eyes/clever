package icu.funkye.clever.auth;

import icu.funkye.clever.audit.SecurityAuditService;
import icu.funkye.clever.audit.SecurityAuditService.Operation;
import icu.funkye.clever.audit.SecurityAuditService.Outcome;
import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Local interactive login. Successful login issues token_use=session, never an API catalog token. */
public final class AuthApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Map<String, String> SENSITIVE_JSON_HEADERS = Map.of(
            "content-type", "application/json; charset=utf-8",
            "cache-control", "no-store",
            "pragma", "no-cache");

    private final IdentityStore identities;
    private final LocalJwtService jwt;
    private final long sessionTtlSeconds;
    private final LoginProtectionStore loginProtection;
    private final LoginProtectionSettings loginSettings;
    private final SessionTokenService sessions;
    private final LongSupplier epochMillis;
    private final LongSupplier nanoTime;
    private final LongConsumer parkNanos;

    public AuthApi(
            IdentityStore identities,
            LocalJwtService jwt,
            CleverConfig config,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings,
            SessionTokenService sessions) {
        this(
                identities,
                jwt,
                config.sessionTtl().toSeconds(),
                loginProtection,
                loginSettings,
                sessions,
                System::currentTimeMillis,
                System::nanoTime,
                LockSupport::parkNanos);
    }

    AuthApi(
            IdentityStore identities,
            LocalJwtService jwt,
            long sessionTtlSeconds,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings,
            SessionTokenService sessions,
            LongSupplier epochMillis,
            LongSupplier nanoTime,
            LongConsumer parkNanos) {
        this.identities = java.util.Objects.requireNonNull(identities, "identities");
        this.jwt = java.util.Objects.requireNonNull(jwt, "jwt");
        if (sessionTtlSeconds <= 0) throw new IllegalArgumentException("sessionTtlSeconds must be positive");
        this.sessionTtlSeconds = sessionTtlSeconds;
        this.loginProtection = java.util.Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = java.util.Objects.requireNonNull(loginSettings, "loginSettings");
        this.sessions = java.util.Objects.requireNonNull(sessions, "sessions");
        this.epochMillis = java.util.Objects.requireNonNull(epochMillis, "epochMillis");
        this.nanoTime = java.util.Objects.requireNonNull(nanoTime, "nanoTime");
        this.parkNanos = java.util.Objects.requireNonNull(parkNanos, "parkNanos");
    }

    public void register(Router router) {
        register(router, SecurityAuditService.disabled());
    }

    public void register(Router router, SecurityAuditService securityAudit) {
        router.post("/auth/login", request -> login(request, securityAudit));
        router.post("/auth/logout", securityAudit.authentication(Operation.LOCAL_SESSION, this::logout));
        router.post("/auth/logout-all", securityAudit.authentication(Operation.LOCAL_SESSION, this::logoutAll));
        router.get("/auth/sessions", securityAudit.authentication(Operation.LOCAL_SESSION, this::listSessions));
        router.delete(
                "/auth/sessions/{sessionId}",
                securityAudit.authentication(Operation.LOCAL_SESSION, this::revokeSession));
    }

    GatewayResponse login(GatewayRequest request) {
        return login(request, SecurityAuditService.disabled());
    }

    private GatewayResponse login(GatewayRequest request, SecurityAuditService securityAudit) {
        if (!jwt.configured())
            return error(503, "CLEVER_JWT_SECRET is required before interactive sessions can be issued");
        long startedNanos = nanoTime.getAsLong();
        char[] password = null;
        try {
            Credentials credentials = credentials(request);
            password = credentials.password().toCharArray();
            UserRecord user = identities.findUserByLogin(credentials.login()).orElse(null);
            if (user == null || !user.enabled() || user.passwordHash() == null) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos, request, securityAudit, Outcome.CREDENTIAL_REJECTED);
            }
            long lockCheckNow = epochMillis.getAsLong();
            if (loginProtection.isLocked(user.id(), lockCheckNow)) {
                PasswordHasher.consumeVerificationWork(password);
                return invalidCredentials(startedNanos, request, securityAudit, Outcome.LOGIN_LOCKED);
            }
            if (!PasswordHasher.verify(password, user.passwordHash())) {
                // Publish the failure using time observed after PBKDF2. A slow password verification must not shorten
                // the durable lockout window by backdating the threshold crossing to request start.
                long failureNow = epochMillis.getAsLong();
                loginProtection.recordFailure(
                        user.id(),
                        failureNow,
                        loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCredentials(startedNanos, request, securityAudit, Outcome.CREDENTIAL_REJECTED);
            }
            // Password verification is intentionally outside the DB critical section. The success publication then
            // re-observes time, locks the user row and fails closed if another replica crossed the threshold meanwhile.
            long successNow = epochMillis.getAsLong();
            var decision = loginProtection.acceptSuccessDecision(user.id(), successNow);
            if (decision != LoginProtectionStore.SuccessDecision.ACCEPTED) {
                return invalidCredentials(
                        startedNanos,
                        request,
                        securityAudit,
                        decision == LoginProtectionStore.SuccessDecision.LOCKED
                                ? Outcome.LOGIN_LOCKED
                                : Outcome.CREDENTIAL_REJECTED);
            }
            long nowSeconds = Math.floorDiv(successNow, 1_000L);
            long expires = Math.addExact(nowSeconds, sessionTtlSeconds);
            SessionTokenService.IssuedSession issued;
            try {
                issued = sessions.issue(jwt, user.id(), null, user.version(), nowSeconds, expires);
            } catch (AuthenticationException staleCredential) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:129", staleCredential);
                // A concurrent password change/reset won the user-version fence after PBKDF2 completed.
                return invalidCredentials(startedNanos, request, securityAudit, Outcome.CREDENTIAL_REJECTED);
            }
            ObjectNode body = JSON.createObjectNode();
            body.put("access_token", issued.token());
            body.put("token_type", "bearer");
            body.put("token_use", "session");
            body.put("expires_in", sessionTtlSeconds);
            return securityAudit.loginSucceeded(
                    user.id(),
                    new GatewayResponse(
                            200, SENSITIVE_JSON_HEADERS, body.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:142", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:146", e);
            return error(500, "Authentication service unavailable");
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }

    GatewayResponse logout(GatewayRequest request) {
        try {
            sessions.revokeActive(sessionClaims(request));
            return noContent();
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:159", e);
            return unauthorized("Invalid session");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:163", e);
            return error(500, "Authentication service unavailable");
        }
    }

    GatewayResponse logoutAll(GatewayRequest request) {
        try {
            LocalJwtService.TokenClaims claims = sessionClaims(request);
            SessionTokenRecord active = sessions.requireActive(claims);
            sessions.revokeAllForUser(active.userId());
            return noContent();
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:176", e);
            return unauthorized("Invalid session");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:180", e);
            return error(500, "Authentication service unavailable");
        }
    }

    GatewayResponse listSessions(GatewayRequest request) {
        try {
            LocalJwtService.TokenClaims claims = sessionClaims(request);
            SessionTokenRecord active = sessions.requireActive(claims);
            List<SessionTokenRecord> records = sessions.listActiveForUser(active.userId(), 100);
            ObjectNode body = JSON.createObjectNode();
            var items = body.putArray("sessions");
            for (SessionTokenRecord record : records) {
                ObjectNode item = items.addObject();
                item.put("session_id", record.jti());
                item.put("issued_at", record.issuedAt());
                item.put("expires_at", record.expiresAt());
                item.put("current", record.jti().equals(active.jti()));
            }
            body.put("count", records.size());
            return new GatewayResponse(
                    200, SENSITIVE_JSON_HEADERS, body.toString().getBytes(StandardCharsets.UTF_8));
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:204", e);
            return unauthorized("Invalid session");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:208", e);
            return error(500, "Authentication service unavailable");
        }
    }

    GatewayResponse revokeSession(GatewayRequest request) {
        try {
            LocalJwtService.TokenClaims claims = sessionClaims(request);
            SessionTokenRecord active = sessions.requireActive(claims);
            String sessionId = request.pathParam("sessionId");
            if (sessionId == null || sessionId.isBlank()) return error(400, "session id is required");
            // Deliberately ignore the boolean result: DELETE is idempotent and must not reveal whether an opaque
            // session id exists for another user.
            sessions.revokeForUser(sessionId, active.userId());
            return noContent();
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:225", e);
            return unauthorized("Invalid session");
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:229", e);
            return error(400, e.getMessage());
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:233", e);
            return error(500, "Authentication service unavailable");
        }
    }

    private LocalJwtService.TokenClaims sessionClaims(GatewayRequest request) throws AuthenticationException {
        String authorization = request.header("authorization");
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            throw new AuthenticationException("Session bearer token required");
        }
        String raw = authorization.substring(7).trim();
        if (raw.isEmpty()) throw new AuthenticationException("Session bearer token required");
        LocalJwtService.TokenClaims claims = jwt.verify(raw);
        if (!"session".equals(claims.tokenUse())) throw new AuthenticationException("Session bearer token required");
        return claims;
    }

    private static GatewayResponse noContent() {
        return new GatewayResponse(
                204,
                Map.of(
                        "cache-control", "no-store",
                        "pragma", "no-cache"),
                new byte[0]);
    }

    private GatewayResponse invalidCredentials(
            long startedNanos, GatewayRequest request, SecurityAuditService securityAudit, Outcome outcome) {
        enforceMinimumFailureDuration(startedNanos);
        securityAudit.record(Operation.LOCAL_LOGIN, outcome);
        String authorization = request.header("authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            return unauthorized("Invalid credentials");
        }
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "cache-control", "no-store",
                        "pragma", "no-cache",
                        "www-authenticate", "Bearer realm=\"clever\""),
                errorBytes("Invalid credentials"));
    }

    private void enforceMinimumFailureDuration(long startedNanos) {
        long floor = loginSettings.minimumFailureDuration().toNanos();
        if (floor <= 0) return;
        while (true) {
            long elapsed = nanoTime.getAsLong() - startedNanos;
            long remaining = floor - Math.max(0L, elapsed);
            if (remaining <= 0) return;
            parkNanos.accept(remaining);
            if (Thread.currentThread().isInterrupted()) return;
        }
    }

    private static Credentials credentials(GatewayRequest request) throws Exception {
        String authorization = request.header("authorization");
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
            byte[] decoded;
            try {
                decoded = Base64.getDecoder().decode(authorization.substring(6).trim());
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/auth/AuthApi.java:295", e);
                throw new IllegalArgumentException("Malformed Basic credentials");
            }
            String pair = new String(decoded, StandardCharsets.UTF_8);
            int colon = pair.indexOf(':');
            if (colon <= 0) throw new IllegalArgumentException("Malformed Basic credentials");
            return new Credentials(pair.substring(0, colon), pair.substring(colon + 1));
        }
        JsonNode body = JSON.readTree(request.body());
        if (body == null || !body.isObject())
            throw new IllegalArgumentException("JSON credentials or Basic authentication required");
        JsonNode login = body.has("username") ? body.get("username") : body.get("login");
        JsonNode password = body.get("password");
        if (login == null
                || !login.isTextual()
                || login.asText().isBlank()
                || password == null
                || !password.isTextual()
                || password.asText().isEmpty()) {
            throw new IllegalArgumentException("username/login and password are required");
        }
        return new Credentials(login.asText(), password.asText());
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "cache-control", "no-store",
                        "pragma", "no-cache",
                        "www-authenticate", "Basic realm=\"clever\", Bearer realm=\"clever\""),
                errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return new GatewayResponse(status, SENSITIVE_JSON_HEADERS, errorBytes(message));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode().put("detail", message).toString().getBytes(StandardCharsets.UTF_8);
    }

    private record Credentials(String login, String password) {}
}
