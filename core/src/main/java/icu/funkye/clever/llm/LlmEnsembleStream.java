package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Holds the judge permit until both its dispatch worker and the response producer have exited. */
final class LlmEnsembleStream {
    private final ReentrantLock lock = new ReentrantLock();

    private final Semaphore capacity;
    private final AtomicInteger owners = new AtomicInteger(2);
    private GatewayResponse upstream;
    private boolean started;
    private boolean closed;

    LlmEnsembleStream(Semaphore capacity) {
        this.capacity = capacity;
    }

    void release() {
        if (owners.decrementAndGet() == 0) capacity.release();
    }

    void open(GatewayResponse reply) throws IOException {
        if (reply == null) throw OpenAiApi.Failure.provider();
        if (reply.status() != 200 || !reply.streaming()) {
            reply.abortStream();
            throw OpenAiApi.Failure.provider();
        }
        lock.lock();
        try {
            if (!closed) {
                upstream = reply;
                return;
            }
        } finally {
            lock.unlock();
        }
        // Cancellation won while a non-interruptible dispatch was opening the connection.
        reply.abortStream();
        throw new IOException("Request aborted");
    }

    GatewayResponse attach(
            GatewayResponse inspected, RequestAbortSignal signal, List<JsonNode> panel, boolean includeUsage) {
        if (signal != RequestAbortSignal.NONE) signal.whenAborted().thenRun(this::abort);
        return GatewayResponse.stream(
                inspected.status(),
                inspected.headers(),
                sink -> produce(inspected, new Relay(sink, panel, includeUsage)),
                this::abort);
    }

    void abort() {
        GatewayResponse reply;
        boolean unopened;
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            unopened = !started;
            reply = upstream;
            upstream = null;
        } finally {
            lock.unlock();
        }
        try {
            if (reply != null) reply.abortStream();
        } finally {
            if (unopened) release();
        }
    }

    private void produce(GatewayResponse inspected, GatewayStreamSink sink) throws Exception {
        lock.lock();
        try {
            if (closed || started) throw new IOException("Judge stream is unavailable");
            started = true;
        } finally {
            lock.unlock();
        }
        try {
            inspected.stream().produce(sink);
            lock.lock();
            try {
                closed = true;
                upstream = null;
            } finally {
                lock.unlock();
            }
        } finally {
            try {
                abort();
            } finally {
                release();
            }
        }
    }

    /** Consumes already projected and inspected Chat chunks. Never buffers the answer. */
    private static final class Relay implements GatewayStreamSink {
        private final GatewayStreamSink sink;
        private final List<JsonNode> panel;
        private boolean includeUsage;
        private boolean terminal;
        private ObjectNode trailer;

        private Relay(GatewayStreamSink sink, List<JsonNode> panel, boolean includeUsage) {
            this.sink = sink;
            this.panel = panel;
            this.includeUsage = includeUsage;
        }

        @Override
        public boolean isOpen() {
            return sink.isOpen();
        }

        @Override
        public void write(byte[] bytes) throws Exception {
            var frame = LlmChatGuardrails.Frame.parse(bytes);
            if (frame.error()) includeUsage = false;
            if (frame.done() && includeUsage && trailer != null) {
                var sum = LlmHeadroomUsage.chatTotal(panel, trailer.path("usage"));
                if (sum != null) {
                    trailer.set("usage", sum);
                    sink.write(OpenAiStreamChunks.frame(JSON.writeValueAsBytes(trailer)));
                }
                includeUsage = false;
            }
            var event = frame.json();
            if (event == null || frame.error()) {
                sink.write(bytes);
                return;
            }
            terminal |= frame.terminal();
            var usage = event.remove("usage");
            if (terminal && includeUsage && usage != null && !usage.isNull()) {
                if (trailer == null) {
                    trailer = JSON.createObjectNode();
                    for (String key : List.of("id", "created", "object", "model")) trailer.set(key, event.get(key));
                    trailer.putArray("choices");
                    trailer.set("usage", usage);
                } else if (!trailer.path("usage").equals(usage)) includeUsage = false;
            }
            if (frame.delta() != null)
                sink.write(usage == null ? bytes : OpenAiStreamChunks.frame(JSON.writeValueAsBytes(event)));
        }
    }
}
