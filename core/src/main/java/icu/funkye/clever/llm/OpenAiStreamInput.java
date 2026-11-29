package icu.funkye.clever.llm;

import java.io.IOException;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

/** One explicitly requested JDK delivery. No publisher buffers escape onNext. */
final class OpenAiStreamInput implements HttpResponse.BodySubscriber<OpenAiStreamInput> {
    static final int MAX_BATCH_BYTES = 64 * 1024;
    private Flow.Subscription subscription;
    private ByteBuffer batch;
    private boolean requested;
    private boolean ended;
    private boolean failed;

    @Override
    public CompletionStage<OpenAiStreamInput> getBody() {
        return CompletableFuture.completedFuture(this);
    }

    @Override
    public synchronized void onSubscribe(Flow.Subscription value) {
        if (ended || subscription != null) value.cancel();
        else subscription = value;
        notifyAll();
    }

    @Override
    public synchronized void onNext(List<ByteBuffer> buffers) {
        if (ended) return;
        requested = false;
        int bytes = 0;
        for (var buffer : buffers) {
            if (buffer.remaining() > MAX_BATCH_BYTES - bytes || batch != null) {
                fail();
                return;
            }
            bytes += buffer.remaining();
        }
        var copy = ByteBuffer.allocate(bytes);
        for (var buffer : buffers) copy.put(buffer);
        batch = copy.flip();
        notifyAll();
    }

    @Override
    public synchronized void onError(Throwable ignored) {
        failed = true;
        onComplete();
    }

    @Override
    public synchronized void onComplete() {
        ended = true;
        notifyAll();
    }

    synchronized ByteBuffer read(long deadline) throws IOException, InterruptedException {
        while (subscription == null && !ended) await(deadline);
        if (!ended && batch == null && !requested) {
            requested = true;
            subscription.request(1);
        }
        while (batch == null && !ended) await(deadline);
        if (batch == null)
            throw new IOException(failed ? "Provider stream failed" : "Missing stream completion marker");
        var value = batch;
        batch = null;
        return value;
    }

    private void await(long deadline) throws InterruptedException, HttpTimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw new HttpTimeoutException("Provider stream timed out");
        TimeUnit.NANOSECONDS.timedWait(this, left);
    }

    synchronized void cancel() {
        ended = true;
        batch = null;
        var value = subscription;
        subscription = null;
        if (value != null) value.cancel();
        notifyAll();
    }

    private void fail() {
        failed = true;
        cancel();
    }
}
