package icu.funkye.clever.llm;

import java.sql.SQLException;
import java.util.List;

public interface LlmQuotaStore {
    enum Scope {
        CALLER,
        MODEL,
        TARGET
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

    List<LlmQuotaPolicy> policies(String team) throws SQLException;

    LlmQuotaPolicy policy(String team, String id) throws SQLException;

    LlmQuotaPolicy createPolicy(String team, LlmQuotaPolicy.Definition definition) throws SQLException;

    LlmQuotaPolicy replacePolicy(String team, String id, long expected, LlmQuotaPolicy.Definition definition)
            throws SQLException;

    void deletePolicy(String team, String id, long expected) throws SQLException;

    final class Exceeded extends RuntimeException {
        private final long retryAfter;

        private final boolean targetOnly;

        public boolean targetOnly() {
            return targetOnly;
        }

        public Exceeded(long retryAfter) {
            this(retryAfter, false);
        }

        public Exceeded(long retryAfter, boolean targetOnly) {
            super("LLM quota exceeded", null, false, false);
            this.retryAfter = retryAfter;
            this.targetOnly = targetOnly;
        }

        public long retryAfter() {
            return retryAfter;
        }
    }
}
