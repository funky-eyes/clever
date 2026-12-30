package icu.funkye.clever.observability;

import icu.funkye.clever.routing.ForwardedFor;
import icu.funkye.clever.routing.GatewayRequest;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/** Bounded source-IP allowlist and per-source limiter for the Prometheus scrape route. */
final class MetricsAccessPolicy {
    private final ReentrantLock clientLock = new ReentrantLock();

    private static final int MAX_TRACKED_CLIENTS = 4_096;
    private static final long MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    enum Decision {
        ALLOWED,
        FORBIDDEN,
        RATE_LIMITED
    }

    private final LongSupplier nanoTime;
    private final Map<String, Long> lastAcceptedByClient = new LinkedHashMap<>();

    MetricsAccessPolicy() {
        this(System::nanoTime);
    }

    MetricsAccessPolicy(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    Decision check(GatewayRequest request) {
        String sourceIp = ForwardedFor.clientAddress(request);
        if (sourceIp == null || !ForwardedFor.isInternalAddress(sourceIp)) return Decision.FORBIDDEN;
        String socketPeer = ForwardedFor.socketPeerAddress(request.remoteAddress());

        long now = nanoTime.getAsLong();
        clientLock.lock();
        try {
            Long lastAccepted = lastAcceptedByClient.get(socketPeer);
            if (lastAccepted != null && now - lastAccepted < MIN_INTERVAL_NANOS) {
                return Decision.RATE_LIMITED;
            }

            if (lastAccepted == null && lastAcceptedByClient.size() >= MAX_TRACKED_CLIENTS) {
                removeExpiredClients(now);
                if (lastAcceptedByClient.size() >= MAX_TRACKED_CLIENTS) return Decision.RATE_LIMITED;
            }

            lastAcceptedByClient.put(socketPeer, now);
            return Decision.ALLOWED;
        } finally {
            clientLock.unlock();
        }
    }

    private void removeExpiredClients(long now) {
        Iterator<Map.Entry<String, Long>> entries =
                lastAcceptedByClient.entrySet().iterator();
        while (entries.hasNext()) {
            if (now - entries.next().getValue() >= MIN_INTERVAL_NANOS) entries.remove();
        }
    }
}
