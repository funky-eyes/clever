from pathlib import Path

BASE = Path('.')

def read(path):
    return (BASE / path).read_text(encoding='utf-8')

def write(path, content):
    p = BASE / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')

def replace_once(path, old, new):
    text = read(path)
    if text.count(old) != 1:
        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')
    write(path, text.replace(old, new, 1))

write('core/src/main/java/icu/funkye/clever/auth/PasswordResetStore.java', '''package icu.funkye.clever.auth;

/** Durable authority for password-reset throttling, one-time tokens, and atomic credential recovery. */
public interface PasswordResetStore {
    /**
     * Atomically consumes one rate-limit slot and, for a currently valid local user snapshot, creates a one-time
     * reset token. identifierHash and tokenHash are SHA-256 hex fingerprints; raw email/token material is never stored.
     */
    IssueResult issue(String identifierHash, String userId, long userVersion, String tokenHash,
                      long nowEpochMillis, long expiresAtEpochMillis, int rateLimit, long rateWindowMillis) throws Exception;

    Inspection inspect(String tokenHash, long nowEpochMillis) throws Exception;

    /**
     * Atomically consumes the token, rotates the credential, bumps user version, optionally revokes all active
     * sessions, clears login failures, and invalidates every other outstanding reset token for the user.
     */
    Completion complete(String tokenHash, String newPasswordHash, long nowEpochMillis,
                        long revokedAtEpochSeconds, boolean invalidateSessions) throws Exception;

    record IssueResult(boolean allowed, boolean tokenIssued, long retryAfterMillis) {
        public IssueResult {
            if (retryAfterMillis < 0) throw new IllegalArgumentException("retryAfterMillis must be non-negative");
            if (!allowed && tokenIssued) throw new IllegalArgumentException("rate-limited request cannot issue a token");
        }
    }

    enum TokenState { VALID, INVALID, EXPIRED, USED, STALE }

    record Inspection(TokenState state, long expiresAtEpochMillis) {
        public Inspection {
            if (state == null) throw new IllegalArgumentException("state is required");
            if (expiresAtEpochMillis < 0) throw new IllegalArgumentException("expiresAtEpochMillis must be non-negative");
        }
        public boolean valid() { return state == TokenState.VALID; }
    }

    enum Completion { COMPLETED, INVALID, EXPIRED, USED, STALE }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordResetSettings.java', '''package icu.funkye.clever.auth;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/** Self-service password recovery and SMTP settings, with Context Forge-compatible environment aliases. */
public record PasswordResetSettings(
        boolean enabled,
        Duration tokenExpiry,
        int rateLimit,
        Duration rateWindow,
        boolean invalidateSessions,
        Duration minimumResponse,
        Smtp smtp) {

    public PasswordResetSettings {
        Objects.requireNonNull(tokenExpiry, "tokenExpiry");
        Objects.requireNonNull(rateWindow, "rateWindow");
        Objects.requireNonNull(minimumResponse, "minimumResponse");
        Objects.requireNonNull(smtp, "smtp");
        if (tokenExpiry.compareTo(Duration.ofMinutes(1)) < 0 || tokenExpiry.compareTo(Duration.ofDays(7)) > 0) {
            throw new IllegalArgumentException("Password reset token expiry must be between 1 minute and 7 days");
        }
        if (rateLimit < 1 || rateLimit > 100) throw new IllegalArgumentException("Password reset rate limit must be between 1 and 100");
        if (rateWindow.compareTo(Duration.ofMinutes(1)) < 0 || rateWindow.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Password reset rate window must be between 1 minute and 1 day");
        }
        if (minimumResponse.isNegative() || minimumResponse.compareTo(Duration.ofSeconds(10)) > 0) {
            throw new IllegalArgumentException("Password reset minimum response must be between 0 and 10 seconds");
        }
    }

    public static PasswordResetSettings fromSystem() { return from(System.getenv()); }

    static PasswordResetSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        boolean enabled = bool(env, "CLEVER_PASSWORD_RESET_ENABLED", "PASSWORD_RESET_ENABLED", true);
        long expiryMinutes = number(env, "CLEVER_PASSWORD_RESET_TOKEN_EXPIRY_MINUTES", "PASSWORD_RESET_TOKEN_EXPIRY_MINUTES", 60);
        int rateLimit = Math.toIntExact(number(env, "CLEVER_PASSWORD_RESET_RATE_LIMIT", "PASSWORD_RESET_RATE_LIMIT", 5));
        long windowMinutes = number(env, "CLEVER_PASSWORD_RESET_RATE_WINDOW_MINUTES", "PASSWORD_RESET_RATE_WINDOW_MINUTES", 15);
        boolean invalidate = bool(env, "CLEVER_PASSWORD_RESET_INVALIDATE_SESSIONS", "PASSWORD_RESET_INVALIDATE_SESSIONS", true);
        long minResponseMs = number(env, "CLEVER_PASSWORD_RESET_MIN_RESPONSE_MS", "PASSWORD_RESET_MIN_RESPONSE_MS", 250);
        Smtp smtp = Smtp.from(env);
        return new PasswordResetSettings(enabled, Duration.ofMinutes(expiryMinutes), rateLimit,
                Duration.ofMinutes(windowMinutes), invalidate, Duration.ofMillis(minResponseMs), smtp);
    }

    public record Smtp(boolean enabled, String host, int port, String username, String password,
                       String fromEmail, String fromName, boolean startTls, boolean ssl,
                       Duration timeout, URI resetUrlBase) {
        public Smtp {
            Objects.requireNonNull(timeout, "timeout");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("SMTP port must be between 1 and 65535");
            if (timeout.compareTo(Duration.ofMillis(100)) < 0 || timeout.compareTo(Duration.ofMinutes(1)) > 0) {
                throw new IllegalArgumentException("SMTP timeout must be between 100ms and 1 minute");
            }
            if (startTls && ssl) throw new IllegalArgumentException("SMTP STARTTLS and implicit SSL cannot both be enabled");
            if ((username == null) != (password == null)) throw new IllegalArgumentException("SMTP username/password must be configured together");
            if (enabled) {
                if (host == null || host.isBlank()) throw new IllegalArgumentException("SMTP host is required when SMTP is enabled");
                validateMailbox(fromEmail, "SMTP from email");
                if (fromName == null || fromName.isBlank() || containsCtl(fromName)) throw new IllegalArgumentException("SMTP from name is invalid");
                if (resetUrlBase == null) throw new IllegalArgumentException("Password reset URL base is required when SMTP is enabled");
                String scheme = resetUrlBase.getScheme();
                if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                        || resetUrlBase.getHost() == null || resetUrlBase.getUserInfo() != null
                        || resetUrlBase.getQuery() != null || resetUrlBase.getFragment() != null) {
                    throw new IllegalArgumentException("Password reset URL base must be an http(s) origin/path without credentials, query, or fragment");
                }
            }
        }

        static Smtp from(Map<String, String> env) {
            boolean enabled = bool(env, "CLEVER_SMTP_ENABLED", "SMTP_ENABLED", false);
            String host = value(env, "CLEVER_SMTP_HOST", "SMTP_HOST");
            int port = Math.toIntExact(number(env, "CLEVER_SMTP_PORT", "SMTP_PORT", 587));
            String user = value(env, "CLEVER_SMTP_USER", "SMTP_USER");
            String password = value(env, "CLEVER_SMTP_PASSWORD", "SMTP_PASSWORD");
            String from = value(env, "CLEVER_SMTP_FROM_EMAIL", "SMTP_FROM_EMAIL");
            String fromName = first(value(env, "CLEVER_SMTP_FROM_NAME", "SMTP_FROM_NAME"), "Clever");
            boolean tls = bool(env, "CLEVER_SMTP_USE_TLS", "SMTP_USE_TLS", true);
            boolean ssl = bool(env, "CLEVER_SMTP_USE_SSL", "SMTP_USE_SSL", false);
            long timeoutMs = number(env, "CLEVER_SMTP_TIMEOUT_MS", "SMTP_TIMEOUT_MS", 5000);
            String url = first(value(env, "CLEVER_PASSWORD_RESET_URL_BASE", "PASSWORD_RESET_URL_BASE"), value(env, "UI_BASE_URL", null));
            URI base = url == null ? null : URI.create(url.trim());
            return new Smtp(enabled, host, port, user, password, from, fromName, tls, ssl,
                    Duration.ofMillis(timeoutMs), base);
        }

        public boolean authenticated() { return username != null; }

        public String resetUrl(String rawToken) {
            if (resetUrlBase == null) throw new IllegalStateException("resetUrlBase is not configured");
            String base = resetUrlBase.toString();
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            return base + "/reset-password/" + rawToken;
        }
    }

    private static boolean bool(Map<String, String> env, String primary, String alias, boolean fallback) {
        String raw = first(value(env, primary, alias), null);
        if (raw == null) return fallback;
        return switch (raw.toLowerCase(Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(primary + " must be true or false");
        };
    }

    private static long number(Map<String, String> env, String primary, String alias, long fallback) {
        String raw = value(env, primary, alias);
        if (raw == null) return fallback;
        try { return Long.parseLong(raw); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(primary + " must be an integer", e); }
    }

    private static String value(Map<String, String> env, String primary, String alias) {
        String value = primary == null ? null : nonBlank(env.get(primary));
        if (value == null && alias != null) value = nonBlank(env.get(alias));
        return value;
    }

    private static String first(String value, String fallback) { return value == null ? fallback : value; }
    private static String nonBlank(String value) { return value == null || value.isBlank() ? null : value.trim(); }
    static void validateMailbox(String value, String field) {
        if (value == null || value.isBlank() || value.length() > 320 || containsCtl(value)
                || value.indexOf(' ') >= 0 || value.indexOf('@') <= 0 || value.endsWith("@")) {
            throw new IllegalArgumentException(field + " is invalid");
        }
    }
    private static boolean containsCtl(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7f) return true;
        return false;
    }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordResetNotifier.java', '''package icu.funkye.clever.auth;

import java.time.Instant;

/** Delivery boundary for raw password-reset tokens. Implementations must never log token material. */
@FunctionalInterface
public interface PasswordResetNotifier {
    void send(String email, String displayName, String rawToken, Instant expiresAt) throws Exception;

    static PasswordResetNotifier disabled() { return (email, displayName, token, expiresAt) -> { }; }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/SmtpPasswordResetNotifier.java', r'''package icu.funkye.clever.auth;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** Minimal JDK-only SMTP client so password recovery remains GraalVM-friendly and adds no reflective mail stack. */
public final class SmtpPasswordResetNotifier implements PasswordResetNotifier {
    private final PasswordResetSettings.Smtp settings;

    public SmtpPasswordResetNotifier(PasswordResetSettings.Smtp settings) {
        if (settings == null) throw new IllegalArgumentException("SMTP settings are required");
        this.settings = settings;
    }

    @Override
    public void send(String email, String displayName, String rawToken, Instant expiresAt) throws Exception {
        if (!settings.enabled()) return;
        PasswordResetSettings.validateMailbox(email, "recipient email");
        if (rawToken == null || !rawToken.matches("[A-Za-z0-9_-]{32,128}")) throw new IllegalArgumentException("reset token is invalid");
        String link = settings.resetUrl(rawToken);
        int timeoutMs = Math.toIntExact(settings.timeout().toMillis());
        Socket socket = settings.ssl() ? SSLSocketFactory.getDefault().createSocket() : new Socket();
        try {
            socket.connect(new InetSocketAddress(settings.host(), settings.port()), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            if (socket instanceof SSLSocket ssl) ssl.startHandshake();
            Session session = new Session(socket);
            session.expect(220);
            session.command("EHLO clever", 250);
            if (settings.startTls()) {
                session.command("STARTTLS", 220);
                SSLSocket tls = (SSLSocket) SSLSocketFactory.getDefault().createSocket(socket,
                        settings.host(), settings.port(), true);
                tls.setSoTimeout(timeoutMs);
                tls.startHandshake();
                socket = tls;
                session = new Session(socket);
                session.command("EHLO clever", 250);
            }
            if (settings.authenticated()) {
                String credential = "\0" + settings.username() + "\0" + settings.password();
                String encoded = Base64.getEncoder().encodeToString(credential.getBytes(StandardCharsets.UTF_8));
                session.command("AUTH PLAIN " + encoded, 235);
            }
            session.command("MAIL FROM:<" + settings.fromEmail() + ">", 250);
            session.command("RCPT TO:<" + email + ">", 250, 251);
            session.command("DATA", 354);
            String recipientName = displayName == null || displayName.isBlank() || hasCtl(displayName) ? "there" : displayName.trim();
            String body = "Hello " + recipientName + ",\r\n\r\n"
                    + "A password reset was requested for your Clever account.\r\n"
                    + "Open this one-time link before " + expiresAt + ":\r\n\r\n"
                    + link + "\r\n\r\n"
                    + "If you did not request this, you can ignore this message.\r\n";
            session.data("From: " + settings.fromName() + " <" + settings.fromEmail() + ">\r\n"
                    + "To: <" + email + ">\r\n"
                    + "Subject: Clever password reset\r\n"
                    + "MIME-Version: 1.0\r\n"
                    + "Content-Type: text/plain; charset=UTF-8\r\n"
                    + "Content-Transfer-Encoding: 8bit\r\n"
                    + "\r\n" + body);
            try { session.command("QUIT", 221); } catch (Exception ignored) { }
        } finally {
            try { socket.close(); } catch (Exception ignored) { }
        }
    }

    private static boolean hasCtl(String value) {
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7f) return true;
        return false;
    }

    private static final class Session {
        private final BufferedReader in;
        private final BufferedWriter out;
        Session(Socket socket) throws Exception {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }
        void command(String command, int... expected) throws Exception {
            out.write(command); out.write("\r\n"); out.flush();
            Response response = response();
            for (int code : expected) if (response.code == code) return;
            throw new java.io.IOException("SMTP command failed with status " + response.code);
        }
        void data(String content) throws Exception {
            for (String line : content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
                if (line.startsWith(".")) out.write('.');
                out.write(line); out.write("\r\n");
            }
            out.write(".\r\n"); out.flush();
            Response response = response();
            if (response.code != 250) throw new java.io.IOException("SMTP DATA failed with status " + response.code);
        }
        void expect(int expected) throws Exception {
            Response response = response();
            if (response.code != expected) throw new java.io.IOException("SMTP greeting failed with status " + response.code);
        }
        private Response response() throws Exception {
            String line = in.readLine();
            if (line == null || line.length() < 3) throw new java.io.IOException("Invalid SMTP response");
            int code;
            try { code = Integer.parseInt(line.substring(0, 3)); }
            catch (NumberFormatException e) { throw new java.io.IOException("Invalid SMTP response", e); }
            while (line.length() > 3 && line.charAt(3) == '-') {
                line = in.readLine();
                if (line == null) throw new java.io.IOException("Truncated SMTP response");
            }
            return new Response(code);
        }
    }
    private record Response(int code) { }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordResetService.java', '''package icu.funkye.clever.auth;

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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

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

    public PasswordResetService(IdentityStore identities, PasswordResetStore store, PasswordPolicy passwordPolicy,
                                PasswordResetSettings settings, PasswordResetNotifier notifier) {
        this(identities, store, passwordPolicy, settings, notifier, new SecureRandom(),
                System::currentTimeMillis, System::nanoTime, LockSupport::parkNanos);
    }

    PasswordResetService(IdentityStore identities, PasswordResetStore store, PasswordPolicy passwordPolicy,
                         PasswordResetSettings settings, PasswordResetNotifier notifier, SecureRandom random,
                         LongSupplier epochMillis, LongSupplier nanoTime, LongConsumer parkNanos) {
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

    public PasswordResetSettings settings() { return settings; }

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
            UserRecord user;
            try {
                user = identities.findUserByLogin(normalized)
                        .filter(candidate -> candidate.enabled()
                                && candidate.email() != null && normalized.equals(candidate.email().trim().toLowerCase(Locale.ROOT))
                                && candidate.passwordHash() != null && !candidate.passwordHash().isBlank())
                        .orElse(null);
            } catch (Exception ambiguousOrUnavailable) {
                // Lookup ambiguity must not reveal which account identifiers exist. Real store failures still surface
                // after the common timing floor, while ambiguous logins are treated as non-deliverable.
                if (ambiguousOrUnavailable instanceof java.sql.SQLException) user = null;
                else throw ambiguousOrUnavailable;
            }
            long now = epochMillis.getAsLong();
            long expires = Math.addExact(now, settings.tokenExpiry().toMillis());
            PasswordResetStore.IssueResult issued = store.issue(fingerprint(normalized),
                    user == null ? null : user.id(), user == null ? -1 : user.version(), user == null ? null : tokenHash,
                    now, expires, settings.rateLimit(), settings.rateWindow().toMillis());
            if (!issued.allowed()) return new RequestResult(true, Math.max(1L, (issued.retryAfterMillis() + 999) / 1000));
            if (issued.tokenIssued() && user != null) {
                try {
                    notifier.send(user.email(), user.displayName(), rawToken, Instant.ofEpochMilli(expires));
                } catch (Exception deliveryFailure) {
                    // Never leak recipient/token/provider detail into logs or the public response.
                    LOG.warn("Password reset notification delivery failed; causeType={}", deliveryFailure.getClass().getName());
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

    static String fingerprint(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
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

    public record RequestResult(boolean rateLimited, long retryAfterSeconds) { }
    public static final class DisabledException extends IllegalStateException { }
}
''')

write('core/src/main/java/icu/funkye/clever/auth/PasswordResetApi.java', '''package icu.funkye.clever.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.Router;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;

/** Context Forge-compatible public password recovery endpoints. */
public final class PasswordResetApi {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> NO_STORE = Map.of(
            "content-type", "application/json; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private final PasswordResetService service;

    public PasswordResetApi(PasswordResetService service) { this.service = Objects.requireNonNull(service, "service"); }

    public void register(Router router) {
        router.post("/auth/email/forgot-password", this::forgot);
        router.get("/auth/email/reset-password/{token}", this::inspect);
        router.post("/auth/email/reset-password/{token}", this::complete);
    }

    GatewayResponse forgot(GatewayRequest request) {
        try {
            JsonNode body = JSON.readTree(request.body());
            if (body == null || !body.isObject() || !body.path("email").isTextual()) return error(400, "email is required");
            PasswordResetService.RequestResult result = service.request(body.path("email").asText());
            if (result.rateLimited()) {
                return new GatewayResponse(429, Map.of(
                        "content-type", "application/json; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache",
                        "retry-after", Long.toString(result.retryAfterSeconds())),
                        json(true, "Too many password reset requests; try again later"));
            }
            return GatewayResponse.json(200, JSON.createObjectNode().put("success", true)
                    .put("message", "If this email is registered, you will receive a reset link.").toString());
        } catch (PasswordResetService.DisabledException e) {
            return error(403, "Password reset is disabled");
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "Password reset service unavailable");
        }
    }

    GatewayResponse inspect(GatewayRequest request) {
        try {
            PasswordResetStore.Inspection inspection = service.inspect(request.pathParam("token"));
            return switch (inspection.state()) {
                case VALID -> GatewayResponse.json(200, JSON.createObjectNode().put("valid", true)
                        .put("message", "Reset token is valid")
                        .put("expires_at", Instant.ofEpochMilli(inspection.expiresAtEpochMillis()).toString()).toString());
                case EXPIRED -> error(410, "Password reset token has expired");
                case USED, STALE, INVALID -> error(400, "Password reset token is invalid or has already been used");
            };
        } catch (PasswordResetService.DisabledException e) {
            return error(403, "Password reset is disabled");
        } catch (Exception e) {
            return error(500, "Password reset service unavailable");
        }
    }

    GatewayResponse complete(GatewayRequest request) {
        char[] replacement = null;
        char[] confirmation = null;
        try {
            JsonNode body = JSON.readTree(request.body());
            if (body == null || !body.isObject() || !body.path("new_password").isTextual()) return error(400, "new_password is required");
            replacement = body.path("new_password").asText().toCharArray();
            if (body.has("confirm_password")) {
                if (!body.path("confirm_password").isTextual()) return error(400, "confirm_password must be a string");
                confirmation = body.path("confirm_password").asText().toCharArray();
                if (!Arrays.equals(replacement, confirmation)) return error(400, "new_password and confirm_password must match");
            }
            PasswordResetStore.Completion result = service.complete(request.pathParam("token"), replacement);
            return switch (result) {
                case COMPLETED -> GatewayResponse.json(200, JSON.createObjectNode().put("success", true)
                        .put("message", "Password reset successfully").toString());
                case EXPIRED -> error(410, "Password reset token has expired");
                case USED, STALE, INVALID -> error(400, "Password reset token is invalid or has already been used");
            };
        } catch (PasswordResetService.DisabledException e) {
            return error(403, "Password reset is disabled");
        } catch (IllegalArgumentException e) {
            return error(400, e.getMessage());
        } catch (Exception e) {
            return error(500, "Password reset service unavailable");
        } finally {
            if (replacement != null) Arrays.fill(replacement, '\0');
            if (confirmation != null) Arrays.fill(confirmation, '\0');
        }
    }

    private static GatewayResponse error(int status, String detail) {
        return new GatewayResponse(status, NO_STORE, JSON.createObjectNode().put("detail", detail).toString().getBytes(StandardCharsets.UTF_8));
    }
    private static byte[] json(boolean success, String detail) {
        return JSON.createObjectNode().put("success", success).put("detail", detail).toString().getBytes(StandardCharsets.UTF_8);
    }
}
''')

write('core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcPasswordResetStore.java', '''package icu.funkye.clever.persistence.jdbc;

import icu.funkye.clever.auth.PasswordResetStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.util.UUID;
import javax.sql.DataSource;

/** Portable JDBC password-reset authority with multi-replica rate/token/user fencing. */
public final class JdbcPasswordResetStore implements PasswordResetStore {
    private final DataSource dataSource;
    public JdbcPasswordResetStore(DataSource dataSource) {
        if (dataSource == null) throw new IllegalArgumentException("dataSource is required");
        this.dataSource = dataSource;
    }

    @Override
    public IssueResult issue(String identifierHash, String userId, long userVersion, String tokenHash,
                             long now, long expiresAt, int rateLimit, long rateWindowMillis) throws Exception {
        requireHash(identifierHash, "identifierHash");
        if (userId != null) requireHash(tokenHash, "tokenHash");
        if (userId == null && tokenHash != null) throw new IllegalArgumentException("tokenHash requires userId");
        if (now <= 0 || expiresAt <= now || rateLimit < 1 || rateWindowMillis <= 0) throw new IllegalArgumentException("invalid reset issue arguments");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                Rate rate = lockRate(c, identifierHash);
                if (rate == null) {
                    Savepoint sp = c.setSavepoint();
                    try (PreparedStatement insert = c.prepareStatement(
                            "INSERT INTO clever_password_reset_rate(identifier_hash,window_started_at,request_count,updated_at) VALUES(?,?,?,?)")) {
                        insert.setString(1, identifierHash); insert.setLong(2, now); insert.setInt(3, 1); insert.setLong(4, now);
                        insert.executeUpdate();
                        rate = new Rate(now, 1);
                    } catch (SQLException e) {
                        if (!integrity(e)) throw e;
                        c.rollback(sp);
                        rate = lockRate(c, identifierHash);
                        if (rate == null) throw e;
                    }
                }
                if (rate.windowStartedAt + rateWindowMillis <= now) {
                    try (PreparedStatement reset = c.prepareStatement(
                            "UPDATE clever_password_reset_rate SET window_started_at=?,request_count=1,updated_at=? WHERE identifier_hash=?")) {
                        reset.setLong(1, now); reset.setLong(2, now); reset.setString(3, identifierHash); reset.executeUpdate();
                    }
                    rate = new Rate(now, 1);
                } else if (rate.requestCount >= rateLimit) {
                    c.commit();
                    return new IssueResult(false, false, Math.max(1L, rate.windowStartedAt + rateWindowMillis - now));
                } else if (rate.requestCount > 0) {
                    try (PreparedStatement increment = c.prepareStatement(
                            "UPDATE clever_password_reset_rate SET request_count=request_count+1,updated_at=? WHERE identifier_hash=?")) {
                        increment.setLong(1, now); increment.setString(2, identifierHash); increment.executeUpdate();
                    }
                }

                boolean tokenIssued = false;
                if (userId != null) {
                    long actualVersion = -1;
                    boolean eligible = false;
                    try (PreparedStatement user = c.prepareStatement(
                            "SELECT password_hash,enabled,version FROM clever_user WHERE id=? FOR UPDATE")) {
                        user.setString(1, userId);
                        try (ResultSet rs = user.executeQuery()) {
                            if (rs.next()) {
                                String passwordHash = rs.getString(1);
                                eligible = rs.getBoolean(2) && passwordHash != null && !passwordHash.isBlank();
                                actualVersion = rs.getLong(3);
                            }
                        }
                    }
                    if (eligible && actualVersion == userVersion) {
                        try (PreparedStatement supersede = c.prepareStatement(
                                "UPDATE clever_password_reset_token SET consumed_at=? WHERE user_id=? AND consumed_at=0")) {
                            supersede.setLong(1, now); supersede.setString(2, userId); supersede.executeUpdate();
                        }
                        try (PreparedStatement insert = c.prepareStatement("""
                                INSERT INTO clever_password_reset_token
                                (token_hash,user_id,user_version,expires_at,consumed_at,created_at)
                                VALUES(?,?,?,?,0,?)
                                """)) {
                            insert.setString(1, tokenHash); insert.setString(2, userId); insert.setLong(3, userVersion);
                            insert.setLong(4, expiresAt); insert.setLong(5, now); insert.executeUpdate();
                        }
                        tokenIssued = true;
                    }
                }
                c.commit();
                return new IssueResult(true, tokenIssued, 0);
            } catch (Exception e) {
                try { c.rollback(); } catch (Exception ignored) { }
                throw e;
            }
        }
    }

    @Override
    public Inspection inspect(String tokenHash, long now) throws Exception {
        requireHash(tokenHash, "tokenHash");
        try (Connection c = dataSource.getConnection(); PreparedStatement ps = c.prepareStatement(
                "SELECT t.user_version,t.expires_at,t.consumed_at,u.enabled,u.version,u.password_hash "
                        + "FROM clever_password_reset_token t LEFT JOIN clever_user u ON u.id=t.user_id WHERE t.token_hash=?")) {
            ps.setString(1, tokenHash);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return new Inspection(TokenState.INVALID, 0);
                long expiresAt = rs.getLong(2);
                if (rs.getLong(3) > 0) return new Inspection(TokenState.USED, expiresAt);
                if (expiresAt <= now) return new Inspection(TokenState.EXPIRED, expiresAt);
                String hash = rs.getString(6);
                if (!rs.getBoolean(4) || rs.getLong(5) != rs.getLong(1) || hash == null || hash.isBlank()) {
                    return new Inspection(TokenState.STALE, expiresAt);
                }
                return new Inspection(TokenState.VALID, expiresAt);
            }
        }
    }

    @Override
    public Completion complete(String tokenHash, String newPasswordHash, long now, long revokedAt,
                               boolean invalidateSessions) throws Exception {
        requireHash(tokenHash, "tokenHash");
        if (newPasswordHash == null || newPasswordHash.isBlank() || now <= 0 || revokedAt <= 0) throw new IllegalArgumentException("invalid reset completion arguments");
        try (Connection c = dataSource.getConnection()) {
            c.setAutoCommit(false);
            try {
                String userId;
                long issuedVersion;
                long expiresAt;
                long consumedAt;
                try (PreparedStatement token = c.prepareStatement(
                        "SELECT user_id,user_version,expires_at,consumed_at FROM clever_password_reset_token WHERE token_hash=? FOR UPDATE")) {
                    token.setString(1, tokenHash);
                    try (ResultSet rs = token.executeQuery()) {
                        if (!rs.next()) { c.rollback(); return Completion.INVALID; }
                        userId = rs.getString(1); issuedVersion = rs.getLong(2); expiresAt = rs.getLong(3); consumedAt = rs.getLong(4);
                    }
                }
                if (consumedAt > 0) { c.rollback(); return Completion.USED; }
                if (expiresAt <= now) { c.rollback(); return Completion.EXPIRED; }
                long actualVersion = -1;
                boolean eligible = false;
                try (PreparedStatement user = c.prepareStatement(
                        "SELECT password_hash,enabled,version FROM clever_user WHERE id=? FOR UPDATE")) {
                    user.setString(1, userId);
                    try (ResultSet rs = user.executeQuery()) {
                        if (rs.next()) {
                            String current = rs.getString(1);
                            eligible = rs.getBoolean(2) && current != null && !current.isBlank();
                            actualVersion = rs.getLong(3);
                        }
                    }
                }
                if (!eligible || actualVersion != issuedVersion) {
                    try (PreparedStatement consume = c.prepareStatement(
                            "UPDATE clever_password_reset_token SET consumed_at=? WHERE token_hash=? AND consumed_at=0")) {
                        consume.setLong(1, now); consume.setString(2, tokenHash); consume.executeUpdate();
                    }
                    c.commit();
                    return Completion.STALE;
                }
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE clever_user SET password_hash=?,updated_at=?,version=version+1 WHERE id=? AND version=?")) {
                    update.setString(1, newPasswordHash); update.setLong(2, now); update.setString(3, userId); update.setLong(4, issuedVersion);
                    if (update.executeUpdate() != 1) { c.rollback(); return Completion.STALE; }
                }
                if (invalidateSessions) {
                    try (PreparedStatement revoke = c.prepareStatement(
                            "UPDATE clever_session_token SET revoked_at=? WHERE user_id=? AND revoked_at=0")) {
                        revoke.setLong(1, revokedAt); revoke.setString(2, userId); revoke.executeUpdate();
                    }
                }
                try (PreparedStatement clear = c.prepareStatement("DELETE FROM clever_login_failure WHERE user_id=?")) {
                    clear.setString(1, userId); clear.executeUpdate();
                }
                try (PreparedStatement consumeAll = c.prepareStatement(
                        "UPDATE clever_password_reset_token SET consumed_at=? WHERE user_id=? AND consumed_at=0")) {
                    consumeAll.setLong(1, now); consumeAll.setString(2, userId); consumeAll.executeUpdate();
                }
                c.commit();
                return Completion.COMPLETED;
            } catch (Exception e) {
                try { c.rollback(); } catch (Exception ignored) { }
                throw e;
            }
        }
    }

    private static Rate lockRate(Connection c, String hash) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "SELECT window_started_at,request_count FROM clever_password_reset_rate WHERE identifier_hash=? FOR UPDATE")) {
            ps.setString(1, hash);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? new Rate(rs.getLong(1), rs.getInt(2)) : null; }
        }
    }
    private static void requireHash(String value, String name) {
        if (value == null || !value.matches("[0-9a-f]{64}")) throw new IllegalArgumentException(name + " must be a SHA-256 fingerprint");
    }
    private static boolean integrity(SQLException e) { return e.getSQLState() != null && e.getSQLState().startsWith("23"); }
    private record Rate(long windowStartedAt, int requestCount) { }
}
''')

# Register store + module-local migration 3.
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''import icu.funkye.clever.auth.LoginProtectionStore;\nimport icu.funkye.clever.auth.SessionTokenStore;\n''',
'''import icu.funkye.clever.auth.LoginProtectionStore;\nimport icu.funkye.clever.auth.PasswordResetStore;\nimport icu.funkye.clever.auth.SessionTokenStore;\n''')
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;\n''',
'''import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;\nimport icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;\n''')
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''        stores.add(LocalCredentialStore.class, new JdbcLocalCredentialStore(context.dataSource()));\n''',
'''        stores.add(LocalCredentialStore.class, new JdbcLocalCredentialStore(context.dataSource()));\n        stores.add(PasswordResetStore.class, new JdbcPasswordResetStore(context.dataSource()));\n''')
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''                new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables),\n                new JdbcMigration(2, "Authoritative interactive session JTI catalog", AuthJdbcModule::createSessionTables));\n''',
'''                new JdbcMigration(1, "Durable interactive login failure lockout", AuthJdbcModule::createTables),\n                new JdbcMigration(2, "Authoritative interactive session JTI catalog", AuthJdbcModule::createSessionTables),\n                new JdbcMigration(3, "One-time password reset token and rate-limit authority", AuthJdbcModule::createPasswordResetTables));\n''')
replace_once('core/src/main/java/icu/funkye/clever/persistence/AuthJdbcModule.java',
'''    private static void ensureIndex(Connection connection, String index, String table, String... columns)\n''',
'''    private static void createPasswordResetTables(Connection connection) throws java.sql.SQLException {\n        try (Statement statement = connection.createStatement()) {\n            statement.execute("""\n                    CREATE TABLE IF NOT EXISTS clever_password_reset_rate (\n                      identifier_hash CHAR(64) PRIMARY KEY,\n                      window_started_at BIGINT NOT NULL,\n                      request_count INTEGER NOT NULL,\n                      updated_at BIGINT NOT NULL\n                    )\n                    """);\n            statement.execute("""\n                    CREATE TABLE IF NOT EXISTS clever_password_reset_token (\n                      token_hash CHAR(64) PRIMARY KEY,\n                      user_id VARCHAR(36) NOT NULL,\n                      user_version BIGINT NOT NULL,\n                      expires_at BIGINT NOT NULL,\n                      consumed_at BIGINT NOT NULL,\n                      created_at BIGINT NOT NULL,\n                      FOREIGN KEY(user_id) REFERENCES clever_user(id) ON DELETE CASCADE\n                    )\n                    """);\n        }\n        ensureIndex(connection, "idx_clever_password_reset_user", "clever_password_reset_token", "user_id");\n        ensureIndex(connection, "idx_clever_password_reset_expiry", "clever_password_reset_token", "expires_at");\n    }\n\n    private static void ensureIndex(Connection connection, String index, String table, String... columns)\n''')

# Wire one process-wide policy/settings/service/notifier.
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''import icu.funkye.clever.auth.PasswordPolicySettings;\nimport icu.funkye.clever.auth.LoginProtectionSettings;\n''',
'''import icu.funkye.clever.auth.PasswordPolicySettings;\nimport icu.funkye.clever.auth.PasswordResetApi;\nimport icu.funkye.clever.auth.PasswordResetNotifier;\nimport icu.funkye.clever.auth.PasswordResetService;\nimport icu.funkye.clever.auth.PasswordResetSettings;\nimport icu.funkye.clever.auth.PasswordResetStore;\nimport icu.funkye.clever.auth.SmtpPasswordResetNotifier;\nimport icu.funkye.clever.auth.LoginProtectionSettings;\n''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        PasswordPolicy passwordPolicy = new PasswordPolicy(PasswordPolicySettings.fromSystem());\n        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));\n''',
'''        PasswordPolicy passwordPolicy = new PasswordPolicy(PasswordPolicySettings.fromSystem());\n        PasswordResetSettings passwordResetSettings = PasswordResetSettings.fromSystem();\n        PasswordResetStore passwordResets = stores.require(PasswordResetStore.class);\n        PasswordResetNotifier passwordResetNotifier = passwordResetSettings.smtp().enabled()\n                ? new SmtpPasswordResetNotifier(passwordResetSettings.smtp()) : PasswordResetNotifier.disabled();\n        PasswordResetService passwordResetService = new PasswordResetService(\n                identities, passwordResets, passwordPolicy, passwordResetSettings, passwordResetNotifier);\n        SessionTokenService sessions = new SessionTokenService(stores.require(SessionTokenStore.class));\n''')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
'''        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings, passwordPolicy).register(router);\n''',
'''        new PasswordApi(auth, identities, localCredentials, loginProtection, loginProtectionSettings, passwordPolicy).register(router);\n        new PasswordResetApi(passwordResetService).register(router);\n''')

# Schema regression checks without changing core migration version expectations.
replace_once('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java',
'''        assertProviderNeutralTaskBinding(ds);\n        assertMigrationHistory(ds);\n''',
'''        assertProviderNeutralTaskBinding(ds);\n        assertPasswordResetSchema(ds);\n        assertMigrationHistory(ds);\n''')
# replace second occurrence manually after first replacement
text = read('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
needle = '''        assertProviderNeutralTaskBinding(ds);\n        assertMigrationHistory(ds);\n'''
if text.count(needle) != 1: raise SystemExit('second schema assertion anchor missing')
text = text.replace(needle, '''        assertProviderNeutralTaskBinding(ds);\n        assertPasswordResetSchema(ds);\n        assertMigrationHistory(ds);\n''', 1)
anchor = '''    private static void assertPortableHashColumns(DataSource ds) throws Exception {\n'''
helper = '''    private static void assertPasswordResetSchema(DataSource ds) throws Exception {\n        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {\n            try (ResultSet rs = s.executeQuery("SELECT token_hash,user_id,user_version,expires_at,consumed_at,created_at FROM clever_password_reset_token WHERE 1=0")) {\n                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(6);\n            }\n            try (ResultSet rs = s.executeQuery("SELECT identifier_hash,window_started_at,request_count,updated_at FROM clever_password_reset_rate WHERE 1=0")) {\n                assertThat(rs.getMetaData().getColumnCount()).isEqualTo(4);\n            }\n        }\n    }\n\n    private static void assertPortableHashColumns(DataSource ds) throws Exception {\n'''
text = read('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java')
if text.count(anchor) != 1: raise SystemExit('schema helper anchor missing')
write('core/src/test/java/icu/funkye/clever/persistence/JdbcSchemaMigratorTest.java', text.replace(anchor, helper, 1))

write('core/src/test/java/icu/funkye/clever/auth/PasswordResetSettingsTest.java', '''package icu.funkye.clever.auth;\n\nimport static org.assertj.core.api.Assertions.assertThat;\nimport static org.assertj.core.api.Assertions.assertThatThrownBy;\n\nimport java.time.Duration;\nimport java.util.Map;\nimport org.junit.jupiter.api.Test;\n\nclass PasswordResetSettingsTest {\n    @Test void defaultsMatchContextForgeRecoveryContract() {\n        PasswordResetSettings settings = PasswordResetSettings.from(Map.of());\n        assertThat(settings.enabled()).isTrue();\n        assertThat(settings.tokenExpiry()).isEqualTo(Duration.ofMinutes(60));\n        assertThat(settings.rateLimit()).isEqualTo(5);\n        assertThat(settings.rateWindow()).isEqualTo(Duration.ofMinutes(15));\n        assertThat(settings.invalidateSessions()).isTrue();\n        assertThat(settings.minimumResponse()).isEqualTo(Duration.ofMillis(250));\n        assertThat(settings.smtp().enabled()).isFalse();\n    }\n\n    @Test void acceptsContextForgeAliasesAndStrictSmtpConfiguration() {\n        PasswordResetSettings settings = PasswordResetSettings.from(Map.of(\n                "PASSWORD_RESET_RATE_LIMIT", "7", "PASSWORD_RESET_MIN_RESPONSE_MS", "10",\n                "SMTP_ENABLED", "true", "SMTP_HOST", "mail.example.com", "SMTP_PORT", "465",\n                "SMTP_FROM_EMAIL", "noreply@example.com", "SMTP_FROM_NAME", "Clever Ops",\n                "SMTP_USE_TLS", "false", "SMTP_USE_SSL", "true", "SMTP_USER", "u", "SMTP_PASSWORD", "p",\n                "UI_BASE_URL", "https://ui.example.com/base"));\n        assertThat(settings.rateLimit()).isEqualTo(7);\n        assertThat(settings.smtp().ssl()).isTrue();\n        assertThat(settings.smtp().resetUrl("abc")).isEqualTo("https://ui.example.com/base/reset-password/abc");\n    }\n\n    @Test void rejectsAmbiguousTlsAndHeaderInjection() {\n        assertThatThrownBy(() -> PasswordResetSettings.from(Map.of(\n                "SMTP_ENABLED", "true", "SMTP_HOST", "mail.example.com", "SMTP_FROM_EMAIL", "x@example.com",\n                "SMTP_USE_TLS", "true", "SMTP_USE_SSL", "true", "UI_BASE_URL", "https://ui.example.com")))\n                .isInstanceOf(IllegalArgumentException.class);\n        assertThatThrownBy(() -> PasswordResetSettings.validateMailbox("victim@example.com\\r\\nBCC:x@example.com", "email"))\n                .isInstanceOf(IllegalArgumentException.class);\n    }\n}\n''')

write('core/src/test/java/icu/funkye/clever/persistence/JdbcPasswordResetStoreTest.java', r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcLoginProtectionStore;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcPasswordResetStoreTest {
    @Test void completionIsOneTimeAndAtomicallyRevokesSessionsAndClearsLockout() throws Exception {
        Fixture f = fixture("atomic");
        f.sessions.createForUserVersion(new SessionTokenRecord("jti-atomic", "u1", 1, 1000, 0), 0);
        f.failures.recordFailure("u1", 1_000, 1, 60_000);
        assertThat(f.reset.issue(hash("user@example.com"), "u1", 0, hash("token-one"), 2_000, 60_000, 5, 60_000).tokenIssued()).isTrue();
        assertThat(f.reset.complete(hash("token-one"), "new-hash", 3_000, 3, true)).isEqualTo(PasswordResetStore.Completion.COMPLETED);
        assertThat(f.reset.complete(hash("token-one"), "other-hash", 4_000, 4, true)).isEqualTo(PasswordResetStore.Completion.USED);
        assertThat(f.sessions.find("jti-atomic")).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(3L);
        assertThat(f.failures.isLocked("u1", 3_000)).isFalse();
        try (Connection c = f.ds.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='u1'")) {
            assertThat(rs.next()).isTrue(); assertThat(rs.getString(1)).isEqualTo("new-hash"); assertThat(rs.getLong(2)).isEqualTo(1L);
        }
    }

    @Test void staleUserVersionMakesOutstandingTokenUnusable() throws Exception {
        Fixture f = fixture("stale");
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("token-two"), 2_000, 60_000, 5, 60_000);
        try (Connection c = f.ds.getConnection(); Statement s = c.createStatement()) { s.executeUpdate("UPDATE clever_user SET version=1 WHERE id='u1'"); }
        assertThat(f.reset.inspect(hash("token-two"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.STALE);
        assertThat(f.reset.complete(hash("token-two"), "new-hash", 3_000, 3, true)).isEqualTo(PasswordResetStore.Completion.STALE);
        assertThat(f.reset.inspect(hash("token-two"), 3_001).state()).isEqualTo(PasswordResetStore.TokenState.USED);
    }

    @Test void issuingANewerTokenSupersedesOlderToken() throws Exception {
        Fixture f = fixture("supersede");
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("old-token"), 2_000, 60_000, 5, 60_000);
        f.reset.issue(hash("user@example.com"), "u1", 0, hash("new-token"), 2_100, 60_000, 5, 60_000);
        assertThat(f.reset.inspect(hash("old-token"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.USED);
        assertThat(f.reset.inspect(hash("new-token"), 3_000).state()).isEqualTo(PasswordResetStore.TokenState.VALID);
    }

    @Test void rateLimitIsReplicaSafeUnderConcurrentRequests() throws Exception {
        Fixture f = fixture("rate");
        JdbcPasswordResetStore other = new JdbcPasswordResetStore(f.ds);
        CountDownLatch start = new CountDownLatch(1);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = executor.submit(() -> { start.await(); return f.reset.issue(hash("rate@example.com"), null, -1, null, 2_000, 60_000, 1, 60_000); });
            var b = executor.submit(() -> { start.await(); return other.issue(hash("rate@example.com"), null, -1, null, 2_000, 60_000, 1, 60_000); });
            start.countDown();
            int allowed = (a.get().allowed() ? 1 : 0) + (b.get().allowed() ? 1 : 0);
            assertThat(allowed).isEqualTo(1);
        }
    }

    private static Fixture fixture(String name) throws Exception {
        DataSource ds = new D("jdbc:h2:mem:reset-" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('u1','user','user@example.com','User','old-hash',TRUE,FALSE,1,1,0)");
        }
        return new Fixture(ds, new JdbcPasswordResetStore(ds), new JdbcSessionTokenStore(ds), new JdbcLoginProtectionStore(ds));
    }
    private static String hash(String value) { return icu.funkye.clever.auth.PasswordResetService.fingerprint(value); }
    private record Fixture(DataSource ds, JdbcPasswordResetStore reset, JdbcSessionTokenStore sessions, JdbcLoginProtectionStore failures) { }
    private record D(String url) implements DataSource {
        @Override public Connection getConnection() throws SQLException { return DriverManager.getConnection(url, "sa", ""); }
        @Override public Connection getConnection(String u,String p) throws SQLException { return DriverManager.getConnection(url,u,p); }
        @Override public PrintWriter getLogWriter(){return null;} @Override public void setLogWriter(PrintWriter out){}
        @Override public void setLoginTimeout(int s){} @Override public int getLoginTimeout(){return 0;}
        @Override public Logger getParentLogger() throws SQLFeatureNotSupportedException {throw new SQLFeatureNotSupportedException();}
        @Override public <T>T unwrap(Class<T> i)throws SQLException{throw new SQLException();} @Override public boolean isWrapperFor(Class<?> i){return false;}
    }
}
''')

write('core/src/test/java/icu/funkye/clever/auth/PasswordResetApiE2ETest.java', r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import icu.funkye.clever.persistence.AuthJdbcModule;
import icu.funkye.clever.persistence.JdbcSchemaMigrator;
import icu.funkye.clever.persistence.StandardDatabaseDialect;
import icu.funkye.clever.persistence.jdbc.JdbcIdentityStore;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.routing.GatewayRequest;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PasswordResetApiE2ETest {
    @Test void knownAndUnknownEmailsReturnIdenticalGenericResponseAndOnlyKnownUserGetsToken() throws Exception {
        try (Fixture f = fixture("enumeration", 5, true)) {
            var known = f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"USER@example.com\"}"));
            String token = f.token.get();
            var unknown = f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"missing@example.com\"}"));
            assertThat(known.status()).isEqualTo(200); assertThat(unknown.status()).isEqualTo(200);
            assertThat(known.body()).isEqualTo(unknown.body()); assertThat(token).isNotBlank();
            try (Connection c = f.ds.getConnection(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT token_hash FROM clever_password_reset_token")) {
                assertThat(rs.next()).isTrue(); assertThat(rs.getString(1)).isEqualTo(PasswordResetService.fingerprint(token));
                assertThat(rs.getString(1)).doesNotContain(token);
            }
            assertThat(f.parkedNanos.get()).isGreaterThanOrEqualTo(Duration.ofMillis(250).toNanos());
        }
    }

    @Test void validTokenEnforcesSharedPasswordPolicyThenResetsAndCannotReplay() throws Exception {
        try (Fixture f = fixture("complete", 5, true)) {
            f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}"));
            String token = f.token.get();
            var valid = f.api.inspect(request("/auth/email/reset-password/" + token, null, token));
            assertThat(valid.status()).isEqualTo(200);
            var weak = f.api.complete(request("/auth/email/reset-password/" + token, "{\"new_password\":\"short\"}", token));
            assertThat(weak.status()).isEqualTo(400);
            var ok = f.api.complete(request("/auth/email/reset-password/" + token,
                    "{\"new_password\":\"replacement-password-123\",\"confirm_password\":\"replacement-password-123\"}", token));
            assertThat(ok.status()).isEqualTo(200);
            assertThat(f.api.inspect(request("/auth/email/reset-password/" + token, null, token)).status()).isEqualTo(400);
            UserRecord user = f.identities.findUserById("u1").orElseThrow();
            assertThat(PasswordHasher.verify("replacement-password-123".toCharArray(), user.passwordHash())).isTrue();
        }
    }

    @Test void rateLimitIsGenericForKnownAndUnknownIdentifiers() throws Exception {
        try (Fixture f = fixture("limit", 1, true)) {
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}")).status()).isEqualTo(200);
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}")).status()).isEqualTo(429);
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"missing@example.com\"}")).status()).isEqualTo(200);
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"missing@example.com\"}")).status()).isEqualTo(429);
        }
    }

    @Test void disabledRecoveryRejectsAllPublicRecoveryEndpoints() throws Exception {
        try (Fixture f = fixture("disabled", 5, false)) {
            assertThat(f.api.forgot(request("/auth/email/forgot-password", "{\"email\":\"user@example.com\"}")).status()).isEqualTo(403);
            assertThat(f.api.inspect(request("/auth/email/reset-password/x", null, "x")).status()).isEqualTo(403);
            assertThat(f.api.complete(request("/auth/email/reset-password/x", "{\"new_password\":\"replacement-password-123\"}", "x")).status()).isEqualTo(403);
        }
    }

    private static Fixture fixture(String name, int limit, boolean enabled) throws Exception {
        HikariConfig hc = new HikariConfig(); hc.setJdbcUrl("jdbc:h2:mem:reset-api-" + name + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"); hc.setUsername("sa"); hc.setPassword("");
        HikariDataSource ds = new HikariDataSource(hc);
        new JdbcSchemaMigrator(ds, StandardDatabaseDialect.H2, List.of(new AuthJdbcModule())).migrate();
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('u1','user','user@example.com','User','" + hash("initial-password-123") + "',TRUE,FALSE,1,1,0)");
        }
        JdbcIdentityStore identities = new JdbcIdentityStore(ds);
        JdbcPasswordResetStore store = new JdbcPasswordResetStore(ds);
        AtomicReference<String> token = new AtomicReference<>();
        PasswordResetNotifier notifier = (email, display, raw, expires) -> token.set(raw);
        PasswordResetSettings settings = new PasswordResetSettings(enabled, Duration.ofMinutes(60), limit,
                Duration.ofMinutes(15), true, Duration.ofMillis(250),
                new PasswordResetSettings.Smtp(false, null, 587, null, null, null, "Clever", true, false, Duration.ofSeconds(5), null));
        AtomicLong now = new AtomicLong(10_000);
        AtomicLong nano = new AtomicLong(0);
        AtomicLong parked = new AtomicLong();
        PasswordResetService service = new PasswordResetService(identities, store, PasswordPolicy.defaults(), settings,
                notifier, new SecureRandom(), now::get, nano::get, nanos -> { parked.addAndGet(nanos); nano.addAndGet(nanos); });
        return new Fixture(ds, identities, new PasswordResetApi(service), token, parked);
    }
    private static String hash(String raw) { char[] chars=raw.toCharArray(); try{return PasswordHasher.hash(chars);}finally{java.util.Arrays.fill(chars,'\0');} }
    private static GatewayRequest request(String path, String body) { return request(path, body, path.substring(path.lastIndexOf('/')+1)); }
    private static GatewayRequest request(String path, String body, String token) {
        Map<String,String> params = path.contains("reset-password/") ? Map.of("token", token) : Map.of();
        return new GatewayRequest("POST", path, Map.of(), params, null,
                body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), null);
    }
    private record Fixture(HikariDataSource ds, JdbcIdentityStore identities, PasswordResetApi api,
                           AtomicReference<String> token, AtomicLong parkedNanos) implements AutoCloseable { @Override public void close(){ds.close();} }
}
''')

write('core/src/test/java/icu/funkye/clever/auth/SmtpPasswordResetNotifierTest.java', r'''package icu.funkye.clever.auth;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.ServerSocket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import org.junit.jupiter.api.Test;

class SmtpPasswordResetNotifierTest {
    @Test void disabledNotifierDoesNotOpenNetworkConnection() throws Exception {
        var settings = new PasswordResetSettings.Smtp(false, "127.0.0.1", 1, null, null, null, "Clever", false, false, Duration.ofMillis(100), null);
        new SmtpPasswordResetNotifier(settings).send("user@example.com", "User", "A".repeat(43), Instant.now());
    }

    @Test void plainSmtpDeliveryUsesFixedHeadersAndOneTimeResetUrl() throws Exception {
        List<String> transcript = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        try (ServerSocket server = new ServerSocket(0)) {
            Thread.ofVirtual().start(() -> {
                try (var socket = server.accept();
                     var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
                     var out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8))) {
                    reply(out, "220 test");
                    boolean data = false;
                    String line;
                    while ((line = in.readLine()) != null) {
                        transcript.add(line);
                        if (data) { if (line.equals(".")) { data=false; reply(out,"250 queued"); } continue; }
                        if (line.startsWith("EHLO")) reply(out,"250 ok");
                        else if (line.startsWith("MAIL FROM")) reply(out,"250 ok");
                        else if (line.startsWith("RCPT TO")) reply(out,"250 ok");
                        else if (line.equals("DATA")) { data=true; reply(out,"354 go"); }
                        else if (line.equals("QUIT")) { reply(out,"221 bye"); break; }
                    }
                } catch (Exception e) { throw new RuntimeException(e); }
                finally { done.countDown(); }
            });
            var settings = new PasswordResetSettings.Smtp(true, "127.0.0.1", server.getLocalPort(), null, null,
                    "noreply@example.com", "Clever", false, false, Duration.ofSeconds(2), URI.create("https://ui.example.com"));
            String token = "A".repeat(43);
            new SmtpPasswordResetNotifier(settings).send("user@example.com", "User", token, Instant.parse("2030-01-01T00:00:00Z"));
            done.await();
            assertThat(transcript).contains("RCPT TO:<user@example.com>");
            assertThat(transcript).anyMatch(v -> v.equals("https://ui.example.com/reset-password/" + token));
            assertThat(transcript).noneMatch(v -> v.toLowerCase().startsWith("bcc:"));
        }
    }
    private static void reply(BufferedWriter out,String line)throws Exception{out.write(line);out.write("\r\n");out.flush();}
}
''')

write('core/src/test/java/icu/funkye/clever/persistence/JdbcPasswordResetCrossDatabaseTest.java', r'''package icu.funkye.clever.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import icu.funkye.clever.auth.PasswordResetService;
import icu.funkye.clever.auth.PasswordResetStore;
import icu.funkye.clever.auth.SessionTokenRecord;
import icu.funkye.clever.persistence.jdbc.JdbcPasswordResetStore;
import icu.funkye.clever.persistence.jdbc.JdbcSessionTokenStore;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

class JdbcPasswordResetCrossDatabaseTest {
    @Test void mysql() throws Exception { String u=env("CLEVER_TEST_MYSQL_URL"); assumeTrue(u!=null,"real MySQL not configured"); exercise(new D(u,env("CLEVER_TEST_MYSQL_USER"),env("CLEVER_TEST_MYSQL_PASSWORD")),StandardDatabaseDialect.MYSQL); }
    @Test void postgres() throws Exception { String u=env("CLEVER_TEST_POSTGRES_URL"); assumeTrue(u!=null,"real PostgreSQL not configured"); exercise(new D(u,env("CLEVER_TEST_POSTGRES_USER"),env("CLEVER_TEST_POSTGRES_PASSWORD")),StandardDatabaseDialect.POSTGRESQL); }
    private static void exercise(DataSource ds, DatabaseDialect dialect) throws Exception {
        new JdbcSchemaMigrator(ds,dialect,List.of(new AuthJdbcModule())).migrate();
        String id=UUID.randomUUID().toString(); String token="reset-"+UUID.randomUUID();
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){s.executeUpdate("INSERT INTO clever_user(id,username,email,display_name,password_hash,enabled,is_admin,created_at,updated_at,version) VALUES('"+id+"','reset-"+id.substring(0,8)+"','"+id.substring(0,8)+"@example.com','Reset','old-hash',TRUE,FALSE,1,1,0)");}
        JdbcSessionTokenStore sessions=new JdbcSessionTokenStore(ds); sessions.createForUserVersion(new SessionTokenRecord("session-"+id,id,1,1000,0),0);
        JdbcPasswordResetStore store=new JdbcPasswordResetStore(ds);
        assertThat(store.issue(PasswordResetService.fingerprint(id+"@example.com"),id,0,PasswordResetService.fingerprint(token),2_000,60_000,5,60_000).tokenIssued()).isTrue();
        assertThat(store.complete(PasswordResetService.fingerprint(token),"new-hash",3_000,3,true)).isEqualTo(PasswordResetStore.Completion.COMPLETED);
        assertThat(sessions.find("session-"+id)).get().extracting(SessionTokenRecord::revokedAt).isEqualTo(3L);
        try(Connection c=ds.getConnection();Statement s=c.createStatement();ResultSet rs=s.executeQuery("SELECT password_hash,version FROM clever_user WHERE id='"+id+"'")){assertThat(rs.next()).isTrue();assertThat(rs.getString(1)).isEqualTo("new-hash");assertThat(rs.getLong(2)).isEqualTo(1L);}
    }
    private static String env(String n){String v=System.getenv(n);return v==null||v.isBlank()?null:v;}
    private record D(String url,String user,String pass) implements DataSource { @Override public Connection getConnection()throws SQLException{return DriverManager.getConnection(url,user,pass);}@Override public Connection getConnection(String u,String p)throws SQLException{return DriverManager.getConnection(url,u,p);}@Override public PrintWriter getLogWriter(){return null;}@Override public void setLogWriter(PrintWriter o){}@Override public void setLoginTimeout(int s){}@Override public int getLoginTimeout(){return 0;}@Override public Logger getParentLogger()throws SQLFeatureNotSupportedException{throw new SQLFeatureNotSupportedException();}@Override public <T>T unwrap(Class<T>i)throws SQLException{throw new SQLException();}@Override public boolean isWrapperFor(Class<?>i){return false;} }
}
''')

print('materialized secure password reset + SMTP recovery')
