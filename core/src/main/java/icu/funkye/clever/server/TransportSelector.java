package icu.funkye.clever.server;

import io.netty.channel.epoll.Epoll;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollIoHandler;
import io.netty.channel.epoll.EpollServerSocketChannel;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.channel.uring.IoUring;
import io.netty.channel.uring.IoUringDatagramChannel;
import io.netty.channel.uring.IoUringIoHandler;
import io.netty.channel.uring.IoUringServerSocketChannel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.function.BooleanSupplier;

public final class TransportSelector {
    private static final Logger LOG = LoggerFactory.getLogger(TransportSelector.class);

    private TransportSelector() {}

    public static TransportSelection select() {
        String selected = preferred(isLinux(), IoUring::isAvailable, Epoll::isAvailable);
        if ("io_uring".equals(selected)) {
            LOG.info("Selected Netty io_uring transport; multishot POLLIN={}", IoUring.isPollAddMultishotEnabled());
            return new TransportSelection(
                    "io_uring",
                    IoUringIoHandler.newFactory(),
                    IoUringServerSocketChannel.class,
                    IoUringDatagramChannel.class);
        }
        if ("epoll".equals(selected)) {
            LOG.info(
                    "Selected Netty epoll transport; io_uring unavailable: {}",
                    unavailableCause(IoUring.unavailabilityCause()));
            return new TransportSelection(
                    "epoll", EpollIoHandler.newFactory(), EpollServerSocketChannel.class, EpollDatagramChannel.class);
        }
        LOG.info("Selected Netty NIO transport; native transports unavailable");
        return new TransportSelection(
                "nio", NioIoHandler.newFactory(), NioServerSocketChannel.class, NioDatagramChannel.class);
    }

    static String preferred(boolean linux, BooleanSupplier ioUringAvailable, BooleanSupplier epollAvailable) {
        if (linux && ioUringAvailable.getAsBoolean()) return "io_uring";
        if (linux && epollAvailable.getAsBoolean()) return "epoll";
        return "nio";
    }

    private static boolean isLinux() {
        return System.getProperty("os.name", "").toLowerCase().contains("linux");
    }

    private static String unavailableCause(Throwable cause) {
        return cause == null ? "unknown" : cause.toString();
    }
}
