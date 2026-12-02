package icu.funkye.clever.llm;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static icu.funkye.clever.llm.LlmSpendStore.Currency.USD;
import static icu.funkye.clever.llm.LlmSpendStore.Enforcement.BLOCK;
import static icu.funkye.clever.llm.LlmSpendStore.Enforcement.WARN;
import static icu.funkye.clever.llm.LlmSpendStore.Period.DAY;
import static icu.funkye.clever.llm.LlmSpendStore.Period.MONTH;
import static icu.funkye.clever.llm.LlmSpendStore.Period.QUARTER;
import static icu.funkye.clever.llm.LlmSpendStore.Period.WEEK;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class LlmBudgetPeriodTest {
    @Test
    void weeksStartOnMondayAndMonthsIncludeLeapDays() {
        assertThat(WEEK.window(millis("2028-03-13T03:59:59.999Z"), "America/New_York"))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-03-06T05:00:00Z"), millis("2028-03-13T04:00:00Z")));
        assertThat(WEEK.window(millis("2028-03-13T04:00:00Z"), "America/New_York"))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-03-13T04:00:00Z"), millis("2028-03-20T04:00:00Z")));
        assertThat(MONTH.window(millis("2028-02-29T14:59:59.999Z"), "Asia/Tokyo"))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-01-31T15:00:00Z"), millis("2028-02-29T15:00:00Z")));
        assertThat(MONTH.window(millis("2028-02-29T15:00:00Z"), "Asia/Tokyo"))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-02-29T15:00:00Z"), millis("2028-03-31T15:00:00Z")));
    }

    @Test
    void daysFollowLocalMidnightAcrossBothDaylightSavingTransitions() {
        String zone = "America/New_York";
        assertThat(DAY.window(millis("2028-03-12T12:00:00Z"), zone))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-03-12T05:00:00Z"), millis("2028-03-13T04:00:00Z")));
        assertThat(DAY.window(millis("2028-11-05T12:00:00Z"), zone))
                .isEqualTo(new LlmSpendStore.Window(millis("2028-11-05T04:00:00Z"), millis("2028-11-06T05:00:00Z")));
        assertThat(DAY.window(millis("2028-11-06T05:00:00Z"), zone).startsAtMs())
                .isEqualTo(millis("2028-11-06T05:00:00Z"));
        assertThat(DAY.window(millis("2011-12-30T09:59:59.999Z"), "Pacific/Apia")
                        .resetsAtMs())
                .isEqualTo(millis("2011-12-30T10:00:00Z"));
        var local = new LlmSpendStore.Budget(0, USD, BigDecimal.ZERO, DAY, zone);
        assertThat(local.dailyLimit()).isNull();
        assertThat(local.limit()).isZero();
    }

    @Test
    void quartersAdvanceAtExclusiveCalendarBoundaries() {
        assertWindow("2027-12-31T23:59:59.999Z", "UTC", "2027-10-01T00:00:00Z", "2028-01-01T00:00:00Z");
        assertWindow("2028-01-01T00:00:00Z", "UTC", "2028-01-01T00:00:00Z", "2028-04-01T00:00:00Z");
        assertWindow("2028-02-29T12:00:00Z", "UTC", "2028-01-01T00:00:00Z", "2028-04-01T00:00:00Z");
        assertWindow("2028-04-01T00:00:00Z", "UTC", "2028-04-01T00:00:00Z", "2028-07-01T00:00:00Z");
        assertWindow("2028-07-01T00:00:00Z", "UTC", "2028-07-01T00:00:00Z", "2028-10-01T00:00:00Z");
    }

    @Test
    void quarterUsesLocalMidnightAcrossDaylightSaving() {
        assertWindow("2028-04-01T03:59:59.999Z", "America/New_York", "2028-01-01T05:00:00Z", "2028-04-01T04:00:00Z");
        assertWindow("2028-04-01T04:00:00Z", "America/New_York", "2028-04-01T04:00:00Z", "2028-07-01T04:00:00Z");
    }

    @Test
    void keepsLegacyDailyWindowsAndAllowsQuarterlyHardStop() {
        var daily = new LlmSpendStore.Budget(0, USD, BigDecimal.ONE);
        assertThat(daily.period()).isEqualTo(DAY);
        assertThat(daily.timezone()).isEqualTo("UTC");
        assertThat(daily.dailyLimit()).isEqualByComparingTo("1");
        assertThat(DAY.window(millis("1969-12-31T23:59:59.999Z"), "UTC"))
                .isEqualTo(new LlmSpendStore.Window(millis("1969-12-31T00:00:00Z"), 0));
        assertThatIllegalArgumentException().isThrownBy(() -> new LlmSpendStore.Budget(0, USD, BigDecimal.ZERO));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmSpendStore.ScopedBudget(0, USD, BigDecimal.ZERO, BLOCK, List.of()));
        var zero = new LlmSpendStore.Budget(0, USD, BigDecimal.ZERO, QUARTER, "America/New_York");
        assertThat(zero.limit()).isEqualByComparingTo("0");
        assertThat(zero.period()).isEqualTo(QUARTER);
        assertThat(zero.timezone()).isEqualTo("America/New_York");
    }

    @Test
    void rejectsUnknownZonesAndNonBlockingZeroLimits() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmSpendStore.Budget(0, USD, BigDecimal.ONE, DAY, "+09:00"));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new LlmSpendStore.Budget(0, USD, BigDecimal.ONE, QUARTER, "Unknown/Timezone"));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> new LlmSpendStore.ScopedBudget(0, USD, BigDecimal.ZERO, WARN, List.of(), QUARTER, "UTC"));
        assertThatIllegalArgumentException()
                .isThrownBy(() ->
                        new LlmSpendStore.ScopedBudget(0, USD, BigDecimal.ZERO, BLOCK, List.of(100), QUARTER, "UTC"));
    }

    private static void assertWindow(String instant, String timezone, String start, String reset) {
        assertThat(QUARTER.window(millis(instant), timezone))
                .isEqualTo(new LlmSpendStore.Window(millis(start), millis(reset)));
    }

    private static long millis(String instant) {
        return Instant.parse(instant).toEpochMilli();
    }
}
