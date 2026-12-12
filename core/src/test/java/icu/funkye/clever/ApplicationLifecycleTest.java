package icu.funkye.clever;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static icu.funkye.clever.ApplicationLifecycle.Resource.*;
import static org.junit.jupiter.api.Assertions.*;

class ApplicationLifecycleTest {
    @Test
    void closesEveryAcquiredResourceInDependencyOrderEvenWhenSomeFail() throws Exception {
        ApplicationLifecycle lifecycle = new ApplicationLifecycle();
        List<String> closed = new ArrayList<>();
        RuntimeException first = new RuntimeException("server");
        RuntimeException second = new RuntimeException("outbox");
        lifecycle.own(STORAGE, () -> closed.add("storage"));
        lifecycle.own(APACHE_HTTP, () -> closed.add("apache-http"));
        lifecycle.own(OAUTH_PROVIDER, () -> closed.add("oauth-provider"));
        lifecycle.own(TELEMETRY, () -> closed.add("telemetry"));
        lifecycle.own(LLM_HTTP, () -> closed.add("llm-http"));
        lifecycle.own(LLM_AZURE_BLOB_USAGE, () -> closed.add("azure-blob"));
        lifecycle.own(LLM_GCS_USAGE, () -> closed.add("gcs"));
        lifecycle.own(LLM_S3_COMPAT_USAGE, () -> closed.add("s3-compatible"));
        lifecycle.own(LLM_S3_USAGE, () -> closed.add("s3"));
        lifecycle.own(LLM_SLS_USAGE, () -> closed.add("sls"));
        lifecycle.own(LLM_DATADOG_USAGE, () -> closed.add("datadog"));
        lifecycle.own(LLM_USAGE_QUEUE, () -> closed.add("usage-writes"));
        lifecycle.own(LLM_BUDGET_NOTIFIER, () -> closed.add("budget-notifier"));
        lifecycle.own(PRODUCTION_SNAPSHOT, () -> closed.add("snapshot"));
        lifecycle.own(SUBSCRIPTIONS, () -> closed.add("subscriptions"));
        lifecycle.own(LLM_STREAMS, () -> closed.add("llm-streams"));
        lifecycle.own(LLM_REALTIME, () -> closed.add("llm-realtime"));
        lifecycle.own(SERVER, () -> {
            closed.add("server");
            throw first;
        });
        lifecycle.own(OUTBOX, () -> {
            closed.add("outbox");
            throw second;
        });

        assertSame(first, assertThrows(RuntimeException.class, lifecycle::close));
        assertArrayEquals(new Throwable[] {second}, first.getSuppressed());
        assertEquals(
                List.of(
                        "server",
                        "subscriptions",
                        "llm-streams",
                        "llm-realtime",
                        "snapshot",
                        "outbox",
                        "oauth-provider",
                        "budget-notifier",
                        "usage-writes",
                        "datadog",
                        "sls",
                        "s3",
                        "s3-compatible",
                        "gcs",
                        "azure-blob",
                        "llm-http",
                        "telemetry",
                        "apache-http",
                        "storage"),
                closed);
        lifecycle.close();
        assertEquals(19, closed.size());
    }

    @Test
    void resourceAcquiredAfterShutdownIsClosedAndRejected() throws Exception {
        ApplicationLifecycle lifecycle = new ApplicationLifecycle();
        lifecycle.close();
        AtomicInteger closes = new AtomicInteger();
        IllegalStateException failure =
                assertThrows(IllegalStateException.class, () -> lifecycle.own(STORAGE, closes::incrementAndGet));
        assertEquals("application is closing", failure.getMessage());
        assertEquals(1, closes.get());
    }
}
