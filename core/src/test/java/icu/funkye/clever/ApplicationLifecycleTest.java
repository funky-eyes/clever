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
        RuntimeException first = new RuntimeException("outbox");
        RuntimeException second = new RuntimeException("server");
        lifecycle.own(STORAGE, () -> closed.add("storage"));
        lifecycle.own(APACHE_HTTP, () -> closed.add("apache-http"));
        lifecycle.own(TELEMETRY, () -> closed.add("telemetry"));
        lifecycle.own(SERVER, () -> {
            closed.add("server");
            throw second;
        });
        lifecycle.own(OUTBOX, () -> {
            closed.add("outbox");
            throw first;
        });

        assertSame(first, assertThrows(RuntimeException.class, lifecycle::close));
        assertArrayEquals(new Throwable[] {second}, first.getSuppressed());
        assertEquals(List.of("outbox", "server", "telemetry", "apache-http", "storage"), closed);
        lifecycle.close();
        assertEquals(5, closed.size());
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
