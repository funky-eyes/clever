package icu.funkye.clever.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;

/** Enumeration-resistant self-service local password recovery. */
public final class PasswordResetService {
    private static final Logger LOG = LoggerFactory.getLogger(PasswordResetService.class);
    private final IdentityStore identities;
    private final PasswordResetStore store;
    private final PasswordPolicy passwordPolicy;
    private final PasswordResetSettings settings;
    private final PasswordResetNotifier notifier;
    private final SecureRandom random;
    private final LongSupplier epochMillis;
    private final LongSupplier nanoTime;
    private final LongConsumer parkNanos;

    public PasswordResetService(
            IdentityStore identities,
            PasswordResetStore store,
            PasswordPolicy passwordPolicy,
            PasswordResetSettings settings,
            PasswordResetNotifier notifier) {
        this(
                identities,
                store,
                passwordPolicy,
                settings,
                notifier,
                new SecureRandom(),
                System::currentTimeMillis,
                System::nanoTime,
                LockSupport::parkNanos);
    }

    PasswordResetService(
            IdentityStore identities,
            PasswordResetStore store,
            PasswordPolicy passwordPolicy,
            PasswordResetSettings settings,
            PasswordResetNotifier notifier,
            SecureRandom random,
            LongSupplier epochMillis,
            LongSupplier nanoTime,
            LongConsumer parkNanos) {
        this.identities = Objects.requireNonNull(identities, "identities");
        this.store = Objects.requireNonNull(store, "store");
        this.passwordPolicy = Objects.requireNonNull(passwordPolicy, "passwordPolicy");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.notifier = Objects.requireNonNull(notifier, "notifier");
        this.random = Objects.requireNonNull(random, "random");
        this.epochMillis = Objects.requireNonNull(epochMillis, "epochMillis");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime");
        this.parkNanos = Objects.requireNonNull(parkNanos, "parkNanos");
    }

    public PasswordResetSettings settings() {
        return settings;
    }

    public RequestResult request(String email) throws Exception {
        requireEnabled();
        String normalized = normalizeEmail(email);
        long started = nanoTime.getAsLong();
        try {
            byte[] entropy = new byte[32];
            random.nextBytes(entropy);
            String rawToken = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
            Arrays.fill(entropy, (byte) 0);
            String tokenHash = fingerprint(rawToken);
            UserRecord user = identities
                    .findUserByLogin(normalized)
                    .filter(candidate -> candidate.enabled()
                            && candidate.email() != null
                            && normalized.equals(candidate.email().trim().toLowerCase(Locale.ROOT))
                            && candidate.passwordHash() != null
                            && !candidate.passwordHash().isBlank())
                    .orElse(null);
            long now = epochMillis.getAsLong();
            long expires = Math.addExact(now, settings.tokenExpiry().toMillis());
            PasswordResetStore.IssueResult issued = store.issue(
                    fingerprint(normalized),
                    user == null ? null : user.id(),
                    user == null ? -1 : user.version(),
                    user == null ? null : tokenHash,
                    now,
                    expires,
                    settings.rateLimit(),
                    settings.rateWindow().toMillis());
            if (!issued.allowed())
                return new RequestResult(true, Math.max(1L, (issued.retryAfterMillis() + 999) / 1000));
            if (issued.tokenIssued() && user != null) {
                try {
                    notifier.send(user.email(), user.displayName(), rawToken, Instant.ofEpochMilli(expires));
                } catch (Exception deliveryFailure) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/auth/PasswordResetService.java:109", deliveryFailure);
                    // Never leak recipient/token/provider detail into logs or the public response.
                    LOG.warn(
                            "Password reset notification delivery failed; causeType={}",
                            deliveryFailure.getClass().getName());
                }
            }
            return new RequestResult(false, 0);
        } finally {
            enforceMinimumDuration(started);
        }
    }

    public PasswordResetStore.Inspection inspect(String rawToken) throws Exception {
        requireEnabled();
        String tokenHash = tokenFingerprint(rawToken);
        return store.inspect(tokenHash, epochMillis.getAsLong());
    }

    public PasswordResetStore.Completion complete(String rawToken, char[] replacement) throws Exception {
        requireEnabled();
        Objects.requireNonNull(replacement, "replacement");
        String tokenHash = tokenFingerprint(rawToken);
        PasswordResetStore.Inspection inspection = store.inspect(tokenHash, epochMillis.getAsLong());
        if (!inspection.valid()) return completionFor(inspection.state());
        passwordPolicy.validate(replacement);
        String newHash = PasswordHasher.hash(replacement);
        long now = epochMillis.getAsLong();
        long revokedAt = Math.max(1L, Math.floorDiv(now, 1000L));
        return store.complete(tokenHash, newHash, now, revokedAt, settings.invalidateSessions());
    }

    private static PasswordResetStore.Completion completionFor(PasswordResetStore.TokenState state) {
        return switch (state) {
            case EXPIRED -> PasswordResetStore.Completion.EXPIRED;
            case USED -> PasswordResetStore.Completion.USED;
            case STALE -> PasswordResetStore.Completion.STALE;
            case INVALID -> PasswordResetStore.Completion.INVALID;
            case VALID -> throw new IllegalStateException("valid token must be completed atomically");
        };
    }

    private void requireEnabled() {
        if (!settings.enabled()) throw new DisabledException();
    }

    static String normalizeEmail(String email) {
        if (email == null) throw new IllegalArgumentException("email is required");
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        PasswordResetSettings.validateMailbox(normalized, "email");
        return normalized;
    }

    public static String fingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetService.java:168", e);
            throw new IllegalStateException(e);
        }
    }

    private static String tokenFingerprint(String rawToken) {
        if (rawToken == null || !rawToken.matches("[A-Za-z0-9_-]{32,128}")) return fingerprint("invalid-reset-token");
        return fingerprint(rawToken);
    }

    private void enforceMinimumDuration(long startedNanos) {
        long floor = settings.minimumResponse().toNanos();
        while (floor > 0) {
            long remaining = floor - Math.max(0L, nanoTime.getAsLong() - startedNanos);
            if (remaining <= 0) return;
            parkNanos.accept(remaining);
            if (Thread.currentThread().isInterrupted()) return;
        }
    }

    public record RequestResult(boolean rateLimited, long retryAfterSeconds) {}

    public static final class DisabledException extends IllegalStateException {}
}
