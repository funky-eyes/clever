package icu.funkye.clever.llm;

import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.JsonContentType;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.upstream.ApacheLlmTransport;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.*;

/** Owns the deadlines and cancellable attempts associated with one gateway lifecycle. */
final class OpenAiStreams implements AutoCloseable {
    private final ReentrantLock lock = new ReentrantLock();

    private static final Map<String, String> HEADERS = Map.of(
            "content-type", "text/event-stream; charset=utf-8", "cache-control", "no-store", "pragma", "no-cache");
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    private static final byte[] INVALID = error("upstream_error", "The model provider stream was interrupted.");
    private static final byte[] TIMEOUT_FRAME = error("upstream_timeout", "The model provider timed out.");
    private final ApacheLlmTransport http;
    private final long overallNanos, firstNanos, idleNanos;
    private final int eventLimit;
    private final int responseLimit;
    private final long heartbeatNanos;
    private final PlatformRuntimeMetrics metrics;
    private final HashSet<Attempt> active = new HashSet<>();
    private final ScheduledThreadPoolExecutor deadlines = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("clever-llm-stream-deadline").factory());
    private final ExecutorService usageWrites = Executors.newVirtualThreadPerTaskExecutor();
    private boolean closed;

    OpenAiStreams(ApacheLlmTransport http, Duration timeout, int limit, PlatformRuntimeMetrics metrics) {
        this(http, timeout, Duration.ofSeconds(10), Duration.ofSeconds(30), limit, metrics);
    }

    OpenAiStreams(
            ApacheLlmTransport http,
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
        responseLimit = limit;
        this.metrics = metrics;
        deadlines.setRemoveOnCancelPolicy(true);
    }

    GatewayResponse open(
            ApacheLlmTransport.Request request, String alias, boolean includeUsage, RequestAbortSignal abort)
            throws IOException, InterruptedException {
        return open(
                request,
                alias,
                includeUsage,
                abort,
                null,
                System.nanoTime() + overallNanos,
                OpenAiTools.Selection.NONE,
                false,
                false);
    }

    GatewayResponse open(
            ApacheLlmTransport.Request request,
            String alias,
            boolean includeUsage,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            OpenAiTools.Selection tools,
            boolean anthropic,
            boolean azure)
            throws IOException, InterruptedException {
        return open(request, alias, includeUsage, abort, usage, deadline, tools, anthropic, azure, false, false, 1);
    }

    GatewayResponse open(
            ApacheLlmTransport.Request request,
            String alias,
            boolean includeUsage,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            OpenAiTools.Selection tools,
            boolean anthropic,
            boolean azure,
            boolean audioOutput,
            boolean logprobs,
            int expectedChoices)
            throws IOException, InterruptedException {
        var audio = audioOutput ? new OpenAiChatAudio.Stream(responseLimit) : null;
        var chunks = new OpenAiStreamChunks(alias, includeUsage, usage, tools, azure, audio, logprobs, expectedChoices);
        var attempt = new Attempt(chunks, anthropic ? new AnthropicEvents(chunks) : null, usage);
        return dispatch(request, abort, deadline, attempt);
    }

    GatewayResponse openNative(
            ApacheLlmTransport.Request request,
            String alias,
            boolean includeUsage,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            OpenAiTools.Selection tools,
            NativeLlmProvider provider,
            String nativeModel)
            throws IOException, InterruptedException {
        var chunks = new OpenAiStreamChunks(alias, includeUsage, usage, tools);
        var frames = new NativeFrames(
                provider.stream(nativeModel, eventLimit, tools.legacy()), provider.streamContentType());
        return dispatch(request, abort, deadline, new Attempt(chunks, null, usage, frames));
    }

    GatewayResponse openGoogleGemini(
            ApacheLlmTransport.Request request, RequestAbortSignal abort, LlmUsageAttempt usage, long deadline)
            throws IOException, InterruptedException {
        return dispatch(
                request, abort, deadline, new Attempt(new GoogleGemini.Stream(responseLimit, usage), null, usage));
    }

    GatewayResponse openTranscription(
            ApacheLlmTransport.Request request,
            OpenAiAudioUpload.Request input,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            boolean meterDuration)
            throws IOException, InterruptedException {
        var chunks = new OpenAiAudioUpload.Stream(input, responseLimit, usage, meterDuration);
        return dispatch(request, abort, deadline, new Attempt(chunks, null, usage));
    }

    GatewayResponse openSpeech(
            ApacheLlmTransport.Request request,
            OpenAiSpeech.Format format,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline)
            throws IOException, InterruptedException {
        return dispatch(request, abort, deadline, new Attempt(format, usage, -1));
    }

    GatewayResponse openFileContent(
            ApacheLlmTransport.Request request, long expectedSize, RequestAbortSignal abort, long deadline)
            throws IOException, InterruptedException {
        if (expectedSize < 0 || expectedSize > responseLimit) throw OpenAiApi.Failure.provider();
        return dispatch(request, abort, deadline, new Attempt(null, null, expectedSize));
    }

    GatewayResponse openVideo(ApacheLlmTransport.Request request, RequestAbortSignal abort, long deadline, int maxBytes)
            throws IOException, InterruptedException {
        return dispatch(request, abort, deadline, new Attempt(null, null, -1, maxBytes));
    }

    GatewayResponse openPassthrough(
            ApacheLlmTransport.Request request,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            LlmPassthroughMatch.BufferedUsage metering)
            throws IOException, InterruptedException {
        var attempt = new Attempt(null, usage, -1, 0, true);
        attempt.passthroughMetering = metering;
        return dispatch(request, abort, deadline, attempt);
    }

    GatewayResponse openText(
            ApacheLlmTransport.Request request,
            String alias,
            OpenAiTextCompletions.Request spec,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline)
            throws IOException, InterruptedException {
        var chunks = new OpenAiTextCompletions.Stream(alias, spec, usage, eventLimit);
        return dispatch(request, abort, deadline, new Attempt(chunks, null, usage));
    }

    GatewayResponse openResponses(
            ApacheLlmTransport.Request request,
            String alias,
            OpenAiResponses.Request spec,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            OpenAiResponses.NativeIds ids)
            throws IOException, InterruptedException {
        var attempt = new Attempt(new OpenAiResponseEvents(alias, spec, usage, ids), null, usage);
        return dispatch(request, abort, deadline, attempt);
    }

    GatewayResponse openResponsesFromChat(
            ApacheLlmTransport.Request request,
            String alias,
            OpenAiResponses.Request spec,
            OpenAiTools.Selection tools,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            boolean anthropic,
            boolean azure)
            throws IOException, InterruptedException {
        var events = new OpenAiResponseEvents(alias, spec, usage);
        var bridge = new OpenAiResponsesChatEvents(alias, tools, events, usage, eventLimit, anthropic, azure);
        return dispatch(request, abort, deadline, new Attempt(events, bridge, usage));
    }

    GatewayResponse openResponsesFromNative(
            ApacheLlmTransport.Request request,
            String alias,
            OpenAiResponses.Request spec,
            OpenAiTools.Selection tools,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            NativeLlmProvider provider,
            String nativeModel)
            throws IOException, InterruptedException {
        var events = new OpenAiResponseEvents(alias, spec, usage);
        var bridge = new OpenAiResponsesChatEvents(alias, tools, events, usage, eventLimit, false);
        var frames = new NativeFrames(provider.stream(nativeModel, eventLimit), provider.streamContentType());
        return dispatch(request, abort, deadline, new Attempt(events, bridge, usage, frames));
    }

    GatewayResponse openMessages(
            ApacheLlmTransport.Request request,
            String alias,
            Set<String> tools,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            boolean beta,
            boolean aws)
            throws IOException, InterruptedException {
        return dispatch(
                request,
                abort,
                deadline,
                new Attempt(new AnthropicMessageEvents(alias, tools, usage, beta), usage, aws));
    }

    GatewayResponse openMessagesFromChat(
            ApacheLlmTransport.Request request,
            String alias,
            OpenAiTools.Selection tools,
            RequestAbortSignal abort,
            LlmUsageAttempt usage,
            long deadline,
            boolean azure)
            throws IOException, InterruptedException {
        var events = new OpenAiAnthropicEvents(alias, tools, usage, eventLimit, azure);
        return dispatch(request, abort, deadline, new Attempt(events, usage));
    }

    private GatewayResponse dispatch(
            ApacheLlmTransport.Request request, RequestAbortSignal abort, long deadline, Attempt attempt)
            throws IOException, InterruptedException {
        long hardDeadline = attempt.timing == null ? deadline : attempt.timing.requestDeadline();
        lock.lock();
        try {
            if (closed) {
                if (attempt.usage != null) attempt.usage.finish(SHUTDOWN, null, null);
                throw new IOException("LLM service is shutting down");
            }
            active.add(attempt);
            attempt.lock.lock();
            try {
                attempt.timer = deadlines.schedule(
                        () -> attempt.finish(TIMEOUT), hardDeadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            } finally {
                attempt.lock.unlock();
            }
        } finally {
            lock.unlock();
        }
        try {
            if (abort != RequestAbortSignal.NONE) {
                if (abort.isAborted()) attempt.finish(CLIENT_CLOSED);
                else abort.whenAborted().thenRun(() -> attempt.finish(CLIENT_CLOSED));
            }
            return attempt.open(request, hardDeadline);
        } catch (HttpTimeoutException e) {
            var failure = attempt.timing == null ? e : attempt.timing.classify(e);
            attempt.finish(TIMEOUT, OpenAiApi.safeToRetry(failure), OpenAiApi.refundableRejection(failure));
            throw failure;
        } catch (InterruptedException | IOException | RuntimeException e) {
            attempt.finish(UPSTREAM_ERROR, OpenAiApi.safeToRetry(e), OpenAiApi.refundableRejection(e));
            if (attempt.outcome == TIMEOUT) throw new HttpTimeoutException("Provider stream timed out");
            throw e;
        }
    }

    @Override
    public void close() {
        Attempt[] pending;
        lock.lock();
        try {
            closed = true;
            pending = active.toArray(Attempt[]::new);
        } finally {
            lock.unlock();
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

    interface CompletionChunks {
        byte[] project(byte[] data);

        LlmUsageStore.Counts counts();
    }

    /** SSE protocols with a total wire-byte limit and a protocol-specific clean EOF. */
    abstract static class BoundedChunks implements CompletionChunks {
        static final byte[] END = new byte[0];
        private int remainingBytes;

        BoundedChunks(int maxBytes) {
            remainingBytes = maxBytes;
        }

        final void readBatch(ByteBuffer batch) {
            if (batch.remaining() > remainingBytes) throw OpenAiApi.Failure.provider();
            remainingBytes -= batch.remaining();
        }

        abstract byte[] end(boolean incomplete);
    }

    private final class NativeFrames {
        private static final byte[] DONE = {'[', 'D', 'O', 'N', 'E', ']'};
        private final NativeLlmProvider.Stream provider;
        private final String contentType;
        private final ArrayDeque<tools.jackson.databind.node.ObjectNode> outputs = new ArrayDeque<>();
        private int remainingBytes = responseLimit;
        private boolean ended;
        private boolean finishProjected;

        NativeFrames(NativeLlmProvider.Stream provider, String contentType) {
            this.provider = provider;
            this.contentType = contentType;
        }

        void append(tools.jackson.databind.node.ObjectNode event) {
            if (outputs.size() >= 16) throw OpenAiApi.Failure.provider();
            outputs.addLast(event);
        }

        void accept(ByteBuffer batch) {
            var event = provider.next(batch);
            if (event != null) provider.accept(event, this::append);
        }

        void limit(ByteBuffer batch) {
            if (batch.remaining() > remainingBytes) throw OpenAiApi.Failure.provider();
            remainingBytes -= batch.remaining();
        }

        void end() {
            provider.end(this::append);
            ended = true;
        }
    }

    private final class Attempt {
        private final ReentrantLock lock = new ReentrantLock();

        final ApacheLlmTransport.Stream input;
        final OpenAiSseDecoder decoder = new OpenAiSseDecoder(eventLimit);
        final CompletionChunks chunks;
        final OpenAiResponseEvents responses;
        final OpenAiResponsesChatEvents bridge;
        final AnthropicEvents anthropic;
        final NativeFrames nativeFrames;
        final AnthropicOutputEvents messages;
        final BedrockEventStream bedrockMessages;
        int remainingBedrockBytes = responseLimit;
        final OpenAiSpeech.Format speechFormat;
        final long fileSize;
        final int videoLimit;
        final boolean passthrough;
        LlmPassthroughMatch.BufferedUsage passthroughMetering;
        LlmPassthroughUsage.Capture passthroughCapture;
        boolean binaryFixedLength;
        int binaryRemaining;
        final LlmTargetTimeouts.Budget timing = LlmTargetTimeouts.currentStream();
        final long firstDeadline = timing == null ? System.nanoTime() + firstNanos : timing.attemptDeadline();
        long lastProviderChunk;
        ByteBuffer batch;
        ScheduledFuture<?> timer;
        Thread writing;
        boolean terminalWrite;
        volatile LlmStreamOutcome outcome;

        final LlmUsageAttempt usage;
        LlmSseSummary sse;
        final LlmHealthAttempt health = LlmHealthAttempt.current();
        boolean handedOff;

        Attempt(CompletionChunks chunks, AnthropicEvents anthropic, LlmUsageAttempt usage) {
            this(chunks, anthropic, usage, null);
        }

        Attempt(CompletionChunks chunks, AnthropicEvents anthropic, LlmUsageAttempt usage, NativeFrames nativeFrames) {
            this.usage = usage;
            this.nativeFrames = nativeFrames;
            this.chunks = chunks;
            responses = null;
            bridge = null;
            this.anthropic = anthropic;
            messages = null;
            bedrockMessages = null;
            speechFormat = null;
            fileSize = -1;
            videoLimit = 0;
            passthrough = false;
            input = new ApacheLlmTransport.Stream();
        }

        Attempt(OpenAiResponseEvents responses, OpenAiResponsesChatEvents bridge, LlmUsageAttempt usage) {
            this(responses, bridge, usage, null);
        }

        Attempt(
                OpenAiResponseEvents responses,
                OpenAiResponsesChatEvents bridge,
                LlmUsageAttempt usage,
                NativeFrames nativeFrames) {
            this.usage = usage;
            this.responses = responses;
            this.bridge = bridge;
            chunks = null;
            anthropic = null;
            this.nativeFrames = nativeFrames;
            messages = null;
            bedrockMessages = null;
            speechFormat = null;
            fileSize = -1;
            videoLimit = 0;
            passthrough = false;
            input = new ApacheLlmTransport.Stream();
        }

        Attempt(AnthropicOutputEvents messages, LlmUsageAttempt usage) {
            this(messages, usage, false);
        }

        Attempt(AnthropicOutputEvents messages, LlmUsageAttempt usage, boolean aws) {
            this.usage = usage;
            bedrockMessages = aws ? new BedrockEventStream(eventLimit) : null;
            this.messages = messages;
            responses = null;
            bridge = null;
            chunks = null;
            anthropic = null;
            nativeFrames = null;
            speechFormat = null;
            fileSize = -1;
            videoLimit = 0;
            passthrough = false;
            input = new ApacheLlmTransport.Stream();
        }

        Attempt(OpenAiSpeech.Format format, LlmUsageAttempt usage, long fileSize) {
            this(format, usage, fileSize, 0);
        }

        Attempt(OpenAiSpeech.Format format, LlmUsageAttempt usage, long fileSize, int videoLimit) {
            this(format, usage, fileSize, videoLimit, false);
        }

        Attempt(OpenAiSpeech.Format format, LlmUsageAttempt usage, long fileSize, int videoLimit, boolean passthrough) {
            this.videoLimit = videoLimit;
            this.passthrough = passthrough;
            input = passthrough ? ApacheLlmTransport.Stream.forByteRelay() : new ApacheLlmTransport.Stream();
            this.fileSize = fileSize;
            this.usage = usage;
            speechFormat = format;
            responses = null;
            bridge = null;
            chunks = null;
            anthropic = null;
            nativeFrames = null;
            messages = null;
            bedrockMessages = null;
        }

        GatewayResponse open(ApacheLlmTransport.Request request, long deadline)
                throws IOException, InterruptedException {
            checkActive();
            long budget = deadline - System.nanoTime();
            if (budget <= 0) throw new HttpTimeoutException("Provider stream timed out");
            lock.lock();
            try {
                checkActive();
                if (usage != null) usage.dispatched();
            } finally {
                lock.unlock();
            }
            LlmHealthAttempt.dispatched();
            http.open(request, Duration.ofNanos(budget), input);
            boolean video = videoLimit > 0;
            boolean binary = passthrough || video || speechFormat != null || fileSize >= 0;
            var response = input.headers(binary ? Math.min(firstDeadline, deadline) : firstDeadline);
            if (passthrough) return openPassthrough(response, deadline);
            if (fileSize >= 0 && response.statusCode() == 404) throw OpenAiFiles.notFound();
            if (video && (response.statusCode() == 403 || response.statusCode() == 404))
                throw OpenAiVideoWire.assetNotFound();
            if (responses != null) responses.checkStatus(response.statusCode());
            byte[] rejection = LlmProviderThrottle.readsBody(response.statusCode(), response.headers())
                    ? readRateLimitBody(Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100)))
                    : null;
            OpenAiChatAdapter.checkStatus(response.statusCode(), response.headers(), rejection);
            if (binary) {
                int length = fileSize >= 0
                        ? OpenAiFilesWire.contentLength(response.headers(), (int) fileSize)
                        : video
                                ? OpenAiVideoWire.contentLength(response.headers(), videoLimit)
                                : OpenAiSpeech.length(response.headers(), speechFormat, responseLimit);
                binaryFixedLength = length >= 0;
                binaryRemaining = binaryFixedLength ? length : (video ? videoLimit : responseLimit);
                byte[] first = nextBinary(Math.min(firstDeadline, deadline));
                if (first == null) {
                    if (fileSize != 0) throw OpenAiApi.Failure.provider();
                    finish(SUCCESS);
                    return GatewayResponse.of(200, "application/octet-stream", new byte[0])
                            .withNoStore();
                }
                if (usage != null) usage.content();
                handOff();
                return GatewayResponse.stream(
                        200,
                        Map.of(
                                "content-type",
                                video
                                        ? "video/mp4"
                                        : fileSize >= 0 ? "application/octet-stream" : speechFormat.mediaType(),
                                "cache-control",
                                "no-store",
                                "pragma",
                                "no-cache",
                                "x-content-type-options",
                                "nosniff"),
                        sink -> produceBinary(sink, first, deadline),
                        () -> finish(CLIENT_CLOSED));
            }
            var types = response.headers().allValues("content-type");
            String contentType = nativeFrames != null
                    ? nativeFrames.contentType
                    : bedrockMessages != null ? BedrockEventStream.CONTENT_TYPE : "text/event-stream";
            if (types.size() != 1 || !JsonContentType.matches(types.getFirst(), contentType))
                throw OpenAiApi.Failure.provider();
            // Only the shared SSE decoder has a comparable upstream event boundary.
            if (usage != null && nativeFrames == null && bedrockMessages == null) sse = usage.beginSse();
            byte[] first = next(firstDeadline);
            handOff();
            return GatewayResponse.stream(200, HEADERS, sink -> produce(sink, first), () -> finish(CLIENT_CLOSED));
        }

        private GatewayResponse openPassthrough(ApacheLlmTransport.StreamHeaders response, long deadline)
                throws IOException, InterruptedException {
            int status = response.statusCode();
            var headers = response.headers();
            LlmPassthroughWire.checkStatus(status, headers);
            int length = LlmPassthroughWire.responseLength(headers, responseLimit);
            binaryFixedLength = length >= 0;
            binaryRemaining = binaryFixedLength ? length : responseLimit;
            byte[] first = nextBinary(Math.min(firstDeadline, deadline));
            if (first == null) {
                finish(SUCCESS);
                return GatewayResponse.empty(status).withNoStore();
            }
            if (status == 204 || status == 205) throw OpenAiApi.Failure.provider();
            var safeHeaders = LlmPassthroughWire.responseHeaders(headers);
            passthroughCapture =
                    LlmPassthroughUsage.response(passthroughMetering, length, safeHeaders.get("content-type"));
            if (passthroughCapture != null) passthroughCapture.append(first);
            if (usage != null) usage.content();
            handOff();
            return GatewayResponse.stream(
                    status, safeHeaders, sink -> produceBinary(sink, first, deadline), () -> finish(CLIENT_CLOSED));
        }

        private void handOff() throws IOException {
            if (health != null) {
                lock.lock();
                try {
                    checkActive();
                    handedOff = true;
                } finally {
                    lock.unlock();
                }
            }
        }

        private byte[] readRateLimitBody(long deadline) throws InterruptedException {
            var bytes = new java.io.ByteArrayOutputStream();
            int limit = Math.min(responseLimit, LlmProviderThrottle.MAX_BODY_BYTES);
            try {
                for (ByteBuffer batch; (batch = input.readOrEnd(deadline)) != null; ) {
                    int count = batch.remaining();
                    if (count > limit - bytes.size()) return null;
                    bytes.write(batch.array(), batch.arrayOffset() + batch.position(), count);
                }
                return bytes.toByteArray();
            } catch (IOException incomplete) {
                return null;
            }
        }

        private byte[] nextBinary(long deadline) throws IOException, InterruptedException {
            checkActive();
            var bytes = readProvider(deadline, true);
            if (bytes == null) {
                if (binaryFixedLength && binaryRemaining != 0)
                    throw new IOException("Provider binary response is truncated");
                return null;
            }
            int count = bytes.remaining();
            if (count > binaryRemaining) throw new IOException("Provider binary response exceeded the response limit");
            binaryRemaining -= count;
            byte[] chunk = new byte[count];
            bytes.get(chunk);
            if (passthroughCapture != null) passthroughCapture.append(chunk);
            return chunk;
        }

        private void produceBinary(GatewayStreamSink sink, byte[] chunk, long deadline) throws Exception {
            try {
                while (sink.isOpen()) {
                    write(sink, chunk, null);
                    if (!sink.isOpen()) return;
                    try {
                        chunk = nextBinary(Math.min(deadline, idleDeadline(System.nanoTime() + idleNanos)));
                    } catch (HttpTimeoutException e) {
                        finish(TIMEOUT);
                        throw e;
                    } catch (IOException e) {
                        finish(sink.isOpen() ? UPSTREAM_ERROR : CLIENT_CLOSED);
                        throw e;
                    }
                    if (chunk == null) {
                        finish(SUCCESS);
                        return;
                    }
                }
            } finally {
                finish(CLIENT_CLOSED);
            }
        }

        private void checkActive() throws IOException {
            if (outcome == TIMEOUT) throw new HttpTimeoutException("Provider stream timed out");
            if (outcome != null) throw new IOException("Chat stream closed");
        }

        private byte[] nextNative(long deadline) throws IOException, InterruptedException {
            while (true) {
                checkActive();
                if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Provider stream timed out");
                if (bridge != null) {
                    var pending = bridge.pending();
                    if (pending != null) return boundedFrame(pending);
                }
                var chunk = nativeFrames.outputs.pollFirst();
                if (chunk != null) {
                    var frame = bridge == null ? ((OpenAiStreamChunks) chunks).project(chunk) : bridge.project(chunk);
                    if (frame != null) return boundedFrame(frame);
                    continue;
                }
                if (nativeFrames.ended) {
                    if (nativeFrames.finishProjected) throw OpenAiApi.Failure.provider();
                    nativeFrames.finishProjected = true;
                    return boundedFrame(
                            bridge == null ? chunks.project(NativeFrames.DONE) : bridge.project(NativeFrames.DONE));
                }
                if (batch == null || !batch.hasRemaining()) {
                    batch = readProvider(deadline, true);
                    if (batch == null) {
                        nativeFrames.end();
                        continue;
                    }
                    nativeFrames.limit(batch);
                }
                nativeFrames.accept(batch);
            }
        }

        private byte[] next(long deadline) throws IOException, InterruptedException {
            if (nativeFrames != null) return nextNative(deadline);
            while (true) {
                checkActive();
                if (deadline - System.nanoTime() <= 0) throw new HttpTimeoutException("Provider stream timed out");
                if (bridge != null || messages != null) {
                    byte[] pending = bridge != null ? bridge.pending() : messages.pending();
                    if (pending != null) return boundedFrame(pending);
                }
                if (anthropic != null && anthropic.donePending()
                        || chunks instanceof OpenAiStreamChunks chat && chat.donePending())
                    return OpenAiStreamChunks.DONE;
                if (batch == null || !batch.hasRemaining()) {
                    batch = null;
                    if (chunks instanceof BoundedChunks bounded) {
                        batch = readProvider(deadline, true);
                        if (batch == null) return bounded.end(decoder.hasIncompleteEvent());
                        bounded.readBatch(batch);
                    } else {
                        batch = readProvider(deadline, false);
                    }
                    if (bedrockMessages != null) {
                        if (batch.remaining() > remainingBedrockBytes) throw OpenAiApi.Failure.provider();
                        remainingBedrockBytes -= batch.remaining();
                    }
                }
                byte[] data =
                        bedrockMessages == null ? decoder.next(batch) : bedrockMessage(bedrockMessages.next(batch));
                if (data != null) {
                    if (sse != null) sse.received(data.length);
                    byte[] frame;
                    if (bridge != null) frame = bridge.project(data);
                    else if (messages != null) frame = messages.project(data);
                    else if (responses != null) frame = responses.project(data);
                    else frame = anthropic == null ? chunks.project(data) : anthropic.project(data);
                    if (frame != null) {
                        if (responses != null || messages != null || chunks instanceof BoundedChunks)
                            frame = boundedFrame(frame);
                        if (sse != null) sse.projected();
                        return frame;
                    }
                }
            }
        }

        private ByteBuffer readProvider(long deadline, boolean allowEof) throws IOException, InterruptedException {
            var data = allowEof ? input.readOrEnd(deadline) : input.read(deadline);
            if (timing != null && data != null) lastProviderChunk = System.nanoTime();
            return data;
        }

        private long idleDeadline(long defaultDeadline) {
            return timing == null ? defaultDeadline : lastProviderChunk + timing.streamNanos();
        }

        private byte[] bedrockMessage(byte[] bytes) {
            if (bytes == null) return null;
            var event = BedrockEventStream.event(bytes);
            var chunk = event.body().path("bytes");
            if (!"chunk".equals(event.type()) || !chunk.isTextual()) throw OpenAiApi.Failure.provider();
            try {
                byte[] data = java.util.Base64.getDecoder().decode(chunk.textValue());
                if (data.length == 0 || data.length > eventLimit) throw OpenAiApi.Failure.provider();
                return data;
            } catch (IllegalArgumentException invalid) {
                throw OpenAiApi.Failure.provider();
            }
        }

        private byte[] boundedFrame(byte[] frame) {
            if (frame.length > eventLimit) throw OpenAiApi.Failure.provider();
            return frame;
        }

        private void produce(GatewayStreamSink sink, byte[] frame) throws Exception {
            try {
                long defaultIdleDeadline = 0;
                while (sink.isOpen()) {
                    if (frame == BoundedChunks.END) {
                        finish(SUCCESS);
                        return;
                    }
                    LlmStreamOutcome terminal;
                    if (messages != null) terminal = messages.terminal();
                    else if (responses != null) terminal = responses.terminal();
                    else terminal = frame == OpenAiStreamChunks.DONE ? SUCCESS : null;
                    if (terminal != null) {
                        write(sink, frame, terminal);
                        return;
                    }
                    write(sink, frame, null);
                    long now = System.nanoTime();
                    if (frame != HEARTBEAT) defaultIdleDeadline = now + idleNanos;
                    try {
                        frame = next(now + Math.min(idleDeadline(defaultIdleDeadline) - now, heartbeatNanos));
                    } catch (IOException | OpenAiApi.Failure e) {
                        if (e instanceof HttpTimeoutException
                                && outcome == null
                                && idleDeadline(defaultIdleDeadline) - System.nanoTime() > 0) {
                            frame = HEARTBEAT;
                            continue;
                        }
                        boolean timeout = outcome == TIMEOUT || e instanceof HttpTimeoutException;
                        if (outcome == null) {
                            byte[] error;
                            if (messages != null) error = messages.error(timeout);
                            else if (responses != null) error = responses.error(timeout);
                            else if (chunks instanceof GoogleGemini.Stream) error = GoogleGemini.Stream.error(timeout);
                            else error = timeout ? TIMEOUT_FRAME : INVALID;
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
            lock.lock();
            try {
                checkActive();
                writing = Thread.currentThread();
                terminalWrite = onDelivery != null;
                if (terminalWrite) input.cancel();
                if (sse != null) sse.writing();
            } finally {
                lock.unlock();
            }
            try {
                // Chat and Messages allocate a fresh array per projected data frame. Keep terminal
                // markers, errors, heartbeats and other adapters on the ordinary borrowing contract.
                if (onDelivery == null
                        && frame != HEARTBEAT
                        && (chunks instanceof OpenAiStreamChunks || messages instanceof AnthropicMessageEvents))
                    sink.writeOwned(frame);
                else sink.write(frame);
                if (sse != null) sse.written(frame.length);
                if (onDelivery != null) finish(onDelivery);
            } finally {
                lock.lock();
                try {
                    writing = null;
                    terminalWrite = false;
                } finally {
                    lock.unlock();
                }
            }
        }

        void finish(LlmStreamOutcome reason) {
            finish(reason, false, false);
        }

        private void finish(LlmStreamOutcome reason, boolean beforeRetry, boolean refundable) {
            LlmUsageStore.Counts counts;
            lock.lock();
            try {
                if (outcome != null) return;
                // A client may close immediately on reading [DONE] or an error. Let the terminal write
                // report whether it was delivered. Its upstream subscription is already cancelled.
                if (reason == CLIENT_CLOSED && terminalWrite) return;
                outcome = reason;
                input.cancel();
                if (writing != null && writing != Thread.currentThread()) writing.interrupt();
                timer.cancel(false);
                if (passthrough)
                    counts = reason == SUCCESS && passthroughCapture != null ? passthroughCapture.counts() : null;
                else if (videoLimit > 0 || speechFormat != null || fileSize >= 0) counts = null;
                else if (messages != null) counts = messages.counts();
                else if (anthropic != null) counts = anthropic.counts();
                else if (responses == null) counts = chunks.counts();
                else {
                    var reported = responses.counts;
                    counts = reported == null && bridge != null ? bridge.counts() : reported;
                }
                if (usage != null && !beforeRetry) {
                    Long millis = chunks instanceof OpenAiAudioUpload.Stream transcript
                            ? transcript.audioDurationMillis()
                            : null;
                    if (LlmUsageStore.chargeableUpload(reason, millis)) usage.finishAudio(reason, millis, usageWrites);
                    else usage.finish(reason, counts, usageWrites);
                }
                if (handedOff) {
                    var healthOutcome =
                            switch (reason) {
                                case SUCCESS -> LlmHealthStore.Outcome.SUCCESS;
                                case UPSTREAM_ERROR -> health.transportFailure(false);
                                case TIMEOUT ->
                                    writing != null && writing != Thread.currentThread()
                                            ? LlmHealthStore.Outcome.NEUTRAL
                                            : health.transportFailure(true);
                                default -> LlmHealthStore.Outcome.NEUTRAL;
                            };
                    usageWrites.execute(() -> health.finish(healthOutcome));
                }
            } finally {
                lock.unlock();
            }
            OpenAiStreams.this.lock.lock();
            try {
                active.remove(this);
            } finally {
                OpenAiStreams.this.lock.unlock();
            }
            metrics.llmStreamFinished(reason, counts == null ? -1 : counts.total());
            // Release the shared caller/alias lease on the request thread before the next admission.
            if (beforeRetry && usage != null) usage.finishBeforeRetry(reason, refundable);
        }
    }
}
