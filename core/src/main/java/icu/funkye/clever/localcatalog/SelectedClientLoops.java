package icu.funkye.clever.localcatalog;

import icu.funkye.clever.server.TransportSelection;
import icu.funkye.clever.server.TransportSelector;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.epoll.EpollDatagramChannel;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUringDatagramChannel;
import io.netty.channel.uring.IoUringSocketChannel;
import reactor.netty.resources.LoopResources;

import java.util.concurrent.TimeUnit;

/** Owns matching event loops and socket families for an outbound HTTP client. */
final class SelectedClientLoops implements LoopResources, AutoCloseable {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SelectedClientLoops.class);
    private final TransportSelection selection = TransportSelector.select();
    private final EventLoopGroup group;

    SelectedClientLoops(int threads) {
        if (threads < 1) throw new IllegalArgumentException("threads must be positive");
        group = new MultiThreadIoEventLoopGroup(
                threads,
                Thread.ofPlatform().daemon().name("clever-outbound-io-", 0).factory(),
                selection.ioHandlerFactory());
    }

    @Override
    public EventLoopGroup onServer(boolean useNative) {
        return group;
    }

    @Override
    public <T extends Channel> T onChannel(Class<T> channelType, EventLoopGroup eventLoopGroup) {
        if (eventLoopGroup != group) throw new IllegalArgumentException("unexpected event loop group");
        Channel channel;
        if (channelType == SocketChannel.class) {
            channel = switch (selection.name()) {
                case "io_uring" -> new IoUringSocketChannel();
                case "epoll" -> new EpollSocketChannel();
                case "nio" -> new NioSocketChannel();
                default -> throw new IllegalStateException("unknown transport");
            };
        } else if (channelType == DatagramChannel.class) {
            channel = switch (selection.name()) {
                case "io_uring" -> new IoUringDatagramChannel();
                case "epoll" -> new EpollDatagramChannel();
                case "nio" -> new NioDatagramChannel();
                default -> throw new IllegalStateException("unknown transport");
            };
        } else {
            throw new IllegalArgumentException("unsupported channel type");
        }
        return channelType.cast(channel);
    }

    @Override
    public <T extends Channel> Class<? extends T> onChannelClass(Class<T> channelType, EventLoopGroup eventLoopGroup) {
        if (eventLoopGroup != group) throw new IllegalArgumentException("unexpected event loop group");
        Class<? extends Channel> type;
        if (channelType == SocketChannel.class) {
            type = switch (selection.name()) {
                case "io_uring" -> IoUringSocketChannel.class;
                case "epoll" -> EpollSocketChannel.class;
                case "nio" -> NioSocketChannel.class;
                default -> throw new IllegalStateException("unknown transport");
            };
        } else if (channelType == DatagramChannel.class) {
            type = selection.datagramChannel();
        } else {
            throw new IllegalArgumentException("unsupported channel type");
        }
        return type.asSubclass(channelType);
    }

    @Override
    public void close() {
        if (!group.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly(5, TimeUnit.SECONDS)) {
            LOG.warn("Outbound I/O event loops did not terminate within the shutdown deadline");
        }
    }
}
