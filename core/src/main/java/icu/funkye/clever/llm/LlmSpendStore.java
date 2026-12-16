package icu.funkye.clever.llm;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Operator-defined estimates. Provider-reported usage lives in the usage store. */
public interface LlmSpendStore {
    enum Currency {
        USD,
        CNY,
        EUR
    }

    enum Period {
        DAY("day"),
        WEEK("week"),
        MONTH("month"),
        QUARTER("quarter");

        private static final long DAY_MILLIS = 86_400_000L;
        private static final Set<String> TIMEZONES = ZoneId.getAvailableZoneIds();
        private final String wireName;

        Period(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static Period fromWireName(String value) {
            return switch (value) {
                case "day" -> DAY;
                case "week" -> WEEK;
                case "month" -> MONTH;
                case "quarter" -> QUARTER;
                default -> throw new IllegalArgumentException("Expected day, week, month or quarter budget period");
            };
        }

        public boolean isUtcDay(String timezone) {
            return this == DAY && "UTC".equals(timezone);
        }

        private static void validateTimezone(String timezone) {
            if (timezone == null || timezone.length() > 64 || !TIMEZONES.contains(timezone))
                throw new IllegalArgumentException("Expected an IANA budget timezone");
        }

        public Window window(long instantMillis, String timezone) {
            if (isUtcDay(timezone)) {
                long start = Math.floorDiv(instantMillis, DAY_MILLIS) * DAY_MILLIS;
                return new Window(start, start + DAY_MILLIS);
            }
            ZoneId zone = ZoneId.of(timezone);
            LocalDate local = Instant.ofEpochMilli(instantMillis).atZone(zone).toLocalDate();
            LocalDate first;
            LocalDate reset;
            if (this == DAY) {
                first = local;
                reset = local.plusDays(1);
            } else if (this == WEEK) {
                first = local.minusDays(local.getDayOfWeek().getValue() - 1);
                reset = first.plusWeeks(1);
            } else if (this == MONTH) {
                first = local.withDayOfMonth(1);
                reset = first.plusMonths(1);
            } else {
                int firstMonth = ((local.getMonthValue() - 1) / 3) * 3 + 1;
                first = LocalDate.of(local.getYear(), firstMonth, 1);
                reset = first.plusMonths(3);
            }
            return new Window(
                    first.atStartOfDay(zone).toInstant().toEpochMilli(),
                    reset.atStartOfDay(zone).toInstant().toEpochMilli());
        }
    }

    record Window(long startsAtMs, long resetsAtMs) {}

    record Price(
            Currency currency,
            BigDecimal input,
            BigDecimal cachedInput,
            BigDecimal output,
            BigDecimal hold,
            BigDecimal audioPerSecond) {
        public Price {
            java.util.Objects.requireNonNull(currency);
            input = amount(input);
            cachedInput = cachedInput == null ? input : amount(cachedInput);
            output = amount(output);
            hold = amount(hold);
            if (audioPerSecond != null) audioPerSecond = amount(audioPerSecond);
            if (hold.signum() == 0
                    && (input.signum() > 0
                            || output.signum() > 0
                            || cachedInput.signum() > 0
                            || audioPerSecond != null && audioPerSecond.signum() > 0))
                throw new IllegalArgumentException("Nonzero rates require a positive provisional hold");
        }

        public Price(Currency currency, BigDecimal input, BigDecimal cachedInput, BigDecimal output, BigDecimal hold) {
            this(currency, input, cachedInput, output, hold, null);
        }

        public BigDecimal estimateAudio(Long durationMillis) {
            return audioPerSecond == null || durationMillis == null || durationMillis < 0
                    ? null
                    : audioPerSecond.multiply(BigDecimal.valueOf(durationMillis, 3));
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

    private static BigDecimal budgetLimit(Period period, String timezone, BigDecimal limit) {
        if (limit == null) return null;
        limit = amount(limit);
        if (period.isUtcDay(timezone) && limit.signum() == 0)
            throw new IllegalArgumentException("UTC daily limit must be positive");
        return limit;
    }

    record Budget(long version, Currency currency, BigDecimal limit, Period period, String timezone) {
        public Budget {
            Objects.requireNonNull(currency);
            Objects.requireNonNull(period);
            Period.validateTimezone(timezone);
            limit = budgetLimit(period, timezone, limit);
        }

        public Budget(long version, Currency currency, BigDecimal dailyLimit) {
            this(version, currency, dailyLimit, Period.DAY, "UTC");
        }

        public BigDecimal dailyLimit() {
            return period.isUtcDay(timezone) ? limit : null;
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
        PROVIDER,
        MEMBER;

        String wireName() {
            return this == MEMBER ? "team_member" : name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    enum Enforcement {
        BLOCK,
        WARN
    }

    record ScopedBudget(
            long version,
            Currency currency,
            BigDecimal limit,
            Enforcement enforcement,
            List<Integer> thresholds,
            Period period,
            String timezone) {
        public ScopedBudget {
            Objects.requireNonNull(currency);
            Objects.requireNonNull(enforcement);
            Objects.requireNonNull(period);
            Period.validateTimezone(timezone);
            if (version < 0 || thresholds == null || thresholds.size() > 20)
                throw new IllegalArgumentException("Invalid scoped budget");
            if (thresholds.stream().anyMatch(value -> value == null || value < 1 || value > 200)
                    || new HashSet<>(thresholds).size() != thresholds.size())
                throw new IllegalArgumentException("Thresholds must be distinct percentages from 1 through 200");
            limit = budgetLimit(period, timezone, limit);
            if (limit != null && limit.signum() == 0 && enforcement != Enforcement.BLOCK)
                throw new IllegalArgumentException("A zero limit requires blocking enforcement");
            if (!thresholds.isEmpty() && (limit == null || limit.signum() == 0))
                throw new IllegalArgumentException("Budget alerts require a positive limit");
            thresholds = thresholds.stream().sorted().toList();
        }

        public ScopedBudget(
                long version,
                Currency currency,
                BigDecimal dailyLimit,
                Enforcement enforcement,
                List<Integer> thresholds) {
            this(version, currency, dailyLimit, enforcement, thresholds, Period.DAY, "UTC");
        }

        public BigDecimal dailyLimit() {
            return period.isUtcDay(timezone) ? limit : null;
        }
    }

    record ScopedBudgetState(ScopedBudget budget, long startsAtMs, long resetsAtMs, Totals totals) {}

    record ConditionalTerms(Currency currency, BigDecimal limit, Period period, String timezone) {
        public ConditionalTerms {
            Objects.requireNonNull(currency);
            Objects.requireNonNull(period);
            Period.validateTimezone(timezone);
            if (limit != null) limit = amount(limit);
        }
    }

    record ConditionalSelectors(
            LlmQuotaPolicy.Match ids,
            Map<String, String> providerTags,
            String accountId,
            Map<String, String> accountTags,
            String memberId,
            Map<String, String> callerTags,
            Map<String, String> modelTags) {
        public ConditionalSelectors(
                LlmQuotaPolicy.Match ids,
                Map<String, String> providerTags,
                String accountId,
                Map<String, String> accountTags,
                String memberId) {
            this(ids, providerTags, accountId, accountTags, memberId, Map.of(), Map.of());
        }

        public ConditionalSelectors {
            callerTags = LlmResourceTags.immutable(callerTags);
            modelTags = LlmResourceTags.immutable(modelTags);
            Objects.requireNonNull(ids);
            providerTags = LlmResourceTags.immutable(providerTags);
            accountTags = LlmResourceTags.immutable(accountTags);
            if (accountId != null && !accountId.matches("[A-Za-z0-9_-]{1,36}")
                    || memberId != null && !memberId.matches("[A-Za-z0-9_-]{1,36}"))
                throw new IllegalArgumentException("Invalid provider account or member ID");
            if (ids.callerId() == null
                    && ids.modelId() == null
                    && ids.providerId() == null
                    && providerTags.isEmpty()
                    && accountId == null
                    && accountTags.isEmpty()
                    && memberId == null
                    && callerTags.isEmpty()
                    && modelTags.isEmpty())
                throw new IllegalArgumentException("A conditional budget requires at least one additional selector");
        }

        // All selectors are conjunctive. Only these dimensions vary across the alias's targets.
        public boolean targetOnly() {
            return ids.providerId() != null || !providerTags.isEmpty() || accountId != null || !accountTags.isEmpty();
        }

        // A model selector satisfied by the alias alone applies to every target.
        public boolean targetOnly(LlmRegistry.Model selected) {
            return targetOnly() || !selected.budgetTags().model().entrySet().containsAll(modelTags.entrySet());
        }

        public boolean matches(String caller, LlmRegistry.Model model) {
            return ids.includes(caller, model)
                    && model.budgetTags().matches(callerTags, modelTags)
                    && (accountId == null || accountId.equals(model.selectedAccountId()))
                    && (memberId == null || memberId.equals(model.selectedMemberId()))
                    && model.selectedProviderTags().entrySet().containsAll(providerTags.entrySet())
                    && model.selectedAccountTags().entrySet().containsAll(accountTags.entrySet());
        }
    }

    record ConditionalBudget(String id, long version, ConditionalSelectors selectors, ConditionalTerms terms) {
        public static final int MAX_PER_TEAM = 32;

        public ConditionalBudget {
            Objects.requireNonNull(selectors);
            Objects.requireNonNull(terms);
        }

        public ConditionalBudget(
                String id,
                long version,
                LlmQuotaPolicy.Match match,
                Map<String, String> providerTags,
                ConditionalTerms terms) {
            this(id, version, new ConditionalSelectors(match, providerTags, null, Map.of(), null), terms);
        }

        public LlmQuotaPolicy.Match match() {
            return selectors.ids();
        }

        public Map<String, String> providerTags() {
            return selectors.providerTags();
        }
    }

    record ConditionalBudgetState(ConditionalBudget budget, long startsAtMs, long resetsAtMs, Totals totals) {}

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
            long nextAttemptAtMs,
            Period period) {
        public Alert(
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
                long nextAttemptAtMs) {
            this(
                    id,
                    team,
                    scope,
                    subject,
                    thresholdPercent,
                    startsAtMs,
                    resetsAtMs,
                    currency,
                    limit,
                    charged,
                    createdAtMs,
                    status,
                    attempts,
                    nextAttemptAtMs,
                    Period.DAY);
        }
    }

    default LlmBudgetTags.Assignment budgetTags(LlmBudgetTags.Key key) throws SQLException {
        throw new UnsupportedOperationException();
    }

    default LlmBudgetTags.Assignment replaceBudgetTags(LlmBudgetTags.Key key, LlmBudgetTags.Assignment requested)
            throws SQLException {
        throw new UnsupportedOperationException();
    }

    Pricing pricing(String provider, String model) throws SQLException;

    Pricing replacePricing(String provider, String model, long version, Price price) throws SQLException;

    BudgetState budget(String team) throws SQLException;

    BudgetState replaceBudget(String team, Budget budget) throws SQLException;

    ScopedBudgetState scopedBudget(String team, Scope scope, String subject) throws SQLException;

    ScopedBudgetState replaceScopedBudget(String team, Scope scope, String subject, ScopedBudget budget)
            throws SQLException;

    List<ConditionalBudgetState> conditionalBudgets(String team) throws SQLException;

    ConditionalBudgetState conditionalBudget(String team, String id) throws SQLException;

    default ConditionalBudgetState createConditionalBudget(
            String team, LlmQuotaPolicy.Match match, ConditionalTerms terms) throws SQLException {
        return createConditionalBudget(team, match, Map.of(), terms);
    }

    ConditionalBudgetState createConditionalBudget(
            String team, LlmQuotaPolicy.Match match, Map<String, String> providerTags, ConditionalTerms terms)
            throws SQLException;

    default ConditionalBudgetState createConditionalBudget(
            String team, ConditionalSelectors selectors, ConditionalTerms terms) throws SQLException {
        if (!selectors.callerTags().isEmpty()
                || !selectors.modelTags().isEmpty()
                || selectors.accountId() != null
                || !selectors.accountTags().isEmpty()
                || selectors.memberId() != null)
            throw new UnsupportedOperationException("Extended conditional spend selectors are unavailable");
        return createConditionalBudget(team, selectors.ids(), selectors.providerTags(), terms);
    }

    ConditionalBudgetState replaceConditionalBudget(String team, String id, long version, ConditionalTerms terms)
            throws SQLException;

    void deleteConditionalBudget(String team, String id, long version) throws SQLException;

    List<Alert> alerts(String team, int limit) throws SQLException;

    /** Claims a bounded batch. The incremented attempt is the completion fence for its lease. */
    List<Alert> claimPendingAlerts(int limit, long leaseMillis) throws SQLException;

    boolean completeAlert(String id, int attempt, boolean delivered) throws SQLException;

    List<Totals> totals(String team, String caller, String model, String provider) throws SQLException;

    final class Exceeded extends RuntimeException {
        private final long retryAfter;
        private final boolean targetOnly;
        private final Period period;
        private final long resetsAtMs;

        public Exceeded(long retryAfter) {
            this(retryAfter, null);
        }

        public Exceeded(long retryAfter, Scope scope) {
            this(retryAfter, scope, Period.DAY, 0);
        }

        public Exceeded(long retryAfter, Scope scope, Period period, long resetsAtMs) {
            this(retryAfter, period, resetsAtMs, budgetScope(scope), scope == Scope.PROVIDER);
        }

        public static Exceeded conditional(long retryAfter, Period period, long resetsAtMs) {
            return conditional(retryAfter, period, resetsAtMs, null);
        }

        public static Exceeded conditional(
                long retryAfter, Period period, long resetsAtMs, ConditionalSelectors selectors) {
            return conditional(retryAfter, period, resetsAtMs, selectors != null && selectors.targetOnly());
        }

        public static Exceeded conditional(long retryAfter, Period period, long resetsAtMs, boolean targetOnly) {
            return new Exceeded(retryAfter, period, resetsAtMs, "conditional", targetOnly);
        }

        private Exceeded(long retryAfter, Period period, long resetsAtMs, String description, boolean targetOnly) {
            super("The " + description + " LLM spend budget is exhausted.");
            this.retryAfter = retryAfter;
            this.targetOnly = targetOnly;
            this.period = period;
            this.resetsAtMs = resetsAtMs;
        }

        public boolean targetOnly() {
            return targetOnly;
        }

        public long retryAfter() {
            return retryAfter;
        }

        public Period period() {
            return period;
        }

        public long resetsAtMs() {
            return resetsAtMs;
        }
    }

    final class PriceChanged extends RuntimeException {
        public PriceChanged() {
            super("A target price changed before admission. Resolve the route again.");
        }
    }

    final class PriceRequired extends RuntimeException {
        public PriceRequired() {
            this("team");
        }

        public PriceRequired(Scope scope) {
            this(budgetScope(scope));
        }

        public static PriceRequired conditional() {
            return new PriceRequired("conditional");
        }

        private PriceRequired(String description) {
            super("The selected model target needs a price in the " + description + " budget currency.");
        }
    }

    private static String budgetScope(Scope scope) {
        return switch (scope) {
            case CALLER -> "caller";
            case PROVIDER -> "provider";
            case MEMBER -> "team member";
            case null -> "team";
        };
    }
}
