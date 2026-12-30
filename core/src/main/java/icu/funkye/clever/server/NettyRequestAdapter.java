package icu.funkye.clever.server;

import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import io.netty.handler.codec.http.FullHttpRequest;

import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class NettyRequestAdapter {
    private NettyRequestAdapter() {}

    static GatewayRequest copy(FullHttpRequest request, SocketAddress remoteAddress) {
        return copy(request, remoteAddress, RequestAbortSignal.NONE);
    }

    static GatewayRequest copy(
            FullHttpRequest request, SocketAddress remoteAddress, RequestAbortSignal requestAborted) {
        RequestTargetParser.Parsed target = RequestTargetParser.parse(request.uri());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        request.headers().forEach(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            // Http2StreamFrameToHttpObjectCodec serializes pseudo-header/stream metadata into x-http2-* extension
            // headers. They are adapter internals, not application headers. Reserve the namespace on every TCP request
            // so an HTTP/1 client cannot spoof transport metadata that an HTTP plugin or handler might accidentally
            // trust.
            if (!TransportHeaderPolicy.exposeToApplication(name)) return;
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(entry.getValue());
        });
        // A contiguous body needs no view array. Preserve the separate views for composite
        // buffers so Netty does not have to coalesce them before the request-owned copy.
        var content = request.content();
        var body = content.nioBufferCount() == 1
                ? GatewayRequest.Body.fromBuffer(content.nioBuffer(content.readerIndex(), content.readableBytes()))
                : GatewayRequest.Body.fromBuffers(content.nioBuffers());
        return new GatewayRequest(
                request.method().name(),
                target.path(),
                target.query(),
                headers,
                remoteAddress,
                Map.of(),
                null,
                requestAborted,
                target.rawPath(),
                null,
                null,
                body);
    }
}
