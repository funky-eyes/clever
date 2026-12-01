package icu.funkye.clever.llm;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** Operator-defined estimates. Provider-reported token counts live in the usage store. */
public interface LlmSpendStore {
    enum Currency {
        USD,
        CNY,
        EUR
    }

    record Price(Currency currency, BigDecimal input, BigDecimal cachedInput, BigDecimal output, BigDecimal hold) {
        public Price {
            java.util.Objects.requireNonNull(currency);
            input = amount(input);
            cachedInput = cachedInput == null ? input : amount(cachedInput);
            output = amount(output);
            hold = amount(hold);
            if (hold.signum() == 0 && (input.signum() > 0 || output.signum() > 0 || cachedInput.signum() > 0))
                throw new IllegalArgumentException("Nonzero rates require a positive provisional hold");
        }

        public BigDecimal estimate(LlmUsageStore.Counts counts) {
            long cached = counts.cached() == null ? 0 : counts.cached();
            return input.multiply(BigDecimal.valueOf(counts.input() - cached))
                    .add(cachedInput.multiply(BigDecimal.valueOf(cached)))
                    .add(output.multiply(BigDecimal.valueOf(counts.output())))
                    .movePointLeft(6);
        }
    }

    private static BigDecimal amount(BigDecimal value) {
        if (value != null) value = value.stripTrailingZeros();
        if (value == null
                || value.signum() < 0
                || value.scale() > 6
                || value.compareTo(BigDecimal.valueOf(999_999_999)) > 0)
            throw new IllegalArgumentException("Invalid monetary amount");
        return value;
    }

    record Pricing(long version, Price price) {}

    record Budget(long version, Currency currency, BigDecimal dailyLimit) {
        public Budget {
            java.util.Objects.requireNonNull(currency);
            if (dailyLimit != null) {
                dailyLimit = amount(dailyLimit);
                if (dailyLimit.signum() == 0) throw new IllegalArgumentException("Daily limit must be positive");
            }
        }
    }

    record Totals(Currency currency, BigDecimal estimated, BigDecimal held, BigDecimal uncertain) {
        public BigDecimal charged() {
            return estimated.add(held).add(uncertain);
        }
    }

    record BudgetState(Budget budget, long startsAtMs, long resetsAtMs, Totals totals) {}

    enum Scope {
        CALLER,
        PROVIDER
    }

    enum Enforcement {
        BLOCK,
        WARN
    }

    record ScopedBudget(
            long version, Currency currency, BigDecimal dailyLimit, Enforcement enforcement, List<Integer> thresholds) {
        public ScopedBudget {
            Objects.requireNonNull(currency);
            Objects.requireNonNull(enforcement);
            if (version < 0 || thresholds == null || thresholds.size() > 20)
                throw new IllegalArgumentException("Invalid scoped budget");
            if (thresholds.stream().anyMatch(value -> value == null || value < 1 || value > 200)
                    || new HashSet<>(thresholds).size() != thresholds.size())
                throw new IllegalArgumentException("Thresholds must be distinct percentages from 1 through 200");
            if (dailyLimit != null) {
                dailyLimit = amount(dailyLimit);
                if (dailyLimit.signum() == 0) throw new IllegalArgumentException("Daily limit must be positive");
            } else if (!thresholds.isEmpty()) {
                throw new IllegalArgumentException("Budget alerts require a daily limit");
            }
            thresholds = thresholds.stream().sorted().toList();
        }
    }

    record ScopedBudgetState(ScopedBudget budget, long startsAtMs, long resetsAtMs, Totals totals) {}

    enum AlertStatus {
        PENDING,
        DELIVERED,
        FAILED
    }

    record Alert(
            String id,
            String team,
            Scope scope,
            String subject,
            int thresholdPercent,
            long startsAtMs,
            long resetsAtMs,
            Currency currency,
            BigDecimal limit,
            BigDecimal charged,
            long createdAtMs,
            AlertStatus status,
            int attempts,
            long nextAttemptAtMs) {}

    Pricing pricing(String provider, String model) throws SQLException;

    Pricing replacePricing(String provider, String model, long version, Price price) throws SQLException;

    BudgetState budget(String team) throws SQLException;

    BudgetState replaceBudget(String team, Budget budget) throws SQLException;

    ScopedBudgetState scopedBudget(String team, Scope scope, String subject) throws SQLException;

    ScopedBudgetState replaceScopedBudget(String team, Scope scope, String subject, ScopedBudget budget)
            throws SQLException;

    List<Alert> alerts(String team, int limit) throws SQLException;

    /** Claims a bounded batch. The incremented attempt is the completion fence for its lease. */
    List<Alert> claimPendingAlerts(int limit, long leaseMillis) throws SQLException;

    boolean completeAlert(String id, int attempt, boolean delivered) throws SQLException;

    List<Totals> totals(String team, String caller, String model, String provider) throws SQLException;

    final class Exceeded extends RuntimeException {
        private final long retryAfter;

        public Exceeded(long retryAfter) {
            this(retryAfter, null);
        }

        public Exceeded(long retryAfter, Scope scope) {
            super("The " + budgetScope(scope) + " LLM spend budget is exhausted.");
            this.retryAfter = retryAfter;
        }

        public long retryAfter() {
            return retryAfter;
        }
    }

    final class PriceChanged extends RuntimeException {
        public PriceChanged() {
            super("A target price changed before admission. Resolve the route again.");
        }
    }

    final class PriceRequired extends RuntimeException {
        public PriceRequired() {
            this(null);
        }

        public PriceRequired(Scope scope) {
            super("The selected model target needs a price in the " + budgetScope(scope) + " budget currency.");
        }
    }

    private static String budgetScope(Scope scope) {
        return switch (scope) {
            case CALLER -> "caller";
            case PROVIDER -> "provider";
            case null -> "team";
        };
    }
}
