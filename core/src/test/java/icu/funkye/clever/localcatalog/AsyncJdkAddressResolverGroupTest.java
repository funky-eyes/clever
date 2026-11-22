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

import static org.assertj.core.api.Assertions.assertThat;

class AsyncJdkAddressResolverGroupTest {
    @Test
    void cancelledHttpResolutionCannotOutliveItsDeadline() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var group = new AsyncJdkAddressResolverGroup(
                host -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        throw e;
                    }
                    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                },
                Duration.ofSeconds(2))) {
            var http = reactor.netty.http.client.HttpClient.create()
                    .resolver(group)
                    .get()
                    .uri("http://blocked.invalid/")
                    .response()
                    .toFuture();
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            http.cancel(true);
            assertThat(interrupted.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
    }

    @Test
    void deadlineFailsAndInterruptsAnActiveResolution() throws Exception {
        var entered = new CountDownLatch(1);
        var interrupted = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var loop = new DefaultEventLoop();
        try (var group = new AsyncJdkAddressResolverGroup(
                host -> {
                    entered.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        interrupted.countDown();
                        throw e;
                    }
                    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                },
                Duration.ofMillis(200))) {
            var result = group.getResolver(loop).resolve(InetSocketAddress.createUnresolved("slow.invalid", 80));
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(result.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(result.isSuccess()).isFalse();
            assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void moreThanSixteenBlockedLookupsDoNotPreventAnIndependentLookup(boolean allAddresses) throws Exception {
        int count = 20;
        var entered = new CountDownLatch(count);
        var release = new CountDownLatch(1);
        var loop = new DefaultEventLoop();
        try (var group = new AsyncJdkAddressResolverGroup(
                host -> {
                    if (host.startsWith("blocked")) {
                        entered.countDown();
                        release.await();
                    }
                    return new InetAddress[] {InetAddress.getByName("127.0.0.1")};
                },
                Duration.ofSeconds(10))) {
            var resolver = group.getResolver(loop);
            var blocked = new ArrayList<Future<?>>();
            for (int i = 0; i < count; i++) {
                var address = InetSocketAddress.createUnresolved("blocked" + i, 80);
                blocked.add(allAddresses ? resolver.resolveAll(address) : resolver.resolve(address));
            }
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var address = InetSocketAddress.createUnresolved("live.invalid", 80);
            Future<?> live = allAddresses ? resolver.resolveAll(address) : resolver.resolve(address);
            assertThat(live.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(live.isSuccess()).isTrue();
            blocked.forEach(future -> future.cancel(false));
        } finally {
            release.countDown();
            loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }
}
