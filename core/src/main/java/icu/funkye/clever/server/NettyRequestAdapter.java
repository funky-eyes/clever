package icu.funkye.clever.server;

import icu.funkye.clever.routing.GatewayRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class NettyRequestAdapter {
    private static final String NETTY_HTTP2_EXTENSION_PREFIX = "x-http2-";

    private NettyRequestAdapter() {}

    static GatewayRequest copy(FullHttpRequest request, SocketAddress remoteAddress) {
        RequestTargetParser.Parsed target = RequestTargetParser.parse(request.uri());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        request.headers().forEach(entry -> {
            String name = entry.getKey().toLowerCase(Locale.ROOT);
            // Http2StreamFrameToHttpObjectCodec serializes pseudo-header/stream metadata into x-http2-* extension
            // headers. They are adapter internals, not application headers. Reserve the namespace on every TCP request
            // so an HTTP/1 client cannot spoof transport metadata that an HTTP plugin or handler might accidentally trust.
            if (name.startsWith(NETTY_HTTP2_EXTENSION_PREFIX)) return;
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(entry.getValue());
        });
        byte[] body = new byte[request.content().readableBytes()];
        request.content().getBytes(request.content().readerIndex(), body);
        return new GatewayRequest(request.method().name(), target.path(), target.query(), headers, body, remoteAddress);
    }
}
