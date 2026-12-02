package icu.funkye.clever.server;

import icu.funkye.clever.config.CleverConfig;
import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.Router;
import icu.funkye.clever.routing.WebSocketEndpoint;
import io.netty.channel.Channel;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.SingleThreadEventExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;

public final class CleverServer implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(CleverServer.class);

    private final CleverConfig config;
    private final Router router;
    private final TransportSelection transport;
    private final EventLoopGroup bossGroup;
    private final EventLoopGroup workerGroup;
    private final BusinessExecutor businessExecutor;
    private final HttpSecurityGuard securityGuard;
    private final PlatformRuntimeMetrics metrics;
    private final WebSocketEndpoint websocket;
    private Channel tcpChannel;
    private Channel http3Channel;

    public CleverServer(CleverConfig config, Router router) {
        this(config, router, PlatformRuntimeMetrics.disabled());
    }

    public CleverServer(CleverConfig config, Router router, PlatformRuntimeMetrics metrics) {
        this(config, router, metrics, null);
    }

    public CleverServer(
            CleverConfig config, Router router, PlatformRuntimeMetrics metrics, WebSocketEndpoint websocket) {
        this.websocket = websocket;
        this.config = config;
        this.router = router;
        this.metrics = metrics == null ? PlatformRuntimeMetrics.disabled() : metrics;
        this.transport = TransportSelector.select();
        this.bossGroup = new MultiThreadIoEventLoopGroup(1, transport.ioHandlerFactory());
        this.workerGroup = new MultiThreadIoEventLoopGroup(config.workerThreads(), transport.ioHandlerFactory());
        this.metrics.registerNettyEventLoopSnapshotSupplier(
                () -> List.of(eventLoopSnapshot("boss", bossGroup), eventLoopSnapshot("worker", workerGroup)));
        this.businessExecutor = new BusinessExecutor(this.metrics);
        this.securityGuard = new HttpSecurityGuard(config);
    }

    public void start() throws Exception {
        tcpChannel = HttpTcpServer.bind(
                config,
                transport,
                bossGroup,
                workerGroup,
                businessExecutor,
                securityGuard,
                router,
                metrics(),
                websocket);
        if (config.http3Enabled()) {
            if (!config.tlsEnabled())
                throw new IllegalStateException("HTTP/3 requires CLEVER_TLS_CERT and CLEVER_TLS_KEY");
            http3Channel = Http3Server.bind(
                    config, transport, workerGroup, businessExecutor, securityGuard, router, metrics());
        }
        LOG.info(
                "Clever network layer active: transport={}, bossThreads=1, workerThreads={}, virtualThreads=per-task",
                transport.name(),
                config.workerThreads());
    }

    private PlatformRuntimeMetrics metrics() {
        return metrics;
    }

    private static PlatformRuntimeMetrics.NettyEventLoopSnapshot eventLoopSnapshot(
            String group, EventLoopGroup eventLoops) {
        int executors = 0;
        long pendingTasks = 0L;
        for (EventExecutor executor : eventLoops) {
            executors++;
            if (executor instanceof SingleThreadEventExecutor single) {
                pendingTasks += Math.max(0, single.pendingTasks());
            }
        }
        return new PlatformRuntimeMetrics.NettyEventLoopSnapshot(group, executors, pendingTasks);
    }

    public void await() throws InterruptedException {
        if (tcpChannel != null) tcpChannel.closeFuture().sync();
    }

    @Override
    public void close() {
        if (http3Channel != null) http3Channel.close().awaitUninterruptibly();
        if (tcpChannel != null) tcpChannel.close().awaitUninterruptibly();
        businessExecutor.close();
        bossGroup.shutdownGracefully().awaitUninterruptibly();
        workerGroup.shutdownGracefully().awaitUninterruptibly();
    }
}
