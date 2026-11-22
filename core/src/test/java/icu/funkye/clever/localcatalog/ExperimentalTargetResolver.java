package icu.funkye.clever.localcatalog;

import icu.funkye.clever.upstream.UpstreamTargetPolicy;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Resolves and validates candidate outbound peers without a second DNS lookup at connect time. */
final class ExperimentalTargetResolver implements AutoCloseable {
    @FunctionalInterface
    interface Lookup {
        UpstreamTargetPolicy.ValidatedHostPort resolve(String host, int port);
    }

    record Target(URI uri, List<InetSocketAddress> peers) {
        Target {
            peers = List.copyOf(peers);
            if (peers.isEmpty() || peers.stream().anyMatch(InetSocketAddress::isUnresolved)) {
                throw new IllegalArgumentException("No validated upstream address");
            }
        }
    }

    private final Lookup lookup;
    private final ThreadPoolExecutor executor;
    private final Set<FutureTask<?>> pending = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    ExperimentalTargetResolver(UpstreamTargetPolicy policy, int threads, int queueCapacity) {
        this(Objects.requireNonNull(policy)::resolveHostPort, threads, queueCapacity);
    }

    ExperimentalTargetResolver(Lookup lookup, int threads, int queueCapacity) {
        this.lookup = Objects.requireNonNull(lookup);
        if (threads < 1 || queueCapacity < 1) throw new IllegalArgumentException("Invalid DNS resolver capacity");
        executor = new ThreadPoolExecutor(
                threads,
                threads,
                0,
                TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                task -> {
                    Thread thread = new Thread(task, "clever-experimental-target-resolver");
                    thread.setDaemon(true);
                    return thread;
                },
                new ThreadPoolExecutor.AbortPolicy());
    }

    Target resolve(URI target, Duration timeout) throws IOException, InterruptedException {
        Objects.requireNonNull(target);
        Objects.requireNonNull(timeout);
        String scheme = target.getScheme() == null ? "" : target.getScheme().toLowerCase(Locale.ROOT);
        if (!("http".equals(scheme) || "https".equals(scheme))
                || !target.isAbsolute()
                || target.getHost() == null
                || target.getUserInfo() != null
                || target.getFragment() != null
                || target.getPort() == 0
                || target.getPort() > 65535) {
            throw new IllegalArgumentException("Invalid upstream target");
        }
        int port = target.getPort() == -1 ? ("https".equals(scheme) ? 443 : 80) : target.getPort();
        long timeoutNanos;
        try {
            timeoutNanos = timeout.toNanos();
        } catch (ArithmeticException invalid) {
            throw new IllegalArgumentException("Invalid DNS deadline");
        }
        if (timeoutNanos <= 0) throw new IllegalArgumentException("Invalid DNS deadline");
        long started = System.nanoTime();
        FutureTask<UpstreamTargetPolicy.ValidatedHostPort> task =
                new FutureTask<>(() -> lookup.resolve(target.getHost(), port));
        pending.add(task);
        try {
            if (closed.get()) throw new IOException("Upstream DNS resolver is closed");
            executor.execute(task);
            long remaining = timeoutNanos - (System.nanoTime() - started);
            if (remaining <= 0) throw new TimeoutException();
            UpstreamTargetPolicy.ValidatedHostPort validated = task.get(remaining, TimeUnit.NANOSECONDS);
            if (System.nanoTime() - started >= timeoutNanos) throw new TimeoutException();
            if (validated.port() != port) throw new IOException("Validated upstream port mismatch");
            List<InetSocketAddress> peers = validated.addresses().stream()
                    .map(address -> new InetSocketAddress(address, port))
                    .toList();
            return new Target(target, peers);
        } catch (TimeoutException timeoutFailure) {
            throw new HttpTimeoutException("Upstream DNS resolution exceeded request deadline");
        } catch (RejectedExecutionException unavailable) {
            throw new IOException("Upstream DNS resolution capacity exhausted");
        } catch (CancellationException cancelled) {
            throw new IOException("Upstream DNS resolution was cancelled");
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof IllegalArgumentException invalid) throw invalid;
            if (cause instanceof Error error) throw error;
            throw new IOException("Upstream DNS resolution failed");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw interrupted;
        } finally {
            task.cancel(true);
            executor.remove(task);
            pending.remove(task);
        }
    }

    int queuedCount() {
        return executor.getQueue().size();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        executor.shutdownNow().forEach(task -> {
            if (task instanceof FutureTask<?> future) future.cancel(true);
        });
        pending.forEach(task -> task.cancel(true));
    }
}
