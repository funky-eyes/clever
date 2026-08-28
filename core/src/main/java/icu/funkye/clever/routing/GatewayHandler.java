package icu.funkye.clever.routing;

@FunctionalInterface
public interface GatewayHandler {
    GatewayResponse handle(GatewayRequest request) throws Exception;
}
