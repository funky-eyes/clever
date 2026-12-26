package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmUsageStore;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static icu.funkye.clever.llm.OpenAiChatJson.JSON;

/** Per-runtime, best-effort events that never enter the billing journal or usage ledger. */
public final class LlmUsageObjectEvents {
    private final CopyOnWriteArrayList<Consumer<Event>> cacheListeners = new CopyOnWriteArrayList<>();

    private final CopyOnWriteArrayList<Consumer<Event>> jobListeners = new CopyOnWriteArrayList<>();

    sealed interface Event permits CacheHit, JobTerminal {
        long occurredMillis();

        String type();

        void writeFields(ObjectNode output);
    }

    record CacheHit(long occurredMillis, boolean semantic, LlmUsageStore.Counts saved) implements Event {
        @Override
        public String type() {
            return "cache_hit";
        }

        @Override
        public void writeFields(ObjectNode output) {
            output.put("cache_layer", semantic ? "semantic" : "exact");
            if (saved != null) {
                output.put("saved_input_tokens", saved.input());
                output.put("saved_output_tokens", saved.output());
                output.put("saved_total_tokens", saved.total());
            }
        }
    }

    record JobTerminal(long occurredMillis, String kind, String status, Long input, Long output, Long trained)
            implements Event {
        @Override
        public String type() {
            return "job_terminal";
        }

        @Override
        public void writeFields(ObjectNode fields) {
            fields.put("job_kind", kind);
            fields.put("job_status", status);
            if (input != null) fields.put("batch_input_tokens", input);
            if (output != null) fields.put("batch_output_tokens", output);
            if (trained != null) fields.put("trained_tokens", trained);
        }
    }

    Runnable subscribeJobs(Consumer<Event> listener) {
        jobListeners.add(listener);
        return () -> jobListeners.remove(listener);
    }

    /** Notify after the first terminal state commits. Never retain the snapshot or its private model binding. */
    public void jobTerminal(String kind, LlmJobStore.Snapshot snapshot) {
        if (jobListeners.isEmpty() || !snapshot.terminal()) return;
        String status = snapshot.status();
        if ("batch".equals(kind) && OpenAiBatchJobs.terminal(status)) {
            publish(
                    jobListeners,
                    new JobTerminal(
                            System.currentTimeMillis(),
                            kind,
                            status,
                            known(snapshot.inputTokens()),
                            known(snapshot.outputTokens()),
                            null));
        } else if ("fine_tuning".equals(kind) && OpenAiFineTuningJobs.terminal(status)) {
            publish(
                    jobListeners,
                    new JobTerminal(
                            System.currentTimeMillis(), kind, status, null, null, known(snapshot.trainedTokens())));
        }
    }

    private static Long known(Long count) {
        return count != null && count >= 0 ? count : null;
    }

    Runnable subscribeCache(Consumer<Event> listener) {
        cacheListeners.add(listener);
        return () -> cacheListeners.remove(listener);
    }

    static void cacheHit(
            LlmUsageStore store,
            GatewayResponse cached,
            GatewayResponse response,
            boolean semantic,
            RequestAbortSignal abort) {
        var events =
                switch (store) {
                    case LlmAsyncUsageStore async -> async.objectEvents();
                    case JdbcLlmUsageStore jdbc -> jdbc.objectEvents();
                    case null, default -> null;
                };
        if (events == null || events.cacheListeners.isEmpty() || response.status() != 200 || abort.isAborted()) return;
        // The cache already validated the normalized Chat response. Retain only counts in the queue.
        LlmUsageStore.Counts saved;
        try {
            saved = cachedCounts(cached.body());
        } catch (RuntimeException unreadable) {
            return;
        }
        if (!abort.isAborted())
            publish(events.cacheListeners, new CacheHit(System.currentTimeMillis(), semantic, saved));
    }

    // Avoid materializing the message or any other response content for telemetry.
    private static LlmUsageStore.Counts cachedCounts(byte[] body) {
        try (var parser = JSON.tokenStreamFactory().createParser(body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) throw new IllegalArgumentException();
            String name;
            while ((name = parser.nextName()) != null) {
                parser.nextToken();
                if ("usage".equals(name)) return OpenAiChatJson.reported(JSON.readTree(parser));
                parser.skipChildren();
            }
            return null;
        }
    }

    private static void publish(List<Consumer<Event>> listeners, Event event) {
        for (var listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException ignored) {
                // Failure in one sink must not affect the response or other sinks.
            }
        }
    }

    static byte[] encode(List<Event> events, boolean gzip) throws IOException {
        var bytes = new ByteArrayOutputStream();
        for (var event : events) {
            var line = JSON.createObjectNode();
            line.put("schema_version", "1.0");
            line.put("occurred_at", Instant.ofEpochMilli(event.occurredMillis()).toString());
            line.put("event_type", event.type());
            event.writeFields(line);
            bytes.writeBytes(JSON.writeValueAsBytes(line));
            bytes.write('\n');
        }
        return gzip ? LlmUsageExportWorker.gzip(bytes.toByteArray()) : bytes.toByteArray();
    }
}
