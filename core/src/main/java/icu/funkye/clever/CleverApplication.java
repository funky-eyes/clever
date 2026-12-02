package icu.funkye.clever;

import icu.funkye.clever.localcatalog.JqWorkerMain;
import icu.funkye.clever.server.CleverServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Process entry point; application services are assembled explicitly at startup. */
public final class CleverApplication {
    private static final Logger LOG = LoggerFactory.getLogger(CleverApplication.class);

    private CleverApplication() {}

    public static void main(String[] args) throws Exception {
        if (JqWorkerMain.isWorkerInvocation(args)) {
            JqWorkerMain.run();
            return;
        }
        runServer();
    }

    private static void runServer() throws Exception {
        // Multishot POLLIN can stall HTTP/1.1 reads on reused io_uring connections.
        // Configure Netty before its io_uring transport initializes; keep explicit JVM overrides.
        System.getProperties().putIfAbsent("io.netty.iouring.pollAddMultishotEnabled", "false");
        ApplicationLifecycle lifecycle = new ApplicationLifecycle();
        Thread shutdownHook = Thread.ofPlatform().name("clever-shutdown").unstarted(() -> {
            try {
                lifecycle.close();
            } catch (Throwable failure) {
                LOG.error("Failed to close Clever resources", failure);
            }
        });
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try (lifecycle) {
            var core = ApplicationComponents.openCore(lifecycle);
            var identity = ApplicationComponents.openIdentity(core, lifecycle);
            var gateway = ApplicationComponents.openGateway(core, identity, lifecycle);
            var plugins = ApplicationComponents.openPlugins(core, gateway, lifecycle);
            var routes = ApplicationRoutes.create(core, identity, gateway, plugins, lifecycle);
            var server = lifecycle.own(
                    ApplicationLifecycle.Resource.SERVER,
                    new CleverServer(core.config(), routes.router(), core.platformMetrics(), routes.realtime()));
            server.start();
            core.notificationOutboxDispatcher().start();
            core.notificationJournalRetention().start();
            core.taskCleanup().start();
            gateway.gatewayOAuthExchangeCleanup().start();
            gateway.auditRetention().start();
            plugins.appBridgeCleanup().start();
            if (routes.directMrtrCleanup() != null) routes.directMrtrCleanup().start();
            if (routes.budgetNotifier() != null) routes.budgetNotifier().start();
            if (routes.backgroundHealth() != null) routes.backgroundHealth().start();
            if (routes.explanationCleanup() != null) routes.explanationCleanup().start();
            LOG.info(
                    "Clever started: tcpPort={}, http3Port={}, workerThreads={}, protocol={}, storage={}/{}, management={}",
                    core.config().tcpPort(),
                    core.config().http3Enabled()
                            ? Integer.toString(core.config().http3Port())
                            : "disabled",
                    core.config().workerThreads(),
                    core.config().mcpProtocolVersion(),
                    core.storage().backendType(),
                    core.storage().dialect(),
                    core.config().managementBootstrapToken().isPresent() ? "bootstrap-token" : "disabled");
            server.await();
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException shuttingDown) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/CleverApplication.java:64", shuttingDown);
                // The hook is already running during JVM shutdown.
            }
        }
    }
}
