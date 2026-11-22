package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.routing.GatewayResponse;

import java.util.concurrent.atomic.AtomicBoolean;

/** Runs response cleanup away from the I/O loop, including during shutdown. */
final class StreamAbort {
    private StreamAbort() {}

    static void submit(BusinessExecutor executor, GatewayResponse response) {
        if (!response.streaming()) return;
        var started = new AtomicBoolean();
        executor.submit(() -> {
                    started.set(true);
                    response.abortStream();
                    return null;
                })
                .whenComplete((ignored, error) -> {
                    if (error != null && !started.get()) Thread.startVirtualThread(response::abortStream);
                });
    }
}
