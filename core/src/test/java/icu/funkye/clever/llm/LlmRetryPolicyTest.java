package icu.funkye.clever.llm;

import com.sun.net.httpserver.HttpServer;
import icu.funkye.clever.routing.RequestAbortSignal;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class LlmRetryPolicyTest {
    @Test
    void parsesSingleDeltaSecondsOrHttpDateAtTheObservedTime() {
        var now = Instant.parse("2015-10-21T07:27:59Z");
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("2")), now)).isEqualTo(2000);
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wed, 21 Oct 2015 07:28:00 GMT")), now))
                .isEqualTo(1000);
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wed, 21 Oct 2015 07:27:00 GMT")), now))
                .isZero();
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("9999999999999999999999999")), now))
                .isEqualTo(Long.MAX_VALUE);
        for (var invalid : List.of(
                List.<String>of(),
                List.of("-1"),
                List.of("1.5"),
                List.of("1", "2"),
                List.of("1, 2"),
                List.of("Wed, 21 Oct 2015 07:28:00 +0100"))) {
            assertThat(LlmRetryPolicy.retryAfterMillis(headers(invalid), now)).isZero();
        }
    }

    @Test
    void aDifferentAccountDoesNotInheritTheRejectedAccountsRetryAfter() throws Exception {
        var policy = new LlmRetryPolicy(1, 0, 0, Set.of(429), 1000);
        var throttled = OpenAiApi.Failure.rejectedByProvider(429, 8000);
        var remaining = Duration.ofSeconds(2);
        assertThat(policy.pause(throttled, remaining, RequestAbortSignal.NONE)).isFalse();
        assertThat(policy.pauseWithoutProviderHint(remaining, RequestAbortSignal.NONE))
                .isTrue();
        var delayed = new LlmRetryPolicy(1, 0, 2000, Set.of(429), 1000);
        assertThat(delayed.pauseWithoutProviderHint(remaining, RequestAbortSignal.NONE))
                .isFalse();
    }

    @Test
    void transientProviderStatusesRequireExplicitOptIn() {
        var extra = new LlmRetryPolicy(1, 0, 0, Set.of(409, 425, 500), 0);
        for (int status : List.of(409, 425, 500)) {
            var rejected = OpenAiApi.Failure.rejectedByProvider(status, 0);
            assertThat(extra.permits(rejected)).isTrue();
            assertThat(LlmRetryPolicy.DEFAULT.permits(rejected)).isFalse();
            assertThat(OpenAiApi.refundableRejection(rejected)).isFalse();
        }
    }

    @Test
    void rejectsUnlistedAndOversizedStatusSets() {
        for (var values : List.of("[400]", "[401]", "[403]", "[502]", "[429,429]", "[408,409,425,429,500,503,529]")) {
            org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmRetryPolicy.fromStorage("{\"retryable_statuses\":" + values + "}"));
        }
    }

    @Test
    void acceptsRfc850AndAsctimeHttpDatesAtTheObservedTime() {
        var now = Instant.parse("2015-10-21T07:27:59Z");
        for (var date : List.of("Wednesday, 21-Oct-15 07:28:00 GMT", "Wed Oct 21 07:28:00 2015")) {
            assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of(date)), now))
                    .as(date)
                    .isEqualTo(1000);
        }
        var november = Instant.parse("2015-11-01T07:27:59Z");
        for (String date :
                List.of("Sun Nov  1 07:28:00 2015", "Sun Nov 01 07:28:00 2015", "Sun, 1 Nov 2015 07:28:00 GMT")) {
            assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of(date)), november))
                    .as(date)
                    .isEqualTo(1000);
        }
        assertThat(LlmRetryPolicy.retryAfterMillis(
                        headers(List.of("Saturday, 01-Jan-01 00:00:00 GMT")), Instant.parse("2100-12-31T23:59:59Z")))
                .isEqualTo(1000);
    }

    @Test
    void rejectsMalformedMismatchedAndImpossibleHttpDates() {
        var now = Instant.parse("2015-10-21T07:27:59Z");
        for (var invalid : List.of(
                "Wed, 21 Oct +12015 07:28:00 GMT",
                "Wed Oct 21 07:28:00 +12015",
                // Mismatched weekday for the date.
                "Thursday, 21-Oct-15 07:28:00 GMT",
                "Thu Oct 21 07:28:00 2015",
                "Thu, 21 Oct 2015 07:28:00 GMT",
                "Wed, 21 oct 2015 07:28:00 GMT",
                "Wed, 21 Oct 2015 07:28:00 gmt",
                "Sun Nov 1 07:28:00 2015",
                "Wednesday, 21-Oct-15 25:28:00 GMT",
                "Wed Oct 21 07:28:00 2015 GMT",
                "Wednesday, 21-Oct-15 07:28:00 UTC",
                "Wed, 21 Oct 2015 07:28:00 UTC",
                "Mon, 30 Feb 2016 07:28:00 GMT",
                "Mon Feb 30 07:28:00 2016",
                "Monday, 30-Feb-16 07:28:00 GMT",
                "Wed Oct 21 25:28:00 2015",
                "Wed Oct 21 07:28:00 2015 trailing",
                "Wednesday, 21-Oct-15 07:28:00 GMT".repeat(2),
                "Wednesday, 21-Oct-15 07:28:00",
                "Wednesday, 21-Oct-15 07:28:00 GMT extra",
                "Wed Oct 21 07:28:00 15",
                "Wed Oct  21 07:28:00 2015")) {
            assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of(invalid)), now))
                    .as(invalid)
                    .isZero();
        }
    }

    @Test
    void onlyTwoDigitYearsUseTheFiftyYearCutoff() {
        var now = Instant.parse("2015-10-21T07:27:59Z");
        long edge = Duration.between(now, Instant.parse("2065-10-21T07:27:59Z")).toMillis();
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wednesday, 21-Oct-65 07:27:59 GMT")), now))
                .isEqualTo(edge);
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wednesday, 21-Oct-65 07:28:00 GMT")), now))
                .isZero();
        assertThat(LlmRetryPolicy.retryAfterMillis(headers(List.of("Wed Oct 21 07:28:00 2065")), now))
                .isEqualTo(edge + 1000);
    }

    @Test
    void realLoopbackAsctimeRetryAfterIsCappedByPolicyPause() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String sent = DateTimeFormatter.ofPattern("EEE MMM dd HH:mm:ss yyyy", Locale.ENGLISH)
                .withZone(ZoneOffset.UTC)
                .format(Instant.now().atZone(ZoneOffset.UTC).plusMonths(1).withDayOfMonth(15));
        server.createContext("/throttle", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().set("Retry-After", sent);
                exchange.sendResponseHeaders(429, -1);
            }
        });
        server.start();
        try (var client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build()) {
            var request = HttpRequest.newBuilder(
                            URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/throttle"))
                    .timeout(Duration.ofSeconds(5))
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            assertThat(response.statusCode()).isEqualTo(429);
            assertThat(response.headers().firstValue("retry-after")).contains(sent);
            var failure = org.junit.jupiter.api.Assertions.assertThrows(
                    OpenAiApi.Failure.class,
                    () -> OpenAiChatAdapter.checkStatus(response.statusCode(), response.headers()));
            assertThat(failure.retryAfterMs).isPositive();
            var policy = new LlmRetryPolicy(1, 0, 0, Set.of(429), 1000);
            assertThat(policy.pause(failure, Duration.ofDays(7), RequestAbortSignal.NONE))
                    .isFalse();
        } finally {
            server.stop(0);
        }
    }

    private static HttpHeaders headers(List<String> values) {
        return HttpHeaders.of(values.isEmpty() ? Map.of() : Map.of("Retry-After", values), (name, value) -> true);
    }
}
