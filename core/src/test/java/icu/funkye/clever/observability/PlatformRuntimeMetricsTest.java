package icu.funkye.clever.observability;

import org.junit.jupiter.api.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

class PlatformRuntimeMetricsTest {
    @Test
    void exposesFixedUsageDestinationsEvenBeforeTheFirstUpload() {
        var metrics = new PlatformRuntimeMetrics();
        var series = metrics.prometheus()
                .lines()
                .filter(line -> line.startsWith("clever_llm_usage_export_"))
                .toList();
        assertThat(series).hasSize(18);
        for (var destination :
                java.util.List.of("datadog", "aliyun_sls", "aws_s3", "s3_compatible", "gcs", "azure_blob")) {
            for (var name : java.util.List.of("delivered", "failures", "dropped")) {
                assertThat(series)
                        .contains("clever_llm_usage_export_" + name + "_total{destination=\"" + destination + "\"} 0");
            }
        }
    }

    @Test
    void concurrentUsageScrapesPreserveAttemptsAndASecondRegistryStartsEmpty() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        var empty = usageSamples(metrics);
        int writers = 4;
        int readers = 3;
        var phase = new java.util.concurrent.CyclicBarrier(writers + readers);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < writers; i++) {
                tasks.add(executor.submit(() -> {
                    metrics.llmAttemptStarted(1);
                    metrics.llmAttemptFinished(
                            PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR, 250_000_000L, null);
                    phase.await(10, TimeUnit.SECONDS);
                    phase.await(10, TimeUnit.SECONDS);
                    metrics.llmAttemptStarted(2);
                    metrics.llmAttemptFinished(
                            PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS, 500_000_000L, 125_000_000L);
                    metrics.llmKnownTokens(7, 3, 2L, 10);
                    metrics.llmStreamFinished(PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS, 10);
                    return null;
                }));
            }
            for (int i = 0; i < readers; i++) {
                tasks.add(executor.submit(() -> {
                    phase.await(10, TimeUnit.SECONDS);
                    var half = usageSamples(metrics);
                    phase.await(10, TimeUnit.SECONDS);
                    // Sample while the writers can finish. Counts belong to distinct adders.
                    var concurrent = usageSamples(metrics);
                    assertThat(concurrent.keySet()).isEqualTo(empty.keySet());
                    assertThat(half)
                            .containsEntry("clever_llm_requests_total", 4.0)
                            .containsEntry("clever_llm_attempts_total", 4.0)
                            .containsEntry("clever_llm_attempt_duration_seconds_sum", 1.0)
                            .containsEntry("clever_llm_first_content_seconds_count", 0.0);
                    assertThat(concurrent.get("clever_llm_attempts_total")).isBetween(4.0, 8.0);
                    assertThat(concurrent.get("clever_llm_total_tokens_total")).isBetween(0.0, 40.0);
                    return null;
                }));
            }
            for (var task : tasks) task.get(20, TimeUnit.SECONDS);
        }
        var completed = usageSamples(metrics);
        assertThat(completed.keySet()).isEqualTo(empty.keySet());
        assertThat(completed)
                .containsEntry("clever_llm_requests_total", 4.0)
                .containsEntry("clever_llm_attempts_total", 8.0)
                .containsEntry("clever_llm_terminal_attempts_total{outcome=\"upstream_error\"}", 4.0)
                .containsEntry("clever_llm_terminal_attempts_total{outcome=\"success\"}", 4.0)
                .containsEntry("clever_llm_attempt_duration_seconds_count", 8.0)
                .containsEntry("clever_llm_attempt_duration_seconds_sum", 3.0)
                .containsEntry("clever_llm_first_content_seconds_count", 4.0)
                .containsEntry("clever_llm_first_content_seconds_sum", 0.5)
                .containsEntry("clever_llm_cached_tokens_total", 8.0)
                .containsEntry("clever_llm_stream_reported_tokens_total", 40.0)
                .containsEntry("clever_llm_total_tokens_total", 40.0);
        assertThat(usageSamples(new PlatformRuntimeMetrics())).isEqualTo(empty);
        assertThat(empty.values()).containsOnly(0.0);
    }

    private static java.util.Map<String, Double> usageSamples(PlatformRuntimeMetrics metrics) {
        return metrics.prometheus()
                .lines()
                .filter(line -> line.startsWith("clever_llm_"))
                .map(line -> line.split(" ", 2))
                .collect(java.util.stream.Collectors.toMap(parts -> parts[0], parts -> Double.valueOf(parts[1])));
    }

    @Test
    void taskAndIoMetricsAcceptNullAndUnknownLabelsWithoutUnboundedSeries() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        assertThat(metrics.prometheus())
                .doesNotContain("clever_task_operations_total{operation=")
                .doesNotContain("clever_jdbc_statements_total{operation=");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 200; i++) {
                int id = i;
                tasks.add(executor.submit(() -> {
                    long started = metrics.startTimer();
                    metrics.observeTask(null, null, started);
                    metrics.taskRuntimeObservationRejected(null, "private-" + id);
                    metrics.observeRestToolOauthTokenAcquisition(null, started);
                    metrics.observeJdbcConnectionAcquire(null, started);
                    metrics.observeJdbcStatement(null, null, started);
                }));
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        String text = metrics.prometheus();
        assertThat(text)
                .contains("clever_task_operations_total{operation=\"other\",outcome=\"internal_error\"} 200")
                .contains("clever_task_runtime_observations_rejected_total{source=\"other\",reason=\"other\"} 200")
                .contains("clever_rest_tool_oauth_token_acquisitions_total{outcome=\"error\"} 200")
                .contains("clever_jdbc_connection_acquires_total{outcome=\"error\"} 200")
                .contains("clever_jdbc_statements_total{operation=\"other\",outcome=\"error\"} 200")
                .doesNotContain("private-")
                .doesNotContain("clever_task_operations_total{operation=\"bind\"")
                .doesNotContain("clever_jdbc_statement_duration_seconds_count{operation=\"select\"");
    }

    @Test
    void requestMetricsRetainSparseBoundedSeriesUnderConcurrentFirstUse() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        assertThat(metrics.prometheus())
                .doesNotContain("clever_http_requests_total{method=")
                .doesNotContain("clever_mcp_requests_total{method=")
                .doesNotContain("clever_upstream_mcp_requests_total{method=");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 500; i++) {
                int id = i;
                tasks.add(executor.submit(() -> {
                    long started = metrics.startTimer();
                    metrics.observeHttp("random-" + id, "/private/" + id, 200, started);
                    metrics.observeMcp("tools/call", "success", started);
                    metrics.observeUpstreamMcp("tools/call", 200, "success", started);
                    metrics.observeA2A("random-" + id, 0, null, started);
                    metrics.observeRestTool("random-" + id, 0, null, started);
                }));
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        String text = metrics.prometheus();
        assertThat(text)
                .contains("clever_http_requests_total{method=\"OTHER\",status_class=\"2xx\"} 500")
                .contains("clever_mcp_requests_total{method=\"tools/call\",outcome=\"success\"} 500")
                .contains(
                        "clever_upstream_mcp_requests_total{method=\"tools/call\",status_class=\"2xx\",outcome=\"success\"} 500")
                .contains(
                        "clever_a2a_requests_total{method=\"other\",status_class=\"other\",outcome=\"internal_error\"} 500")
                .contains(
                        "clever_rest_tool_requests_total{method=\"OTHER\",status_class=\"other\",outcome=\"internal_error\"} 500")
                .doesNotContain("random-")
                .doesNotContain("/private/")
                .doesNotContain("clever_http_requests_total{method=\"GET\"")
                .doesNotContain("clever_mcp_request_duration_seconds_count{method=\"tools/list\"");
    }

    @Test
    void concurrentNettyChannelEventsKeepBoundedLabelsAndCounts() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        assertThat(metrics.prometheus()).doesNotContain("clever_netty_channels_active{kind=");
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 1_000; i++) {
                int id = i;
                tasks.add(executor.submit(() -> {
                    String kind = id % 2 == 0 ? "HTTP3_STREAM" : "untrusted-" + id;
                    metrics.nettyChannelOpened(kind);
                    metrics.nettyChannelException(kind);
                    metrics.nettyChannelClosed(kind);
                }));
            }
            for (var task : tasks) task.get(10, TimeUnit.SECONDS);
        }
        String text = metrics.prometheus();
        for (String kind : java.util.List.of("http3_stream", "other")) {
            assertThat(text)
                    .contains("clever_netty_channels_opened_total{kind=\"" + kind + "\"} 500")
                    .contains("clever_netty_channels_closed_total{kind=\"" + kind + "\"} 500")
                    .contains("clever_netty_channel_exceptions_total{kind=\"" + kind + "\"} 500")
                    .contains("clever_netty_channels_active{kind=\"" + kind + "\"} 0");
        }
        assertThat(text).doesNotContain("untrusted-").doesNotContain("clever_netty_channels_active{kind=\"tcp\"}");

        var disabled = PlatformRuntimeMetrics.disabled();
        disabled.nettyChannelOpened(null);
        disabled.nettyChannelException(null);
        disabled.nettyChannelClosed(null);
        assertThat(disabled.prometheus()).isEmpty();
    }

    @Test
    void businessLocalExcludesOnlyTheCurrentVirtualThreadUpstreamAndClosesOnFailure() throws Exception {
        var metrics = new PlatformRuntimeMetrics();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = executor.submit(() -> recordRequest(metrics, false));
            var second = executor.submit(() -> recordRequest(metrics, true));
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
        }
        String text = metrics.prometheus();
        assertThat(text)
                .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"business\"} 2")
                .contains("clever_transport_duration_seconds_count{protocol=\"http1\",phase=\"business_local\"} 2")
                .contains("clever_upstream_roundtrip_duration_seconds_count{kind=\"mcp\"} 2");
        double total = value(text, "clever_transport_duration_seconds_sum{protocol=\"http1\",phase=\"business\"} ");
        double local =
                value(text, "clever_transport_duration_seconds_sum{protocol=\"http1\",phase=\"business_local\"} ");
        double upstream = value(text, "clever_upstream_roundtrip_duration_seconds_sum{kind=\"mcp\"} ");
        assertThat(total - local).isCloseTo(upstream, within(1e-9));
        assertThat(local).isGreaterThanOrEqualTo(0);
        assertThat(value(text, "clever_transport_duration_seconds_sum{protocol=\"http2\",phase=\"business\"} "))
                .isCloseTo(
                        value(
                                text,
                                "clever_transport_duration_seconds_sum{protocol=\"http2\",phase=\"business_local\"} "),
                        within(1e-9));
    }

    private static void recordRequest(PlatformRuntimeMetrics metrics, boolean fail) {
        try (var ignored = metrics.beginBusiness(PlatformRuntimeMetrics.Protocol.HTTP1)) {
            long started = metrics.startTimer();
            LockSupport.parkNanos(1_000_000L);
            metrics.observeUpstreamRoundTrip(PlatformRuntimeMetrics.UpstreamKind.MCP, started);
            if (fail) throw new IllegalStateException("test failure");
        } catch (IllegalStateException expected) {
            if (!fail) throw expected;
        }
        // The previous upstream measurement must not leak into the next request scope.
        try (var ignored = metrics.beginBusiness(PlatformRuntimeMetrics.Protocol.HTTP2)) {
            LockSupport.parkNanos(100_000L);
        }
    }

    private static double value(String text, String prefix) {
        return text.lines()
                .filter(line -> line.startsWith(prefix))
                .findFirst()
                .map(line -> Double.parseDouble(line.substring(prefix.length())))
                .orElseThrow();
    }

    @Test
    void publishesUsefulPercentilesWithoutBuckets() {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        for (int i = 1; i <= 1000; i++) {
            metrics.observeTransport(
                    PlatformRuntimeMetrics.Protocol.HTTP2,
                    PlatformRuntimeMetrics.TransportPhase.REQUEST,
                    i * 1_000_000L);
        }
        String text = metrics.prometheus();
        assertThat(quantile(text, "0.95")).isBetween(0.93, 0.97);
        assertThat(quantile(text, "0.99")).isBetween(0.97, 1.01);
        assertThat(quantile(text, "0.999")).isBetween(0.98, 1.02);
        assertThat(text)
                .contains("clever_transport_duration_seconds_count{protocol=\"http2\",phase=\"request\"} 1000")
                .doesNotContain("_bucket{");
    }

    private static double quantile(String text, String quantile) {
        String prefix = "clever_transport_duration_seconds{protocol=\"http2\",phase=\"request\",quantile=\"" + quantile
                + "\"} ";
        return text.lines()
                .filter(line -> line.startsWith(prefix))
                .findFirst()
                .map(line -> Double.parseDouble(line.substring(prefix.length())))
                .orElseThrow();
    }

    @Test
    void arbitraryRoutesAndMethodsCannotCreateUnboundedSeries() {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();
        for (int i = 0; i < 10_000; i++) {
            metrics.observeHttp("attack-" + i, "/untrusted/" + i, 200, metrics.startTimer());
        }
        String text = metrics.prometheus();
        assertThat(text)
                .contains("clever_http_requests_total{method=\"OTHER\",status_class=\"2xx\"} 10000")
                .contains("clever_http_request_duration_seconds_count{method=\"OTHER\"} 10000")
                .doesNotContain("/untrusted/")
                .doesNotContain("attack-")
                .doesNotContain("_bucket{");
    }

    @Test
    void exportsBoundedLabelsSummariesAndJvmGauges() {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();

        long http = metrics.startTimer();
        metrics.observeHttp("post", "/servers/{id}/mcp", 200, http);
        long mcp = metrics.startTimer();
        metrics.observeMcp("tools/call", "success", mcp);
        long unknownMcp = metrics.startTimer();
        metrics.observeMcp("attacker-controlled-" + System.nanoTime(), "weird", unknownMcp);
        long upstream = metrics.startTimer();
        metrics.observeUpstreamMcp("tools/call", 503, "upstream_error", upstream);
        long rest = metrics.startTimer();
        metrics.observeRestTool("post", 401, "client_error", rest);
        metrics.observeRestTool("attacker-controlled-" + System.nanoTime(), 200, "success", metrics.startTimer());
        metrics.restToolOutputSchemaFailed();
        metrics.restToolOauthCacheMiss();
        metrics.restToolOauthCacheHit();
        metrics.restToolOauthInvalidated();
        metrics.restToolOauth401Retry();
        metrics.restToolOauth401RetryFailed();
        metrics.observeRestToolOauthTokenAcquisition("success", metrics.startTimer());
        metrics.taskRuntimeObservationRejected("explicit", "stale_version");
        metrics.taskRuntimeObservationRejected("explicit", "active_lease");
        metrics.taskRuntimeObservationRejected("explicit", "version_fence");
        metrics.taskRuntimeObservationRejected("poll", "lease_lost");
        metrics.observeTaskCleanup(true, 7, metrics.startTimer());
        metrics.observeTaskCleanup(false, 2, metrics.startTimer());
        metrics.subscriptionOpened();
        metrics.subscriptionEventDelivered();
        metrics.subscriptionHeartbeat();
        metrics.subscriptionStaleTaskEventSuppressed();
        metrics.subscriptionClosed();
        metrics.observeSubscriptionCursorSnapshot(metrics.startTimer(), true);
        metrics.observeSubscriptionCursorSnapshot(metrics.startTimer(), false);
        metrics.notificationOutboxDispatched(7);
        metrics.notificationOutboxDispatchFailed();
        metrics.observeNotificationOutboxDispatch(4, 4, metrics.startTimer());
        metrics.observeNotificationOutboxDispatch(0, 0, metrics.startTimer());
        metrics.observeNotificationOutboxDispatch(0, 3, metrics.startTimer());
        metrics.observeNotificationOutboxDispatch(2, 4, metrics.startTimer());
        metrics.observeNotificationOutboxDispatchFailure(metrics.startTimer());
        metrics.notificationOutboxDispatchSettings(8, 3, 0.5d);
        metrics.notificationOutboxDispatchRunCompleted(false);
        metrics.notificationOutboxDispatchRunCompleted(true);
        metrics.notificationOutboxDispatchRunFailed();
        metrics.notificationOutboxDispatchBudgetExhausted(8, 8);
        metrics.notificationOutboxDispatchBudgetExhausted(0, 8);
        metrics.notificationOutboxDispatchBudgetExhausted(4, 8);
        metrics.observeNotificationOutboxDispatchOutsideFence(metrics.startTimer(), 0L, 0L);
        metrics.observeNotificationOutboxPublishFence(0, 0, 8, 100_000L, 200_000L);
        metrics.observeNotificationOutboxPublishFence(1, 1, 8, 200_000L, 300_000L);
        metrics.observeNotificationOutboxPublishFence(2, 4, 8, 1_000_000L, 2_000_000L);
        metrics.observeNotificationOutboxPublishFence(8, 8, 8, 2_000_000L, 3_000_000L);
        metrics.observeNotificationOutboxPublishFencePhases(500_000L, 1_500_000L, 1_000_000L);
        metrics.notificationOutboxStatusSampleInterval(10.0d);
        metrics.notificationOutboxStatusSampleFailed();
        metrics.observeNotificationOutboxStatusSample("success", metrics.startTimer());
        metrics.observeNotificationOutboxStatusSample("failure", metrics.startTimer());
        metrics.observeNotificationOutboxDispatchRunDuration(500_000_000L);
        metrics.observeNotificationOutboxDispatchScheduleLag(2_000_000_000L, 1_000_000_000L);
        metrics.notificationOutboxStatus(3, 1, 7, 1_000L, 2_000L, 6_000L);
        metrics.telemetrySpanEnqueued();
        metrics.telemetrySpansExported(1);
        metrics.observeJdbcConnectionAcquire("success", metrics.startTimer());
        metrics.observeJdbcStatement("select", "success", metrics.startTimer());
        metrics.registerJdbcPoolSnapshotSupplier(() -> new PlatformRuntimeMetrics.JdbcPoolSnapshot(1, 2, 3, 4));
        metrics.nettyChannelOpened("tcp");
        metrics.nettyChannelException("tcp");
        metrics.nettyChannelClosed("tcp");
        metrics.registerNettyEventLoopSnapshotSupplier(() -> java.util.List.of(
                new PlatformRuntimeMetrics.NettyEventLoopSnapshot("boss", 1, 0),
                new PlatformRuntimeMetrics.NettyEventLoopSnapshot("worker", 8, 3)));

        String text = metrics.prometheus();

        assertThat(text).contains("clever_http_requests_total{method=\"POST\",status_class=\"2xx\"} 1");
        assertThat(text)
                .contains("clever_http_request_duration_seconds_count{method=\"POST\"} 1")
                .contains("clever_http_request_duration_seconds{method=\"POST\",quantile=\"0.95\"}")
                .contains("clever_http_request_duration_seconds{method=\"POST\",quantile=\"0.99\"}")
                .contains("clever_http_request_duration_seconds{method=\"POST\",quantile=\"0.999\"}")
                .doesNotContain("_bucket{")
                .doesNotContain("# TYPE clever_http_request_duration_seconds histogram")
                .doesNotContain("/servers/{id}/mcp");
        assertThat(text).contains("clever_mcp_requests_total{method=\"tools/call\",outcome=\"success\"} 1");
        assertThat(text).contains("clever_mcp_requests_total{method=\"other\",outcome=\"internal_error\"} 1");
        assertThat(text).doesNotContain("attacker-controlled-");
        assertThat(text)
                .contains(
                        "clever_upstream_mcp_requests_total{method=\"tools/call\",status_class=\"5xx\",outcome=\"upstream_error\"} 1");
        assertThat(text)
                .contains(
                        "clever_rest_tool_requests_total{method=\"POST\",status_class=\"4xx\",outcome=\"client_error\"} 1");
        assertThat(text)
                .contains(
                        "clever_rest_tool_requests_total{method=\"OTHER\",status_class=\"2xx\",outcome=\"success\"} 1");
        assertThat(text).contains("clever_rest_tool_output_schema_failures_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_cache_hits_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_cache_misses_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_invalidations_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_401_retries_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_401_retry_failures_total 1");
        assertThat(text).contains("clever_rest_tool_oauth_token_acquisitions_total{outcome=\"success\"} 1");
        assertThat(text)
                .contains(
                        "clever_task_runtime_observations_rejected_total{source=\"explicit\",reason=\"stale_version\"} 1");
        assertThat(text)
                .contains(
                        "clever_task_runtime_observations_rejected_total{source=\"explicit\",reason=\"active_lease\"} 1");
        assertThat(text)
                .contains(
                        "clever_task_runtime_observations_rejected_total{source=\"explicit\",reason=\"version_fence\"} 1");
        assertThat(text)
                .contains("clever_task_runtime_observations_rejected_total{source=\"poll\",reason=\"lease_lost\"} 1");
        assertThat(text).contains("clever_task_cleanup_runs_total{outcome=\"success\"} 1");
        assertThat(text).contains("clever_task_cleanup_runs_total{outcome=\"failure\"} 1");
        assertThat(text).contains("clever_task_cleanup_deleted_total 9");
        assertThat(text).contains("clever_task_cleanup_duration_seconds_count 2");
        assertThat(text).contains("clever_subscriptions_active 0");
        assertThat(text).contains("clever_subscription_events_delivered_total 1");
        assertThat(text).contains("clever_subscription_stale_task_events_suppressed_total 1");
        assertThat(text).contains("clever_subscription_cursor_snapshot_duration_seconds_count 2");
        assertThat(text).contains("clever_subscription_cursor_snapshot_failures_total 1");
        assertThat(text).contains("clever_notification_outbox_dispatched_total 7");
        assertThat(text).contains("clever_notification_outbox_dispatch_failures_total 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_duration_seconds_count 5");
        assertThat(text).contains("clever_notification_outbox_processed_total 11");
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"promoted\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"empty\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"poison_only\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"mixed\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_attempts_total{outcome=\"failure\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_dispatch_attempt_duration_seconds_count{outcome=\"promoted\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_outside_fence_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_run_duration_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_run_duration_seconds_sum 0.5");
        assertThat(text).contains("clever_notification_outbox_dispatch_schedule_lag_seconds_count 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_schedule_lag_seconds_sum 1.0");
        assertThat(text).contains("clever_notification_outbox_publish_fence_wait_duration_seconds_count 4");
        assertThat(text).contains("clever_notification_outbox_publish_fence_hold_duration_seconds_count 4");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"prepare\"} 1");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"journal_mutation\"} 1");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_publish_fence_phase_duration_seconds_count{phase=\"finalize\"} 1");
        assertThat(text).contains("clever_notification_outbox_publish_fence_batches_total 4");
        assertThat(text).contains("clever_notification_outbox_publish_fence_processed_rows_total 13");
        assertThat(text).contains("clever_notification_outbox_publish_fence_promoted_rows_total 11");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"empty\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"singleton\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"partial\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_publish_fence_batch_occupancy_total{occupancy=\"full\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_batch_size 8");
        assertThat(text).contains("clever_notification_outbox_dispatch_max_batches_per_run 3");
        assertThat(text).contains("clever_notification_outbox_dispatch_interval_seconds 0.5");
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"drained\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_dispatch_runs_total{outcome=\"batch_budget_exhausted\"} 1");
        assertThat(text).contains("clever_notification_outbox_dispatch_runs_total{outcome=\"failure\"} 1");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"promoted_only\"} 1");
        assertThat(text)
                .contains(
                        "clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"poison_only\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_dispatch_budget_exhaustions_total{composition=\"mixed\"} 1");
        assertThat(text).contains("clever_notification_outbox_pending 3");
        assertThat(text).contains("clever_notification_outbox_deferred 1");
        assertThat(text).contains("clever_notification_outbox_ready 2");
        assertThat(text).contains("clever_notification_outbox_max_dispatch_attempts 7");
        assertThat(text).contains("clever_notification_outbox_oldest_age_seconds 5");
        assertThat(text).contains("clever_notification_outbox_oldest_ready_age_seconds 4");
        assertThat(text).contains("clever_notification_outbox_oldest_ready_age_available 1");
        assertThat(text).contains("clever_notification_outbox_status_sample_interval_seconds 10.0");
        assertThat(text).contains("clever_notification_outbox_status_sample_failures_total 1");
        assertThat(text)
                .contains("clever_notification_outbox_status_sample_duration_seconds_count{outcome=\"success\"} 1");
        assertThat(text)
                .contains("clever_notification_outbox_status_sample_duration_seconds_count{outcome=\"failure\"} 1");
        assertThat(text).contains("clever_notification_outbox_status_last_success_unixtime_seconds 6.0");
        assertThat(text).contains("clever_telemetry_spans_enqueued_total 1");
        assertThat(text).contains("clever_telemetry_spans_exported_total 1");
        assertThat(text).contains("clever_jdbc_connection_acquires_total{outcome=\"success\"} 1");
        assertThat(text).contains("clever_jdbc_statements_total{operation=\"select\",outcome=\"success\"} 1");
        assertThat(text).contains("clever_jdbc_pool_pending_threads 4");
        assertThat(text).contains("clever_netty_channels_opened_total{kind=\"tcp\"} 1");
        assertThat(text).contains("clever_netty_channels_active{kind=\"tcp\"} 0");
        assertThat(text).contains("clever_netty_event_loop_pending_tasks{group=\"worker\"} 3");
        assertThat(text).contains("clever_jvm_memory_used_bytes");
        assertThat(text)
                .contains("clever_jvm_heap_used_bytes")
                .contains("clever_jvm_nonheap_used_bytes")
                .contains("clever_jvm_buffer_pool_used_bytes{pool=\"direct\"}")
                .contains("clever_jvm_buffer_pool_used_bytes{pool=\"mapped\"}")
                .contains("clever_netty_allocator_direct_used_bytes")
                .contains("clever_jvm_jit_compilation_seconds_total")
                .contains("clever_jvm_gc_collections_total")
                .contains("clever_jvm_gc_collection_time_seconds_total");
        assertThat(text).contains("clever_process_uptime_seconds");
    }

    @Test
    void notificationOutboxStatusExportsOneCoherentSnapshot() {
        PlatformRuntimeMetrics metrics = new PlatformRuntimeMetrics();

        metrics.notificationOutboxStatus(9, 4, 7, 1_000L, 2_000L, 6_000L);
        String first = metrics.prometheus();
        assertThat(first).contains("clever_notification_outbox_pending 9");
        assertThat(first).contains("clever_notification_outbox_deferred 4");
        assertThat(first).contains("clever_notification_outbox_ready 5");
        assertThat(first).contains("clever_notification_outbox_max_dispatch_attempts 7");
        assertThat(first).contains("clever_notification_outbox_oldest_age_seconds 5");
        assertThat(first).contains("clever_notification_outbox_status_last_success_unixtime_seconds 6.0");

        metrics.notificationOutboxStatus(2, 0, 1, 9_000L, 9_000L, 10_000L);
        String second = metrics.prometheus();
        assertThat(second).contains("clever_notification_outbox_pending 2");
        assertThat(second).contains("clever_notification_outbox_deferred 0");
        assertThat(second).contains("clever_notification_outbox_ready 2");
        assertThat(second).contains("clever_notification_outbox_max_dispatch_attempts 1");
        assertThat(second).contains("clever_notification_outbox_oldest_age_seconds 1");
        assertThat(second).contains("clever_notification_outbox_oldest_ready_age_seconds 1");
        assertThat(second).contains("clever_notification_outbox_status_last_success_unixtime_seconds 10.0");
        assertThat(second).doesNotContain("clever_notification_outbox_pending 9");
        assertThat(second).doesNotContain("clever_notification_outbox_status_last_success_unixtime_seconds 6.0");
    }

    @Test
    void disabledMetricsExposeNothing() {
        PlatformRuntimeMetrics metrics = PlatformRuntimeMetrics.disabled();
        metrics.observeMcp("tools/list", "success", metrics.startTimer());
        assertThat(metrics.prometheus()).isEmpty();
    }
}
