package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.concurrent.*;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** Owns the deadlines and cancellable attempts associated with one gateway lifecycle. */
final class OpenAiStreams implements AutoCloseable {
    private static final Map<String, String> HEADERS = Map.of(
            "content-type", "text/event-stream; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] INVALID = error("upstream_error", "The model provider stream was interrupted.");
    private static final byte[] TIMEOUT_FRAME = error("upstream_timeout", "The model provider timed out.");
    private final HttpClient http;
    private final long overallNanos, firstNanos, idleNanos;
    private final int eventLimit;
    private final long heartbeatNanos;
    private final PlatformRuntimeMetrics metrics;
    private final HashSet<Attempt> active = new HashSet<>();
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("clever-llm-stream-deadline").factory());
    private final ExecutorService usageWrites = Executors.newVirtualThreadPerTaskExecutor();
    private boolean closed;

    OpenAiStreams(HttpClient http, Duration timeout, int limit, PlatformRuntimeMetrics metrics) {
        this(http, timeout, Duration.ofSeconds(10), Duration.ofSeconds(30), limit, metrics);
    }

    OpenAiStreams(
            HttpClient http,
            Duration overall,
            Duration first,
            Duration idle,
            int limit,
            PlatformRuntimeMetrics metrics) {
        this.http = http;
        overallNanos = overall.toNanos();
        firstNanos = Math.min(overallNanos, first.toNanos());
        idleNanos = Math.min(overallNanos, idle.toNanos());
        heartbeatNanos = Math.max(1L, idleNanos / 2);
        eventLimit = Math.min(256 * 1024, limit);
        this.metrics = metrics;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    GatewayResponse open(HttpRequest request, String alias, boolean includeUsage, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return open(
                request,
                alias,
                includeUsage,
                abort,
                null,
                System.nanoTime() + overallNanos,
                OpenAiTools.Selection.NONE);
    }

    GatewayResponse open(
            HttpRequest request,
            String alias,
            boolean includeUsage,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            OpenAiTools.Selection tools)
            throws IOException, InterruptedException {
        var attempt = new Attempt(alias, includeUsage, usage, tools);
        synchronized (this) {
            activate(attempt, deadline);
        }
        return dispatch(request, abort, deadline, attempt);
    }

    GatewayResponse openResponses(
            HttpRequest request,
            String alias,
            OpenAiResponses.Request spec,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline)
            throws IOException, InterruptedException {
        var attempt = new Attempt(new OpenAiResponseEvents(alias, spec, usage), usage);
        synchronized (this) {
            activate(attempt, deadline);
        }
        return dispatch(request, abort, deadline, attempt);
    }

    // The lifecycle lock is held only while registering the deadline and active attempt.
    private void activate(Attempt attempt, long deadline) throws IOException {
        if (closed) {
            if (attempt.usage != null) attempt.usage.finish(SHUTDOWN, null, null);
            throw new IOException("LLM service is shutting down");
        }
        active.add(attempt);
        synchronized (attempt) {
            attempt.timer = deadlines.schedule(
                    () -> attempt.finish(TIMEOUT), deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        }
    }

    private GatewayResponse dispatch(HttpRequest request, RequestAbortSignal abort, long deadline, Attempt attempt)
            throws IOException, InterruptedException {
        try {
            if (abort != RequestAbortSignal.NONE) {
                if (abort.isAborted()) attempt.finish(CLIENT_CLOSED);
                else abort.whenAborted().thenRun(() -> attempt.finish(CLIENT_CLOSED));
            }
            if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Provider stream deadline expired");
            return attempt.open(request);
        } catch (HttpTimeoutException e) {
            attempt.finish(TIMEOUT, OpenAiApi.safeToRetry(e));
            throw e;
        } catch (InterruptedException | IOException | RuntimeException e) {
            attempt.finish(UPSTREAM_ERROR, OpenAiApi.safeToRetry(e));
            if (attempt.outcome == TIMEOUT) throw new HttpTimeoutException("Provider stream timed out");
            throw e;
        }
    }

    @Override
    public void close() {
        Attempt[] pending;
        synchronized (this) {
            closed = true;
            pending = active.toArray(Attempt[]::new);
        }
        for (var attempt : pending) attempt.finish(SHUTDOWN);
        deadlines.shutdownNow();
        usageWrites.close();
    }

    private static byte[] error(String code, String message) {
        var root = OpenAiChatJson.JSON.createObjectNode();
        root.putObject("error")
                .put("code", code)
                .put("type", "server_error")
                .putNull("param")
                .put("message", message);
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(root));
    }

    private final class Attempt {
        final OpenAiStreamInput input = new OpenAiStreamInput();
        final OpenAiSseDecoder decoder = new OpenAiSseDecoder(eventLimit);
        final OpenAiStreamChunks chunks;
        private OpenAiResponseEvents responses;
        final long firstDeadline = System.nanoTime() + firstNanos;
        ByteBuffer batch;
        CompletableFuture<HttpResponse<OpenAiStreamInput>> exchange;
        ScheduledFuture<?> timer;
        Thread writing;
        boolean terminalWrite;
        volatile LlmStreamOutcome outcome;

        final LlmUsageAttempt usage;

        Attempt(String alias, boolean includeUsage, LlmUsageAttempt usage, OpenAiTools.Selection tools) {
            this.usage = usage;
            chunks = new OpenAiStreamChunks(alias, includeUsage, usage, tools);
        }

        Attempt(OpenAiResponseEvents responses, LlmUsageAttempt usage) {
            this.usage = usage;
            this.chunks = null;
            this.responses = responses;
        }

        GatewayResponse open(HttpRequest request) throws IOException, InterruptedException {
            CompletableFuture<HttpResponse<OpenAiStreamInput>> headers;
            synchronized (this) {
                checkActive();
                headers = exchange = http.sendAsync(request, info -> input);
            }
            HttpResponse<OpenAiStreamInput> response;
            try {
                response = headers.get(firstDeadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } catch (TimeoutException e) {
                throw new HttpTimeoutException("Provider stream timed out");
            } catch (ExecutionException | CancellationException e) {
                if (e.getCause() instanceof java.net.ConnectException connect) throw connect;
                if (e.getCause() instanceof HttpTimeoutException timeout) throw timeout;
                throw new IOException("Provider stream unavailable");
            } finally {
                // Keep pending headers cancellable until finish() on timeout or interruption.
                if (headers.isDone())
                    synchronized (this) {
                        exchange = null;
                    }
            }
            OpenAiChatAdapter.checkStatus(response.statusCode());
            var types = response.headers().allValues("content-type");
            if (types.size() != 1 || !JsonContentType.matchesEventStream(types.getFirst()))
                throw OpenAiApi.Failure.provider();
            byte[] first = next(firstDeadline);
            return GatewayResponse.stream(200, HEADERS, sink -> produce(sink, first), () -> finish(CLIENT_CLOSED));
        }

        private void checkActive() throws IOException {
            if (outcome == TIMEOUT) throw new HttpTimeoutException("Provider stream timed out");
            if (outcome != null) throw new IOException("Chat stream closed");
        }

        private byte[] next(long deadline) throws IOException, InterruptedException {
            while (true) {
                checkActive();
                if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Provider stream timed out");
                if (batch == null || !batch.hasRemaining()) {
                    batch = null;
                    batch = input.read(deadline);
                }
                byte[] data = decoder.next(batch);
                if (data != null) {
                    byte[] frame = responses == null ? chunks.project(data) : responses.project(data);
                    if (responses != null && frame.length > eventLimit) throw OpenAiApi.Failure.provider();
                    if (frame != null) return frame;
                }
            }
        }

        private void produce(GatewayStreamSink sink, byte[] frame) throws Exception {
            try {
                long idleDeadline = 0;
                while (sink.isOpen()) {
                    var terminal = responses == null
                            ? (frame == OpenAiStreamChunks.DONE ? SUCCESS : null)
                            : responses.terminal();
                    if (terminal != null) {
                        write(sink, frame, terminal);
                        return;
                    }
                    write(sink, frame, null);
                    long now = System.nanoTime();
                    if (frame != HEARTBEAT) idleDeadline = now + idleNanos;
                    try {
                        frame = next(now + Math.min(idleDeadline - now, heartbeatNanos));
                    } catch (IOException | OpenAiApi.Failure e) {
                        if (e instanceof HttpTimeoutException
                                && outcome == null
                                && idleDeadline - System.nanoTime() > 0) {
                            frame = HEARTBEAT;
                            continue;
                        }
                        boolean timeout = outcome == TIMEOUT || e instanceof HttpTimeoutException;
                        if (outcome == null) {
                            byte[] error =
                                    responses == null ? (timeout ? TIMEOUT_FRAME : INVALID) : responses.error(timeout);
                            write(sink, error, timeout ? TIMEOUT : UPSTREAM_ERROR);
                        } else if (outcome == TIMEOUT) throw new IOException("Stream exceeded its overall deadline");
                        return;
                    }
                }
            } finally {
                finish(CLIENT_CLOSED);
            }
        }

        private void write(GatewayStreamSink sink, byte[] frame, LlmStreamOutcome onDelivery) throws Exception {
            synchronized (this) {
                checkActive();
                writing = Thread.currentThread();
                terminalWrite = onDelivery != null;
                if (terminalWrite) input.cancel();
            }
            try {
                sink.write(frame);
                if (onDelivery != null) finish(onDelivery);
            } finally {
                synchronized (this) {
                    writing = null;
                    terminalWrite = false;
                }
            }
        }

        void finish(LlmStreamOutcome reason) {
            finish(reason, false);
        }

        private void finish(LlmStreamOutcome reason, boolean beforeRetry) {
            LlmUsageStore.Counts counts;
            synchronized (this) {
                if (outcome != null) return;
                // A client may close immediately on reading [DONE] or an error. Let the terminal write
                // report whether it was delivered. Its upstream subscription is already cancelled.
                if (reason == CLIENT_CLOSED && terminalWrite) return;
                outcome = reason;
                input.cancel();
                if (exchange != null) exchange.cancel(true);
                if (writing != null && writing != Thread.currentThread()) writing.interrupt();
                timer.cancel(false);
                counts = responses == null ? chunks.counts : responses.counts;
                if (usage != null && !beforeRetry) usage.finish(reason, counts, usageWrites);
            }
            synchronized (OpenAiStreams.this) {
                active.remove(this);
            }
            metrics.llmStreamFinished(
                    reason, responses == null ? chunks.totalTokens() : counts == null ? -1 : counts.total());
            // Release the shared caller/alias lease on the request thread before the next admission.
            if (beforeRetry && usage != null) usage.finishBeforeRetry(reason);
        }
    }
}
