package icu.funkye.clever.llm;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;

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

    Pricing pricing(String provider, String model) throws SQLException;

    Pricing replacePricing(String provider, String model, long version, Price price) throws SQLException;

    BudgetState budget(String team) throws SQLException;

    BudgetState replaceBudget(String team, Budget budget) throws SQLException;

    List<Totals> totals(String team, String caller, String model, String provider) throws SQLException;

    final class Exceeded extends RuntimeException {
        private final long retryAfter;

        public Exceeded(long retryAfter) {
            super("The team LLM spend budget is exhausted.");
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
            super("The selected model target needs a price in the team budget currency.");
        }
    }
}
