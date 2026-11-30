package icu.funkye.clever.upstream;

import org.apache.hc.core5.concurrent.FutureCallback;
import org.apache.hc.core5.http.EntityDetails;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpResponse;
import org.apache.hc.core5.http.nio.AsyncResponseConsumer;
import org.apache.hc.core5.http.nio.CapacityChannel;
import org.apache.hc.core5.http.protocol.HttpContext;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpHeaders;
import java.nio.ByteBuffer;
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
    private ByteArrayOutputStream body;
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
        body = new ByteArrayOutputStream((int) (length < 0 ? Math.min(256, limit) : Math.min(8192, length)));
    }

    @Override
    public void informationResponse(HttpResponse response, HttpContext context) {}

    @Override
    public void updateCapacity(CapacityChannel channel) throws IOException {
        channel.update((int) Math.min(8192L, (long) limit - body.size() + 1));
    }

    @Override
    public void consume(ByteBuffer data) throws IOException {
        int size = data.remaining();
        if (size > limit - body.size()) throw new LimitExceeded();
        if (data.hasArray()) {
            body.write(data.array(), data.arrayOffset() + data.position(), size);
            data.position(data.limit());
        } else {
            byte[] chunk = new byte[size];
            data.get(chunk);
            body.writeBytes(chunk);
        }
    }

    @Override
    public void streamEnd(List<? extends Header> trailers) {
        callback.completed(result.create(status, headers, body.toByteArray()));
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

    private static final class LimitExceeded extends IOException {
        LimitExceeded() {
            super("HTTP response exceeded configured maximum");
        }
    }
}
