package icu.funkye.clever.server;

import io.netty.channel.socket.nio.NioSocketChannel;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransportSelectorTest {
    @Test
    void prefersAvailableNativeTransportAndDoesNotProbeUnneededAlternatives() {
        AtomicBoolean epollProbed = new AtomicBoolean();
        assertThat(TransportSelector.preferred(true, () -> true, () -> {
                    epollProbed.set(true);
                    return true;
                }))
                .isEqualTo("io_uring");
        assertThat(epollProbed).isFalse();
        assertThat(TransportSelector.preferred(true, () -> false, () -> true)).isEqualTo("epoll");
        assertThat(TransportSelector.preferred(true, () -> false, () -> false)).isEqualTo("nio");
        assertThat(TransportSelector.preferred(
                        false,
                        () -> {
                            throw new AssertionError("non-Linux must not probe io_uring");
                        },
                        () -> {
                            throw new AssertionError("non-Linux must not probe epoll");
                        }))
                .isEqualTo("nio");
    }

    @Test
    void clientFactoryMatchesSelectedRuntimeAndRejectsUnknownFamilies() {
        TransportSelection selection = TransportSelector.select();
        var channel = selection.clientChannelFactory().newChannel();
        try {
            assertThat(channel.getClass().getName())
                    .isEqualTo(
                            switch (selection.name()) {
                                case "io_uring" -> "io.netty.channel.uring.IoUringSocketChannel";
                                case "epoll" -> "io.netty.channel.epoll.EpollSocketChannel";
                                case "nio" -> NioSocketChannel.class.getName();
                                default -> throw new AssertionError("Unexpected selected transport");
                            });
        } finally {
            channel.unsafe().closeForcibly();
        }
        assertThatThrownBy(() -> new TransportSelection("unknown", null, null, null).clientChannelFactory())
                .isInstanceOf(IllegalStateException.class);
    }
}
