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
    void repeatedAttemptsResetOnSwitchAndDoNotShortenHints() throws Exception {
        var all = Set.of(409, 425, 429, 500, 503, 529);
        var policy = new LlmRetryPolicy(2, 2, 0, all, 5000, LlmRetryPolicy.Backoff.EXPONENTIAL);
        var failure = new java.net.ConnectException();
        int[] expected = {0, 250, 500, 1000, 2000, 2000};
        for (int i = 0; i < expected.length; i++) {
            assertThat(policy.retryDelay(failure, i, 0)).isEqualTo(expected[i]);
            assertThat(policy.retryDelay(failure, i, 250)).isEqualTo(expected[i] + (i == 0 ? 0 : 250));
        }
        var rejected = OpenAiApi.Failure.rejectedByProvider(429, 1000);
        assertThat(policy.retryDelay(rejected, 4, 0)).isEqualTo(1000);
        assertThat(policy.retryDelay(rejected, 4, 250)).isEqualTo(1250);
        assertThat(policy.retryDelay(rejected, 0, 0)).isZero();
        var fixed = new LlmRetryPolicy(2, 2, 120, all, 5000);
        assertThat(fixed.retryDelay(rejected, 0, 0)).isEqualTo(1000);
        assertThat(fixed.retryDelay(failure, 2, 0)).isEqualTo(120);
        assertThat(policy.retryDelay(OpenAiApi.Failure.rejectedByProvider(429, 5000), 1, 250))
                .isEqualTo(5000);
        assertThat(policy.retryDelay(OpenAiApi.Failure.rejectedByProvider(429, 5001), 1, 0))
                .isNegative();
        var capped = new LlmRetryPolicy(2, 2, 5000, all, 5000, LlmRetryPolicy.Backoff.EXPONENTIAL);
        assertThat(capped.toJson().toString().length()).isLessThanOrEqualTo(256);
        assertThat(capped.retryDelay(rejected, 2, 250)).isEqualTo(5000);
        assertThat(capped.retryDelay(rejected, 0, 250)).isEqualTo(5000);
        var ignored = new LlmRetryPolicy(2, 2, 300, all, 0, LlmRetryPolicy.Backoff.EXPONENTIAL);
        assertThat(ignored.retryDelay(rejected, 1, 250)).isEqualTo(550);
        assertThat(ignored.retryDelay(rejected, 2, 250)).isEqualTo(750);
        for (int[] invalid : List.of(new int[] {-1, 0}, new int[] {1, -1}, new int[] {1, 251}))
            org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                    .isThrownBy(() -> policy.retryDelay(failure, invalid[0], invalid[1]));
    }

    @Test
    void callerCancellationInterruptsExponentialWaitEvenBeforeTheFirstRetry() {
        var policy = LlmRetryPolicy.fromStorage("{\"backoff\":\"exponential\",\"delay_ms\":5000}");
        var aborted = new java.util.concurrent.CompletableFuture<Void>();
        var signal = new RequestAbortSignal() {
            public boolean isAborted() {
                return aborted.isDone();
            }

            public java.util.concurrent.CompletionStage<Void> whenAborted() {
                aborted.complete(null);
                return aborted;
            }
        };
        for (int i = 0; i < 2; i++)
            org.assertj.core.api.Assertions.assertThatIOException()
                    .isThrownBy(() -> policy.pause(new java.net.ConnectException(), 1, Duration.ofSeconds(6), signal))
                    .withMessage("Request aborted");
    }

    @Test
    void exponentialWaitIsExplicitPreservedAndConstrainedByTheRequestDeadline() throws Exception {
        var old = new LlmRetryPolicy(1, 2, 0, Set.of(429), 5000);
        assertThat(old.toJson().has("backoff")).isFalse();
        var configured = LlmRetryPolicy.parse(OpenAiChatJson.JSON.readTree("{\"backoff\":\"exponential\"}"), old);
        assertThat(configured.toJson().path("backoff").textValue()).isEqualTo("exponential");
        assertThat(LlmRetryPolicy.fromStorage(configured.toJson().toString())).isEqualTo(configured);
        assertThat(LlmRetryPolicy.parse(OpenAiChatJson.JSON.createObjectNode(), configured))
                .isEqualTo(configured);
        var fixed = LlmRetryPolicy.parse(OpenAiChatJson.JSON.readTree("{\"backoff\":\"fixed\"}"), configured);
        assertThat(fixed).isEqualTo(old);
        for (String bad : List.of("false", "true", "null", "[]", "1", "{}", "\"exponential \"", "\"linear\"")) {
            org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                    .isThrownBy(() -> LlmRetryPolicy.fromStorage("{\"backoff\":" + bad + "}"));
        }
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException()
                .isThrownBy(
                        () -> LlmRetryPolicy.fromStorage("{\"backoff\":\"exponential\",\"retryable_statuses\":[422]}"));
        var failure = OpenAiApi.Failure.rejectedByProvider(429, 0);
        assertThat(fixed.pause(failure, Duration.ofMillis(250), RequestAbortSignal.NONE))
                .isTrue();
        assertThat(configured.pause(failure, Duration.ofMillis(250), RequestAbortSignal.NONE))
                .isFalse();
        assertThat(configured.pause(
                        OpenAiApi.Failure.rejectedByProvider(429, 5001), Duration.ofDays(1), RequestAbortSignal.NONE))
                .isFalse();
        assertThat(configured.pause(
                        OpenAiApi.Failure.rejectedByProvider(429, 3000),
                        Duration.ofSeconds(3),
                        RequestAbortSignal.NONE))
                .isFalse();
        assertThat(configured.pauseWithoutProviderHint(Duration.ofMillis(1), RequestAbortSignal.NONE))
                .isTrue();
    }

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
