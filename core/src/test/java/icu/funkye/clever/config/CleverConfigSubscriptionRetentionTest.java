package icu.funkye.clever.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class CleverConfigSubscriptionRetentionTest {
    @Test
    void rejectsNonPositiveUpstreamTimeoutsAtConfigurationBoundary() {
        assertThatThrownBy(() -> CleverConfig.validateUpstreamTimeouts(
                Duration.ZERO, Duration.ofSeconds(1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upstreamConnectTimeout");
        assertThatThrownBy(() -> CleverConfig.validateUpstreamTimeouts(
                Duration.ofSeconds(1), Duration.ofMillis(-1)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("upstreamRequestTimeout");
    }

    @Test
    void acceptsPositiveUpstreamTimeouts() {
        assertThatCode(() -> CleverConfig.validateUpstreamTimeouts(
                Duration.ofMillis(1), Duration.ofSeconds(60)))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsJournalRetentionShorterThanMaximumSubscriptionLifetime() {
        assertThatThrownBy(() -> CleverConfig.validateSubscriptionJournalRetention(
                Duration.ofMinutes(30), Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("notificationJournalRetention must be >= subscriptionMaxLifetime");
    }

    @Test
    void acceptsRetentionEqualToOrLongerThanMaximumSubscriptionLifetime() {
        assertThatCode(() -> CleverConfig.validateSubscriptionJournalRetention(
                Duration.ofMinutes(30), Duration.ofMinutes(30)))
                .doesNotThrowAnyException();
        assertThatCode(() -> CleverConfig.validateSubscriptionJournalRetention(
                Duration.ofMinutes(30), Duration.ofHours(1)))
                .doesNotThrowAnyException();
    }
}
