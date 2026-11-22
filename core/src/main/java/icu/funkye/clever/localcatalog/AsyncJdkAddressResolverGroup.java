package icu.funkye.clever.localcatalog;

import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Runs JDK DNS outside event loops while bounding stalled resolver calls. */
final class AsyncJdkAddressResolverGroup extends AddressResolverGroup<InetSocketAddress> {
    @FunctionalInterface
    interface Lookup {
        InetAddress[] resolve(String host) throws Exception;
    }

    private final Lookup lookup;
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(
            16,
            16,
            0L,
            TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(128),
            Thread.ofVirtual().name("clever-dns-", 0).factory(),
            new ThreadPoolExecutor.AbortPolicy());

    AsyncJdkAddressResolverGroup() {
        this(InetAddress::getAllByName);
    }

    AsyncJdkAddressResolverGroup(Lookup lookup) {
        this.lookup = java.util.Objects.requireNonNull(lookup);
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
                submit(address, result);
            }

            @Override
            protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> result) {
                submitAll(address, result);
            }
        };
    }

    private void submit(InetSocketAddress address, Promise<InetSocketAddress> result) {
        try {
            workers.execute(() -> {
                try {
                    InetAddress[] addresses = lookup.resolve(address.getHostString());
                    if (addresses.length == 0) throw new java.net.UnknownHostException("host has no addresses");
                    result.trySuccess(new InetSocketAddress(addresses[0], address.getPort()));
                } catch (Exception failure) {
                    result.tryFailure(failure);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            result.tryFailure(new java.net.UnknownHostException("DNS resolver capacity exhausted"));
        }
    }

    private void submitAll(InetSocketAddress address, Promise<List<InetSocketAddress>> result) {
        try {
            workers.execute(() -> {
                try {
                    InetAddress[] addresses = lookup.resolve(address.getHostString());
                    if (addresses.length == 0) throw new java.net.UnknownHostException("host has no addresses");
                    result.trySuccess(Arrays.stream(addresses)
                            .map(value -> new InetSocketAddress(value, address.getPort()))
                            .toList());
                } catch (Exception failure) {
                    result.tryFailure(failure);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException rejected) {
            result.tryFailure(new java.net.UnknownHostException("DNS resolver capacity exhausted"));
        }
    }

    @Override
    public void close() {
        super.close();
        workers.shutdownNow();
    }
}
