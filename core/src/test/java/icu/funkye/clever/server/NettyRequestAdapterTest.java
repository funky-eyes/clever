package icu.funkye.clever.server;

import icu.funkye.clever.routing.GatewayRequest;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class NettyRequestAdapterTest {

    @Test
    void stripsReservedHttp2ExtensionNamespaceButPreservesApplicationHeaders() {
        FullHttpRequest request = new DefaultFullHttpRequest(
                HttpVersion.HTTP_1_1,
                HttpMethod.POST,
                "/mcp?x=1",
                Unpooled.wrappedBuffer("body".getBytes(StandardCharsets.UTF_8)));
        try {
            request.headers().add("Host", "example.test");
            request.headers().add("X-Http2-Scheme", "https");
            request.headers().add("x-http2-stream-id", "3");
            request.headers().add("X-Http2-Future-Metadata", "reserved");
            request.headers().add("X-Custom", "one");
            request.headers().add("X-Custom", "two");

            GatewayRequest copied = NettyRequestAdapter.copy(request, null);

            assertThat(copied.path()).isEqualTo("/mcp");
            assertThat(copied.query()).isEqualTo("x=1");
            assertThat(copied.bodyUtf8()).isEqualTo("body");
            assertThat(copied.header("host")).isEqualTo("example.test");
            assertThat(copied.headerValues("x-custom")).containsExactly("one", "two");
            assertThat(copied.headerValues("x-http2-scheme")).isEmpty();
            assertThat(copied.headerValues("x-http2-stream-id")).isEmpty();
            assertThat(copied.headerValues("x-http2-future-metadata")).isEmpty();
        } finally {
            ReferenceCountUtil.release(request);
        }
    }
}
