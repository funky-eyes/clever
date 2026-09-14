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
    private NettyRequestAdapter() {}

    static GatewayRequest copy(FullHttpRequest request, SocketAddress remoteAddress) {
        RequestTargetParser.Parsed target = RequestTargetParser.parse(request.uri());
        Map<String, List<String>> headers = new LinkedHashMap<>();
        request.headers().forEach(entry -> headers.computeIfAbsent(
                entry.getKey().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>()).add(entry.getValue()));
        byte[] body = new byte[request.content().readableBytes()];
        request.content().getBytes(request.content().readerIndex(), body);
        return new GatewayRequest(request.method().name(), target.path(), target.query(), headers, body, remoteAddress);
    }
}
