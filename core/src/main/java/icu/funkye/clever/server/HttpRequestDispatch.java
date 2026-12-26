package icu.funkye.clever.server;

import icu.funkye.clever.execution.BusinessExecutor;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.routing.ForwardedForContext;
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

    static GatewayResponse failureResponse(Throwable failure) {
        if (failure instanceof BusinessExecutor.SubmissionRejectedException) {
            return GatewayResponse.problem(
                            503, "server_shutting_down", "Service Unavailable", "Server is shutting down")
                    .withNoStore();
        }
        return GatewayResponse.problem(500, "internal_server_error", "Internal Server Error", "Request failed");
    }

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
        return submit(executor, metrics, protocol, router, guard, requestFactory, scheme, upstreamNanosRecorder, null);
    }

    static CompletableFuture<GatewayResponse> submit(
            BusinessExecutor executor,
            PlatformRuntimeMetrics metrics,
            PlatformRuntimeMetrics.Protocol protocol,
            Router router,
            HttpSecurityGuard guard,
            Callable<GatewayRequest> requestFactory,
            String scheme,
            java.util.function.LongConsumer upstreamNanosRecorder,
            String forwardedFor) {
        return executor.submit(() -> {
            var scope = metrics.beginBusiness(protocol);
            try (scope) {
                GatewayRequest request;
                try {
                    request = requestFactory.call();
                } catch (IllegalArgumentException invalidTarget) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/server/HttpRequestDispatch.java:44", invalidTarget);
                    return GatewayResponse.problem(
                            400, "invalid_request_target", "Bad Request", "Invalid request target");
                }
                return ForwardedForContext.call(forwardedFor, () -> dispatch(router, guard, request, scheme));
            } finally {
                if (scope != null && upstreamNanosRecorder != null) upstreamNanosRecorder.accept(scope.upstreamNanos());
            }
        });
    }

    private static GatewayResponse dispatch(
            Router router, HttpSecurityGuard guard, GatewayRequest original, String scheme) throws Exception {
        // Keep the decision through response dispatch even if the warmup session closes in the meantime.
        boolean internal = router.isInternalRequest(original);
        // Check the original wire state before plugins, and check the transformed state again.
        GatewayResponse rejected = guard.validate(original, scheme);
        if (internal) return dispatchValidated(router, guard, original, scheme, true, rejected);
        // Resolve once against the validated wire Host. Snapshot selection, plugins and the
        // handler must all see the same canonical endpoint, even on a denied request.
        GatewayRequest routed = rejected == null ? router.rewriteLlmRequest(original) : original;
        GatewayRequest effective = routed == null ? original : routed;
        GatewayResponse failure = routed == null
                ? GatewayResponse.problem(400, "invalid_request_target", "Bad Request", "Invalid request target")
                : routed == original ? rejected : guard.validate(routed, scheme);
        return router.withMcpHttpSnapshot(
                effective, failure, () -> dispatchValidated(router, guard, effective, scheme, false, failure));
    }

    private static GatewayResponse dispatchValidated(
            Router router,
            HttpSecurityGuard guard,
            GatewayRequest original,
            String scheme,
            boolean internal,
            GatewayResponse rejected)
            throws Exception {
        if (rejected != null) return internal ? rejected : router.afterHttp(original, rejected);
        GatewayRequest request = internal ? original : router.beforeHttp(original);
        if (request != original) {
            rejected = guard.validate(request, scheme);
            if (rejected != null) return router.afterHttp(request, rejected);
        }
        RouteMatch route = router.lookup(request.method(), request.path());
        if (route == null) {
            Router.markLlmHandlerStarted();
            GatewayResponse fallback = internal ? null : router.handleFallback(request);
            if (fallback != null) return router.afterHttp(request, fallback);
            GatewayResponse missing = GatewayResponse.problem(404, "route_not_found", "Not Found", "No route matched");
            return internal ? missing : router.afterHttp(request, missing);
        }
        Router.markLlmHandlerStarted();
        GatewayResponse response = route.handler()
                .handle(
                        route.pathParams().isEmpty() && request.pathParams().isEmpty()
                                ? request
                                : request.withPathParams(route.pathParams()));
        if (response == null) {
            response = GatewayResponse.problem(500, "internal_server_error", "Internal Server Error", "Request failed");
        }
        return internal ? response : router.afterHttp(request, response);
    }
}
