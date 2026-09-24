package icu.funkye.clever.persistence.jdbc;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class JdbcNotificationPoisonRetryPolicyTest {
    @Test
    void warnCadenceIsExponentiallySampled() {
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(0)).isFalse();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(1)).isTrue();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(2)).isTrue();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(3)).isFalse();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(4)).isTrue();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(5)).isFalse();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(8)).isTrue();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(16)).isTrue();
        assertThat(JdbcNotificationJournal.shouldWarnPoisonAttempt(17)).isFalse();
    }

    @Test
    void persistedFailureSummaryNeverIncludesExceptionMessage() {
        String summary = JdbcNotificationJournal.summarizeFailure(
                new IllegalStateException("super-secret-payload"));

        assertThat(summary).isEqualTo("IllegalStateException");
        assertThat(summary).doesNotContain("super-secret-payload");
    }
}
