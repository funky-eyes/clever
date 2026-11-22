package icu.funkye.clever.localcatalog;

import io.netty.channel.DefaultEventLoop;
import io.netty.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AsyncJdkAddressResolverGroupTest {
    @Test
    void cancelledHttpConnectionCannotKeepResolutionPastConnectDeadline() throws Exception {
        var entered = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var loop = new DefaultEventLoop();
        try (var group = new AsyncJdkAddressResolverGroup(
                host -> {
                    entered.countDown();
                    release.await();
                    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                },
                Duration.ofSeconds(2))) {
            var resolver = group.getResolver(loop);
            for (int i = 0; i < 16; i++) {
                resolver.resolve(InetSocketAddress.createUnresolved("blocked" + i, 80));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var workersField = AsyncJdkAddressResolverGroup.class.getDeclaredField("workers");
            workersField.setAccessible(true);
            var workers = (java.util.concurrent.ThreadPoolExecutor) workersField.get(group);
            var http = reactor.netty.http.client.HttpClient.create()
                    .resolver(group)
                    .get()
                    .uri("http://queued.invalid/")
                    .response()
                    .toFuture();
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (workers.getQueue().isEmpty() && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(workers.getQueue()).hasSize(1);
            http.cancel(true);
            deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (!workers.getQueue().isEmpty() && System.nanoTime() < deadline) Thread.sleep(5);
            assertThat(workers.getQueue()).isEmpty();
        } finally {
            release.countDown();
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancelledQueuedLookupsFreeCapacityAndAreNotRunLater(boolean allAddresses) throws Exception {
        var entered = new CountDownLatch(16);
        var release = new CountDownLatch(1);
        var staleLookups = new AtomicInteger();
        var loop = new DefaultEventLoop();
        try (var group = new AsyncJdkAddressResolverGroup(host -> {
            if (host.startsWith("blocked")) {
                entered.countDown();
                release.await();
            } else if (host.startsWith("cancelled")) {
                staleLookups.incrementAndGet();
            }
            return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
        })) {
            var resolver = group.getResolver(loop);
            for (int i = 0; i < 16; i++) {
                resolver.resolve(InetSocketAddress.createUnresolved("blocked" + i, 80));
            }
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            var cancelled = new ArrayList<Future<?>>();
            for (int i = 0; i < 128; i++) {
                var address = InetSocketAddress.createUnresolved("cancelled" + i, 80);
                cancelled.add(allAddresses ? resolver.resolveAll(address) : resolver.resolve(address));
            }
            cancelled.forEach(future -> future.cancel(false));
            loop.submit(() -> {}).sync();
            var liveAddress = InetSocketAddress.createUnresolved("live", 80);
            Future<?> live = allAddresses ? resolver.resolveAll(liveAddress) : resolver.resolve(liveAddress);
            loop.submit(() -> {}).sync();
            assertThat(live.cause()).isNull();
            release.countDown();
            assertThat(live.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(live.isSuccess()).isTrue();
            assertThat(staleLookups).hasValue(0);
        } finally {
            release.countDown();
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
