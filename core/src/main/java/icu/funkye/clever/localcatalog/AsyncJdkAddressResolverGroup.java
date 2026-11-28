package icu.funkye.clever.localcatalog;

import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Runs JDK DNS outside event loops with a per-resolution deadline. */
final class AsyncJdkAddressResolverGroup extends AddressResolverGroup<InetSocketAddress> {
    @FunctionalInterface
    interface Lookup {
        InetAddress[] resolve(String host) throws Exception;
    }

    private final Lookup lookup;
    private final long timeoutNanos;
    private final java.util.concurrent.ExecutorService workers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("clever-dns-", 0).factory());

    AsyncJdkAddressResolverGroup() {
        this(InetAddress::getAllByName, Duration.ofSeconds(5));
    }

    AsyncJdkAddressResolverGroup(Lookup lookup) {
        this(lookup, Duration.ofSeconds(5));
    }

    AsyncJdkAddressResolverGroup(Duration timeout) {
        this(InetAddress::getAllByName, timeout);
    }

    AsyncJdkAddressResolverGroup(Lookup lookup, Duration timeout) {
        this.lookup = java.util.Objects.requireNonNull(lookup);
        if (timeout.isNegative() || timeout.isZero())
            throw new IllegalArgumentException("DNS timeout must be positive");
        this.timeoutNanos = timeout.toNanos();
    }

    @Override
    protected AddressResolver<InetSocketAddress> newResolver(EventExecutor eventLoop) {
        return new AbstractAddressResolver<>(eventLoop, InetSocketAddress.class) {
            @Override
            protected boolean doIsResolved(InetSocketAddress address) {
                return !address.isUnresolved();
            }

            @Override
            protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> result) {
                submit(address, result, eventLoop);
            }

            @Override
            protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> result) {
                submitAll(address, result, eventLoop);
            }
        };
    }

    private void submit(InetSocketAddress address, Promise<InetSocketAddress> result, EventExecutor eventLoop) {
        execute(result, eventLoop, () -> {
            if (result.isDone()) return;
            try {
                InetAddress[] addresses = lookup.resolve(address.getHostString());
                if (addresses.length == 0) throw new UnknownHostException("host has no addresses");
                result.trySuccess(new InetSocketAddress(addresses[0], address.getPort()));
            } catch (UnknownHostException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/AsyncJdkAddressResolverGroup.java:77",
                        failure);
                result.tryFailure(failure);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/AsyncJdkAddressResolverGroup.java:77",
                        failure);
                result.tryFailure(failure);
            }
        });
    }

    private void submitAll(
            InetSocketAddress address, Promise<List<InetSocketAddress>> result, EventExecutor eventLoop) {
        execute(result, eventLoop, () -> {
            if (result.isDone()) return;
            try {
                InetAddress[] addresses = lookup.resolve(address.getHostString());
                if (addresses.length == 0) throw new UnknownHostException("host has no addresses");
                result.trySuccess(Arrays.stream(addresses)
                        .map(value -> new InetSocketAddress(value, address.getPort()))
                        .toList());
            } catch (UnknownHostException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/AsyncJdkAddressResolverGroup.java:96",
                        failure);
                result.tryFailure(failure);
            } catch (Exception failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/AsyncJdkAddressResolverGroup.java:96",
                        failure);
                result.tryFailure(failure);
            }
        });
    }

    private void execute(Promise<?> result, EventExecutor eventLoop, Runnable task) {
        var submitted = new AtomicReference<Future<?>>();
        var expiry = eventLoop.schedule(
                () -> result.tryFailure(new java.net.UnknownHostException("DNS resolution timed out")),
                timeoutNanos,
                TimeUnit.NANOSECONDS);
        result.addListener(future -> {
            expiry.cancel(false);
            if (!future.isSuccess()) {
                Future<?> pending = submitted.get();
                if (pending != null) pending.cancel(true);
            }
        });
        if (result.isDone()) return;
        try {
            Future<?> pending = workers.submit(task);
            submitted.set(pending);
            // Completion can race with submission and its listener can run first.
            if (result.isDone() && !result.isSuccess()) pending.cancel(true);
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/AsyncJdkAddressResolverGroup.java:124",
                    rejected);
            result.tryFailure(new java.net.UnknownHostException("DNS resolver is closed"));
        }
    }

    @Override
    public void close() {
        super.close();
        workers.shutdownNow();
    }
}
