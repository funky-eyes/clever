package icu.funkye.clever.auth;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PasswordResetSettingsTest {
    @Test
    void defaultsMatchContextForgeRecoveryContract() {
        PasswordResetSettings settings = PasswordResetSettings.from(Map.of());
        assertThat(settings.enabled()).isTrue();
        assertThat(settings.tokenExpiry()).isEqualTo(Duration.ofMinutes(60));
        assertThat(settings.rateLimit()).isEqualTo(5);
        assertThat(settings.rateWindow()).isEqualTo(Duration.ofMinutes(15));
        assertThat(settings.invalidateSessions()).isTrue();
        assertThat(settings.minimumResponse()).isEqualTo(Duration.ofMillis(250));
        assertThat(settings.smtp().enabled()).isFalse();
    }

    @Test
    void acceptsContextForgeAliasesAndStrictSmtpConfiguration() {
        PasswordResetSettings settings = PasswordResetSettings.from(Map.ofEntries(
                Map.entry("PASSWORD_RESET_RATE_LIMIT", "7"),
                Map.entry("PASSWORD_RESET_MIN_RESPONSE_MS", "10"),
                Map.entry("SMTP_ENABLED", "true"),
                Map.entry("SMTP_HOST", "mail.example.com"),
                Map.entry("SMTP_PORT", "465"),
                Map.entry("SMTP_FROM_EMAIL", "noreply@example.com"),
                Map.entry("SMTP_FROM_NAME", "Clever Ops"),
                Map.entry("SMTP_USE_TLS", "false"),
                Map.entry("SMTP_USE_SSL", "true"),
                Map.entry("SMTP_USER", "u"),
                Map.entry("SMTP_PASSWORD", "p"),
                Map.entry("UI_BASE_URL", "https://ui.example.com/base")));
        assertThat(settings.rateLimit()).isEqualTo(7);
        assertThat(settings.smtp().ssl()).isTrue();
        assertThat(settings.smtp().resetUrl("abc")).isEqualTo("https://ui.example.com/base/reset-password/abc");
    }

    @Test
    void rejectsAmbiguousTlsAndHeaderInjection() {
        assertThatThrownBy(() -> PasswordResetSettings.from(Map.of(
                        "SMTP_ENABLED",
                        "true",
                        "SMTP_HOST",
                        "mail.example.com",
                        "SMTP_FROM_EMAIL",
                        "x@example.com",
                        "SMTP_USE_TLS",
                        "true",
                        "SMTP_USE_SSL",
                        "true",
                        "UI_BASE_URL",
                        "https://ui.example.com")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(
                        () -> PasswordResetSettings.validateMailbox("victim@example.com\r\nBCC:x@example.com", "email"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
