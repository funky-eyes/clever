package icu.funkye.clever.config;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class CleverConfigSubscriptionRetentionTest {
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
