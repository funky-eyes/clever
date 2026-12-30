package icu.funkye.clever.server;

import com.sun.management.ThreadMXBean;
import icu.funkye.clever.routing.GatewayRequest;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.util.ReferenceCountUtil;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NettyRequestAdapterTest {

    @Test
    void singleBufferUsesTheReadableRangeWithoutACompositeViewArray() {
        var arrays = new java.util.concurrent.atomic.AtomicInteger();
        var buf = new io.netty.buffer.UnpooledHeapByteBuf(io.netty.buffer.UnpooledByteBufAllocator.DEFAULT, 32, 32) {
            @Override
            public java.nio.ByteBuffer[] nioBuffers(int index, int length) {
                arrays.incrementAndGet();
                return super.nioBuffers(index, length);
            }
        };
        buf.writeBytes(new byte[] {9, 1, 2, 3}).skipBytes(1);
        FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp", buf);
        GatewayRequest copied;
        try {
            copied = NettyRequestAdapter.copy(request, null);
            assertThat(buf.readerIndex()).isEqualTo(1);
            buf.setByte(1, 8);
        } finally {
            request.release();
        }
        assertThat(copied.body()).containsExactly(1, 2, 3);
        assertThat(arrays.get()).as("single segment view arrays").isZero();
    }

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

    @Test
    void copiesReadableBytesOnceAndDoesNotRetainCompositeOrDirectStorage() {
        var bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        assertThat(bean.isThreadAllocatedMemoryEnabled()).isTrue();
        int size = 256 * 1024;
        var direct = Unpooled.directBuffer(size).writeZero(size);
        var composite = Unpooled.wrappedBuffer(Unpooled.wrappedBuffer(new byte[] {1, 2}), direct);
        composite.readerIndex(1);
        var request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.POST, "/mcp", composite);
        GatewayRequest copied;
        try {
            NettyRequestAdapter.copy(request, null);
            long start = bean.getCurrentThreadAllocatedBytes();
            copied = NettyRequestAdapter.copy(request, null);
            long allocated = bean.getCurrentThreadAllocatedBytes() - start;
            assertThat(allocated).isBetween((long) size, size * 3L / 2);
            assertThat(composite.readerIndex()).isEqualTo(1);
            composite.setByte(1, 9);
            direct.setByte(size - 1, 9);
        } finally {
            request.release();
        }
        assertThat(copied.body()).hasSize(size + 1).startsWith(2).endsWith(0);
        assertThat(direct.refCnt()).isZero();
    }

    @Test
    void regularConstructorsAndTransformedRequestsKeepIndependentBodies() {
        byte[] original = {1, 2, 3};
        var request = new GatewayRequest("POST", "/", null, Map.of(), original, null);
        original[0] = 9;
        assertThat(request.body()).containsExactly(1, 2, 3);
        var transformed = request.withHeaders(Map.of());
        request.body()[0] = 8;
        assertThat(transformed.body()).containsExactly(1, 2, 3);
    }
}
