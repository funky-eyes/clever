package icu.funkye.clever.upstream;

import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.protocol.HttpContext;

import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;

final class ApacheBufferedResponse<T> implements AsyncResponseConsumer<T> {
    @FunctionalInterface
    interface Result<T> {
        T create(int status, HttpHeaders headers, byte[] body);
    }

    private final int limit;
    private final Result<T> result;
    private int status;
    private HttpHeaders headers;
    // Body callbacks are serialized by the reactor. Cancellation can detach the buffer from another thread.
    private volatile Buffer body;
    private FutureCallback<T> callback;

    ApacheBufferedResponse(int limit, Result<T> result) {
        this.limit = limit;
        this.result = result;
    }

    @Override
    public void consumeResponse(
            HttpResponse response, EntityDetails entity, HttpContext context, FutureCallback<T> callback)
            throws IOException {
        this.callback = callback;
        status = response.getCode();
        headers = ApacheAsyncSupport.headers(response);
        if (entity == null) {
            callback.completed(result.create(status, headers, new byte[0]));
            return;
        }
        long length = entity.getContentLength();
        if (length > limit) throw new LimitExceeded();
        body = new Buffer(limit, length);
    }

    @Override
    public void informationResponse(HttpResponse response, HttpContext context) {}

    @Override
    public void updateCapacity(CapacityChannel channel) throws IOException {
        var buffer = body;
        if (buffer != null) channel.update((int) Math.min(8192L, (long) limit - buffer.size + 1));
    }

    @Override
    public void consume(ByteBuffer data) throws IOException {
        var buffer = body;
        if (buffer == null) {
            data.position(data.limit());
            return;
        }
        buffer.append(data, limit);
    }

    @Override
    public void streamEnd(List<? extends Header> trailers) {
        var buffer = body;
        if (buffer == null) return;
        body = null;
        callback.completed(result.create(status, headers, buffer.finish()));
    }

    @Override
    public void failed(Exception failure) {
        if (callback != null) callback.failed(failure);
    }

    @Override
    public void releaseResources() {
        body = null;
    }

    static boolean isLimitFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause())
            if (cause instanceof LimitExceeded) return true;
        return false;
    }

    private static final class Buffer {
        private byte[] bytes;
        private int size;
        private int growthLimit;

        Buffer(int limit, long length) {
            // Use Content-Length to avoid growing past the expected end, without reserving it up front.
            growthLimit = length < 0 ? limit : (int) length;
            bytes = new byte[Math.min(length < 0 ? 256 : 8192, growthLimit)];
        }

        void append(ByteBuffer data, int limit) throws LimitExceeded {
            int length = data.remaining();
            if (length > limit - size) throw new LimitExceeded();
            int required = size + length;
            if (required > bytes.length) {
                if (required > growthLimit) growthLimit = limit;
                long capacity = Math.max(required, 2L * bytes.length);
                bytes = Arrays.copyOf(bytes, (int) Math.min(growthLimit, capacity));
            }
            data.get(bytes, size, length);
            size = required;
        }

        byte[] finish() {
            return size == bytes.length ? bytes : Arrays.copyOf(bytes, size);
        }
    }

    private static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("HTTP response exceeded configured maximum");
        }
    }
}
