package icu.funkye.clever.server;

import io.netty.channel.ChannelFactory;
import io.netty.channel.IoHandlerFactory;
import io.netty.channel.epoll.EpollSocketChannel;
import io.netty.channel.socket.DatagramChannel;
import io.netty.channel.socket.ServerSocketChannel;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.channel.uring.IoUringSocketChannel;

public record TransportSelection(
        String name,
        IoHandlerFactory ioHandlerFactory,
        Class<? extends ServerSocketChannel> serverChannel,
        Class<? extends DatagramChannel> datagramChannel) {
    /** Use the same transport family for outbound sockets and its event loops. */
    public ChannelFactory<? extends SocketChannel> clientChannelFactory() {
        return switch (name) {
            case "io_uring" -> IoUringSocketChannel::new;
            case "epoll" -> EpollSocketChannel::new;
            case "nio" -> NioSocketChannel::new;
            default -> throw new IllegalStateException("Unknown Netty transport: " + name);
        };
    }
}
