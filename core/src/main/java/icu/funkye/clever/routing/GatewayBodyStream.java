package icu.funkye.clever.routing;

@FunctionalInterface
public interface GatewayBodyStream {
    void produce(GatewayStreamSink sink) throws Exception;
}
