package icu.funkye.clever.llm;

import java.sql.SQLException;

public interface LlmQuotaStore {
    enum Scope {
        CALLER,
        MODEL
    }

    record Limits(Long rpm, Long concurrency, Long tpm, Long dailyTokens) {
        public Limits {
            if (invalid(rpm) || invalid(concurrency) || invalid(tpm) || invalid(dailyTokens))
                throw new IllegalArgumentException("Quota limits must be positive");
        }

        private static boolean invalid(Long value) {
            return value != null && value <= 0;
        }

        public boolean enabled() {
            return rpm != null || concurrency != null || tpm != null || dailyTokens != null;
        }
    }

    record Policy(long version, Limits limits) {}

    Policy get(String team, Scope scope, String id) throws SQLException;

    Policy replace(String team, Scope scope, String id, long expected, Limits limits) throws SQLException;

    final class Exceeded extends RuntimeException {
        private final long retryAfter;

        public Exceeded(long retryAfter) {
            super("LLM quota exceeded", null, false, false);
            this.retryAfter = retryAfter;
        }

        public long retryAfter() {
            return retryAfter;
        }
    }
}
