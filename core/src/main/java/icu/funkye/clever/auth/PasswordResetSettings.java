package icu.funkye.clever.auth;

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
        if (rateLimit < 1 || rateLimit > 100)
            throw new IllegalArgumentException("Password reset rate limit must be between 1 and 100");
        if (rateWindow.compareTo(Duration.ofMinutes(1)) < 0 || rateWindow.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Password reset rate window must be between 1 minute and 1 day");
        }
        if (minimumResponse.isNegative() || minimumResponse.compareTo(Duration.ofSeconds(10)) > 0) {
            throw new IllegalArgumentException("Password reset minimum response must be between 0 and 10 seconds");
        }
    }

    public static PasswordResetSettings fromSystem() {
        return from(icu.funkye.clever.config.RuntimeSettings.getenv());
    }

    static PasswordResetSettings from(Map<String, String> env) {
        Objects.requireNonNull(env, "env");
        boolean enabled = bool(env, "CLEVER_PASSWORD_RESET_ENABLED", "PASSWORD_RESET_ENABLED", true);
        long expiryMinutes =
                number(env, "CLEVER_PASSWORD_RESET_TOKEN_EXPIRY_MINUTES", "PASSWORD_RESET_TOKEN_EXPIRY_MINUTES", 60);
        int rateLimit =
                Math.toIntExact(number(env, "CLEVER_PASSWORD_RESET_RATE_LIMIT", "PASSWORD_RESET_RATE_LIMIT", 5));
        long windowMinutes =
                number(env, "CLEVER_PASSWORD_RESET_RATE_WINDOW_MINUTES", "PASSWORD_RESET_RATE_WINDOW_MINUTES", 15);
        boolean invalidate =
                bool(env, "CLEVER_PASSWORD_RESET_INVALIDATE_SESSIONS", "PASSWORD_RESET_INVALIDATE_SESSIONS", true);
        long minResponseMs =
                number(env, "CLEVER_PASSWORD_RESET_MIN_RESPONSE_MS", "PASSWORD_RESET_MIN_RESPONSE_MS", 250);
        Smtp smtp = Smtp.from(env);
        return new PasswordResetSettings(
                enabled,
                Duration.ofMinutes(expiryMinutes),
                rateLimit,
                Duration.ofMinutes(windowMinutes),
                invalidate,
                Duration.ofMillis(minResponseMs),
                smtp);
    }

    public record Smtp(
            boolean enabled,
            String host,
            int port,
            String username,
            String password,
            String fromEmail,
            String fromName,
            boolean startTls,
            boolean ssl,
            Duration timeout,
            URI resetUrlBase) {
        public Smtp {
            Objects.requireNonNull(timeout, "timeout");
            if (port < 1 || port > 65535) throw new IllegalArgumentException("SMTP port must be between 1 and 65535");
            if (timeout.compareTo(Duration.ofMillis(100)) < 0 || timeout.compareTo(Duration.ofMinutes(1)) > 0) {
                throw new IllegalArgumentException("SMTP timeout must be between 100ms and 1 minute");
            }
            if (startTls && ssl)
                throw new IllegalArgumentException("SMTP STARTTLS and implicit SSL cannot both be enabled");
            if ((username == null) != (password == null))
                throw new IllegalArgumentException("SMTP username/password must be configured together");
            if (enabled) {
                if (host == null || host.isBlank())
                    throw new IllegalArgumentException("SMTP host is required when SMTP is enabled");
                validateMailbox(fromEmail, "SMTP from email");
                if (fromName == null || fromName.isBlank() || containsCtl(fromName))
                    throw new IllegalArgumentException("SMTP from name is invalid");
                if (resetUrlBase == null)
                    throw new IllegalArgumentException("Password reset URL base is required when SMTP is enabled");
                String scheme = resetUrlBase.getScheme();
                if (!("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                        || resetUrlBase.getHost() == null
                        || resetUrlBase.getUserInfo() != null
                        || resetUrlBase.getQuery() != null
                        || resetUrlBase.getFragment() != null) {
                    throw new IllegalArgumentException(
                            "Password reset URL base must be an http(s) origin/path without credentials, query, or fragment");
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
            String url = first(
                    value(env, "CLEVER_PASSWORD_RESET_URL_BASE", "PASSWORD_RESET_URL_BASE"),
                    value(env, "UI_BASE_URL", null));
            URI base = url == null ? null : URI.create(url.trim());
            return new Smtp(
                    enabled, host, port, user, password, from, fromName, tls, ssl, Duration.ofMillis(timeoutMs), base);
        }

        public boolean authenticated() {
            return username != null;
        }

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
        try {
            return Long.parseLong(raw);
        } catch (NumberFormatException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/auth/PasswordResetSettings.java:153", e);
            throw new IllegalArgumentException(primary + " must be an integer", e);
        }
    }

    private static String value(Map<String, String> env, String primary, String alias) {
        String value = primary == null ? null : nonBlank(env.get(primary));
        if (value == null && alias != null) value = nonBlank(env.get(alias));
        return value;
    }

    private static String first(String value, String fallback) {
        return value == null ? fallback : value;
    }

    private static String nonBlank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    static void validateMailbox(String value, String field) {
        if (value == null
                || value.isBlank()
                || value.length() > 320
                || containsCtl(value)
                || value.indexOf(' ') >= 0
                || value.indexOf('@') <= 0
                || value.endsWith("@")) {
            throw new IllegalArgumentException(field + " is invalid");
        }
    }

    private static boolean containsCtl(String value) {
        if (value == null) return false;
        for (int i = 0; i < value.length(); i++) if (value.charAt(i) < 0x20 || value.charAt(i) == 0x7f) return true;
        return false;
    }
}
