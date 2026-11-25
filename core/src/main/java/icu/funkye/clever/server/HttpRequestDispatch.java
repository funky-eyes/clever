package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.HttpSecurityGuard;
import icu.funkye.clever.routing.RouteMatch;
import icu.funkye.clever.routing.Router;

import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;

/** Protocol-independent request processing, called on the business executor. */
final class HttpRequestDispatch {
    private HttpRequestDispatch() {}

    static CompletableFuture<GatewayResponse> submit(
            BusinessExecutor executor,
            PlatformRuntimeMetrics metrics,
            PlatformRuntimeMetrics.Protocol protocol,
            Router router,
            HttpSecurityGuard guard,
            Callable<GatewayRequest> requestFactory,
            String scheme) {
        return submit(executor, metrics, protocol, router, guard, requestFactory, scheme, null);
    }

    static CompletableFuture<GatewayResponse> submit(
            BusinessExecutor executor,
            PlatformRuntimeMetrics metrics,
            PlatformRuntimeMetrics.Protocol protocol,
            Router router,
            HttpSecurityGuard guard,
            Callable<GatewayRequest> requestFactory,
            String scheme,
            java.util.function.LongConsumer upstreamNanosRecorder) {
        return executor.submit(() -> {
            var scope = metrics.beginBusiness(protocol);
            try (scope) {
                GatewayRequest request;
                try {
                    request = requestFactory.call();
                } catch (IllegalArgumentException invalidTarget) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatch.java:44", invalidTarget);
                    return GatewayResponse.text(400, "invalid request target");
                }
                return dispatch(router, guard, request, scheme);
            } finally {
                if (scope != null && upstreamNanosRecorder != null) upstreamNanosRecorder.accept(scope.upstreamNanos());
            }
        });
    }

    private static GatewayResponse dispatch(
            Router router, HttpSecurityGuard guard, GatewayRequest original, String scheme) throws Exception {
        // Check the original wire state before plugins, and check the transformed state again.
        GatewayResponse rejected = guard.validate(original, scheme);
        if (rejected != null) return router.afterHttp(original, rejected);
        GatewayRequest request = router.beforeHttp(original);
        rejected = guard.validate(request, scheme);
        if (rejected != null) return router.afterHttp(request, rejected);
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) return router.afterHttp(request, GatewayResponse.text(404, "not found"));
        GatewayResponse response = route.handler().handle(request.withPathParams(route.pathParams()));
        if (response == null) response = GatewayResponse.text(500, "internal server error");
        return router.afterHttp(request, response);
    }
}
