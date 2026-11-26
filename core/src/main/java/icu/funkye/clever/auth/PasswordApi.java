package icu.funkye.clever.auth;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Self-service local password rotation with cross-replica session invalidation. */
public final class PasswordApi {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Map<String, String> NO_STORE_JSON = Map.of(
            "content-type", "application/json; charset=utf-8",
            "cache-control", "no-store",
            "pragma", "no-cache");

    private final AuthService auth;
    private final IdentityStore identities;
    private final LocalCredentialStore credentials;
    private final LoginProtectionStore loginProtection;
    private final LoginProtectionSettings loginSettings;
    private final PasswordPolicy passwordPolicy;
    private final LongSupplier epochMillis;
    private final LongSupplier nanoTime;
    private final LongConsumer parkNanos;

    public PasswordApi(
            AuthService auth,
            IdentityStore identities,
            LocalCredentialStore credentials,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings) {
        this(auth, identities, credentials, loginProtection, loginSettings, PasswordPolicy.defaults());
    }

    public PasswordApi(
            AuthService auth,
            IdentityStore identities,
            LocalCredentialStore credentials,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings,
            PasswordPolicy passwordPolicy) {
        this(
                auth,
                identities,
                credentials,
                loginProtection,
                loginSettings,
                passwordPolicy,
                System::currentTimeMillis,
                System::nanoTime,
                LockSupport::parkNanos);
    }

    PasswordApi(
            AuthService auth,
            IdentityStore identities,
            LocalCredentialStore credentials,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings,
            LongSupplier epochMillis,
            LongSupplier nanoTime,
            LongConsumer parkNanos) {
        this(
                auth,
                identities,
                credentials,
                loginProtection,
                loginSettings,
                PasswordPolicy.defaults(),
                epochMillis,
                nanoTime,
                parkNanos);
    }

    PasswordApi(
            AuthService auth,
            IdentityStore identities,
            LocalCredentialStore credentials,
            LoginProtectionStore loginProtection,
            LoginProtectionSettings loginSettings,
            PasswordPolicy passwordPolicy,
            LongSupplier epochMillis,
            LongSupplier nanoTime,
            LongConsumer parkNanos) {
        this.auth = Objects.requireNonNull(auth, "auth");
        this.identities = Objects.requireNonNull(identities, "identities");
        this.credentials = Objects.requireNonNull(credentials, "credentials");
        this.loginProtection = Objects.requireNonNull(loginProtection, "loginProtection");
        this.loginSettings = Objects.requireNonNull(loginSettings, "loginSettings");
        this.passwordPolicy = Objects.requireNonNull(passwordPolicy, "passwordPolicy");
        this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.parkNanos = Objects.requireNonNull(parkNanos, "parkNanos");
    }

    public void register(Router router) {
        router.post("/users/me/change-password", this::changePassword);
    }

    GatewayResponse changePassword(GatewayRequest request) {
        long startedNanos = nanoTime.getAsLong();
        char[] current = null;
        char[] replacement = null;
        char[] confirmation = null;
        try {
            Principal principal = auth.authenticate(request);
            if (principal.credentialType() != CredentialType.SESSION) {
                return error(403, "Local interactive session required");
            }
            UserRecord user = identities.findUserById(principal.subject()).orElse(null);
            if (user == null || !user.enabled()) return unauthorized("Invalid session");
            if (user.passwordHash() == null || user.passwordHash().isBlank()) {
                return error(409, "Local password is not available for this account");
            }

            PasswordChange body = body(request);
            current = body.currentPassword().toCharArray();
            replacement = body.newPassword().toCharArray();
            confirmation = body.confirmPassword().toCharArray();
            if (!Arrays.equals(replacement, confirmation)) {
                return error(400, "new_password and confirm_password must match");
            }
            if (Arrays.equals(current, replacement)) {
                return error(400, "New password must differ from current password");
            }

            long lockNow = epochMillis.getAsLong();
            if (loginProtection.isLocked(user.id(), lockNow)) {
                PasswordHasher.consumeVerificationWork(current);
                return invalidCurrentPassword(startedNanos);
            }
            if (!PasswordHasher.verify(current, user.passwordHash())) {
                long failureNow = epochMillis.getAsLong();
                loginProtection.recordFailure(
                        user.id(),
                        failureNow,
                        loginSettings.maxFailedAttempts(),
                        loginSettings.lockout().toMillis());
                return invalidCurrentPassword(startedNanos);
            }

            passwordPolicy.validate(replacement);
            String newHash = PasswordHasher.hash(replacement);
            long commitNowMillis = epochMillis.getAsLong();
            long revokedAtSeconds = Math.max(1L, Math.floorDiv(commitNowMillis, 1_000L));
            boolean changed = credentials.changePasswordAndRevokeSessions(
                    user.id(), user.version(), user.passwordHash(), newHash, commitNowMillis, revokedAtSeconds);
            if (!changed) return error(409, "Credential changed concurrently; authenticate again");
            return new GatewayResponse(204, Map.of("cache-control", "no-store", "pragma", "no-cache"), new byte[0]);
        } catch (AuthenticationException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordApi.java:161", e);
            return unauthorized("Invalid session");
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordApi.java:165", e);
            return error(400, e.getMessage());
        } catch (AuthenticationStoreUnavailableException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordApi.java:169", e);
            return error(503, "Authentication store temporarily unavailable");
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordApi.java:173", e);
            return error(500, "Credential service unavailable");
        } finally {
            if (current != null) Arrays.fill(current, '\0');
            if (replacement != null) Arrays.fill(replacement, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    private GatewayResponse invalidCurrentPassword(long startedNanos) {
        enforceMinimumFailureDuration(startedNanos);
        return unauthorized("Invalid current password");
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

    private static PasswordChange body(GatewayRequest request) throws Exception {
        JsonNode node = JSON.readTree(request.body());
        if (node == null || !node.isObject()) throw new IllegalArgumentException("JSON body required");
        String current = text(node, "current_password");
        String replacement = text(node, "new_password");
        String confirmation = text(node, "confirm_password");
        if (current == null || replacement == null || confirmation == null) {
            throw new IllegalArgumentException("current_password, new_password and confirm_password are required");
        }
        return new PasswordChange(current, replacement, confirmation);
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.get(name);
        return value != null && value.isTextual() && !value.asText().isEmpty() ? value.asText() : null;
    }

    private static GatewayResponse unauthorized(String message) {
        return new GatewayResponse(
                401,
                Map.of(
                        "content-type", "application/json; charset=utf-8",
                        "cache-control", "no-store",
                        "pragma", "no-cache",
                        "www-authenticate", "Bearer realm=\"clever\""),
                errorBytes(message));
    }

    private static GatewayResponse error(int status, String message) {
        return new GatewayResponse(status, NO_STORE_JSON, errorBytes(message));
    }

    private static byte[] errorBytes(String message) {
        return JSON.createObjectNode().put("detail", message).toString().getBytes(StandardCharsets.UTF_8);
    }

    private record PasswordChange(String currentPassword, String newPassword, String confirmPassword) {}
}
