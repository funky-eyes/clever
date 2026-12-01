package icu.funkye.clever.llm;

import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** Local literal inspection of normalized OpenAI Chat text. */
public final class LlmChatGuardrails {
    private static final int MAX_RULES = 32;
    private static final int MAX_LITERAL_LENGTH = 256;
    private static final int MAX_HELD_BYTES = 1024 * 1024;
    private static final int MAX_HELD_FRAMES = 4096;
    private static final String MASK = "[REDACTED]";
    private static final byte[] DATA = "data: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final List<String> OUTPUT_FIELDS = List.of("content", "refusal", "reasoning_content");
    private static final System.Logger LOGGER = System.getLogger(LlmChatGuardrails.class.getName());
    private final Consumer<Event> events;

    public enum Direction {
        INPUT,
        OUTPUT,
        BOTH
    }

    public enum Mode {
        MONITOR,
        ENFORCE
    }

    public enum Action {
        BLOCK,
        REDACT
    }

    public enum Outcome {
        BLOCK,
        REDACT,
        ERROR
    }

    public record Event(Direction direction, Mode mode, Outcome outcome) {}

    public record Rule(Direction direction, Action action, String literal) {
        public Rule {
            Objects.requireNonNull(direction);
            Objects.requireNonNull(action);
            if (literal == null
                    || literal.isBlank()
                    || literal.length() > MAX_LITERAL_LENGTH
                    || !StandardCharsets.UTF_8.newEncoder().canEncode(literal)) {
                throw new IllegalArgumentException("Invalid Chat guardrail literal.");
            }
        }
    }

    public record Policy(Mode mode, List<Rule> rules) {
        public Policy {
            Objects.requireNonNull(mode);
            if (rules == null || rules.isEmpty() || rules.size() > MAX_RULES)
                throw new IllegalArgumentException("Expected one to 32 Chat guardrail rules.");
            rules = List.copyOf(rules);
        }

        public static Policy parse(JsonNode input) {
            if (input == null || !input.isObject() || !input.propertyNames().equals(Set.of("mode", "rules")))
                throw invalidPolicy();
            Mode mode = readEnum(input.get("mode"), Mode.values());
            var definitions = input.get("rules");
            if (!definitions.isArray() || definitions.isEmpty() || definitions.size() > MAX_RULES)
                throw invalidPolicy();
            var rules = new ArrayList<Rule>(definitions.size());
            for (var rule : definitions) {
                if (!rule.isObject()
                        || !rule.propertyNames().equals(Set.of("direction", "action", "literal"))
                        || !rule.get("literal").isString()) throw invalidPolicy();
                rules.add(new Rule(
                        readEnum(rule.get("direction"), Direction.values()),
                        readEnum(rule.get("action"), Action.values()),
                        rule.get("literal").stringValue()));
            }
            return new Policy(mode, rules);
        }

        public ObjectNode toJson() {
            var result = OpenAiChatJson.JSON.createObjectNode().put("mode", wire(mode));
            var output = result.putArray("rules");
            for (var rule : rules) {
                output.addObject()
                        .put("direction", wire(rule.direction()))
                        .put("action", wire(rule.action()))
                        .put("literal", rule.literal());
            }
            return result;
        }

        private List<Rule> forDirection(Direction direction) {
            return rules.stream()
                    .filter(rule -> rule.direction() == direction || rule.direction() == Direction.BOTH)
                    .toList();
        }
    }

    public record Output(GatewayResponse response, boolean reusable) {}

    public LlmChatGuardrails() {
        this(event -> LOGGER.log(
                System.Logger.Level.INFO,
                "LLM chat guardrail direction={0} mode={1} outcome={2}",
                event.direction(),
                event.mode(),
                event.outcome()));
    }

    public LlmChatGuardrails(Consumer<Event> events) {
        this.events = Objects.requireNonNull(events);
    }

    /** Checks the validated request. Returns true for a match or an inspection error. */
    public boolean inspectInput(Policy policy, ObjectNode body) {
        if (policy == null) return false;
        var rules = policy.forDirection(Direction.INPUT);
        if (rules.isEmpty()) return false;
        var evaluation = new Evaluation(policy.mode(), rules);
        try {
            var messages = body.path("messages");
            if (!messages.isArray() || messages.isEmpty()) throw new InspectionException();
            for (var item : messages) {
                if (!(item instanceof ObjectNode message)) throw new InspectionException();
                var content = message.path("content");
                var text = new Fragments();
                if (content.isArray()) {
                    for (var part : content) {
                        if (OpenAiChatJson.textEquals(part.path("type"), "text")) {
                            if (!(part instanceof ObjectNode object)) throw new InspectionException();
                            text.add(object, "text");
                        }
                    }
                } else {
                    text.add(message, "content");
                }
                evaluation.inspect(text, false);
                evaluation.inspect(Fragments.single(message, "reasoning_content"), false);
            }
        } catch (InspectionException e) {
            return inspectionError(Direction.INPUT, policy.mode());
        }
        return verdict(Direction.INPUT, policy.mode(), evaluation);
    }

    public Output inspectOutput(Policy policy, GatewayResponse response) {
        return inspectOutput(policy, response, false);
    }

    public Output inspectOutput(Policy policy, GatewayResponse response, boolean structuredOutput) {
        boolean bufferedSuccess = response.status() == 200 && !response.streaming();
        if (policy == null || response.status() != 200) return new Output(response, bufferedSuccess);
        var rules = policy.forDirection(Direction.OUTPUT);
        if (rules.isEmpty()) return new Output(response, bufferedSuccess);
        if (response.streaming()) {
            return new Output(
                    GatewayResponse.stream(
                            response.status(),
                            response.headers(),
                            sink -> {
                                if (policy.mode() == Mode.ENFORCE)
                                    enforceStream(response, sink, rules, structuredOutput);
                                else monitorStream(response, sink, rules);
                            },
                            response::abortStream),
                    false);
        }
        var body = OpenAiChatJson.object(response.body());
        var evaluation = new Evaluation(policy.mode(), rules);
        try {
            if (body == null
                    || !OpenAiChatJson.textEquals(body.path("object"), "chat.completion")
                    || !body.path("choices").isArray()
                    || body.path("choices").size() != 1
                    || !(body.get("choices").get(0).get("message") instanceof ObjectNode message))
                throw new InspectionException();
            for (var field : OUTPUT_FIELDS)
                evaluation.inspect(Fragments.single(message, field), structuredOutput && "content".equals(field));
        } catch (InspectionException e) {
            inspectionError(Direction.OUTPUT, policy.mode());
            return new Output(response, false);
        }
        boolean matched = verdict(Direction.OUTPUT, policy.mode(), evaluation);
        if (!matched || policy.mode() == Mode.MONITOR) return new Output(response, !matched);
        var headers = new HashMap<>(response.headers());
        headers.keySet().removeIf("content-length"::equalsIgnoreCase);
        try {
            var encoded = OpenAiChatJson.JSON.writeValueAsBytes(body);
            return new Output(new GatewayResponse(response.status(), headers, encoded), false);
        } catch (JacksonException e) {
            inspectionError(Direction.OUTPUT, policy.mode());
            return new Output(response, false);
        }
    }

    private void enforceStream(
            GatewayResponse response, GatewayStreamSink sink, List<Rule> rules, boolean structuredOutput)
            throws Exception {
        var held = new HeldStream(sink);
        var evaluation = new Evaluation(Mode.ENFORCE, rules);
        List<byte[]> ready;
        try {
            response.stream().produce(held);
            if (!sink.isOpen()) return;
            if (!held.done) throw new InspectionException();
            for (var field : OUTPUT_FIELDS) {
                var fragments = held.fields.get(field);
                if (fragments != null) evaluation.inspect(fragments, structuredOutput && "content".equals(field));
            }
            ready = evaluation.blocked
                    ? List.of(streamError(blocked()))
                    : evaluation.redacted
                            ? held.encode()
                            : held.frames.stream().map(Frame::bytes).toList();
        } catch (InspectionException | IOException | JacksonException e) {
            response.abortStream();
            if (sink.isOpen()) {
                emit(Direction.OUTPUT, Mode.ENFORCE, Outcome.ERROR);
                sink.write(streamError(unavailable(Direction.OUTPUT)));
            }
            return;
        }
        if (evaluation.blocked) emit(Direction.OUTPUT, Mode.ENFORCE, Outcome.BLOCK);
        else if (evaluation.redacted) emit(Direction.OUTPUT, Mode.ENFORCE, Outcome.REDACT);
        for (var frame : ready) {
            if (!sink.isOpen()) return;
            sink.write(frame);
        }
    }

    private void monitorStream(GatewayResponse response, GatewayStreamSink downstream, List<Rule> rules)
            throws Exception {
        var seen = EnumSet.noneOf(Outcome.class);
        var tails = new HashMap<String, String>();
        int keep =
                rules.stream().mapToInt(rule -> rule.literal().length()).max().orElseThrow() - 1;
        boolean[] done = {false};
        response.stream().produce(new GatewayStreamSink() {
            @Override
            public void write(byte[] chunk) throws Exception {
                try {
                    var frame = Frame.parse(chunk);
                    if (done[0] || frame.error()) throw new InspectionException();
                    done[0] = frame.done();
                    if (frame.delta() != null) {
                        for (var field : OUTPUT_FIELDS) {
                            var text = text(frame.delta(), field);
                            if (text == null || text.isEmpty()) continue;
                            String joined = tails.getOrDefault(field, "") + text;
                            for (var rule : rules) {
                                if (joined.contains(rule.literal())) {
                                    var outcome = rule.action() == Action.BLOCK ? Outcome.BLOCK : Outcome.REDACT;
                                    if (seen.add(outcome)) emit(Direction.OUTPUT, Mode.MONITOR, outcome);
                                }
                            }
                            tails.put(field, joined.substring(Math.max(0, joined.length() - keep)));
                        }
                    }
                } catch (InspectionException e) {
                    if (seen.add(Outcome.ERROR)) emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                }
                downstream.write(chunk);
            }

            @Override
            public boolean isOpen() {
                return downstream.isOpen();
            }
        });
        if (!done[0] && downstream.isOpen() && seen.add(Outcome.ERROR))
            emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
    }

    private boolean verdict(Direction direction, Mode mode, Evaluation evaluation) {
        if (evaluation.blocked) {
            emit(direction, mode, Outcome.BLOCK);
            if (mode == Mode.ENFORCE) throw blocked();
            return true;
        }
        if (evaluation.redacted) emit(direction, mode, Outcome.REDACT);
        return evaluation.redacted;
    }

    private boolean inspectionError(Direction direction, Mode mode) {
        emit(direction, mode, Outcome.ERROR);
        if (mode == Mode.ENFORCE) throw unavailable(direction);
        return true;
    }

    private void emit(Direction direction, Mode mode, Outcome outcome) {
        try {
            events.accept(new Event(direction, mode, outcome));
        } catch (RuntimeException e) {
            LOGGER.log(System.Logger.Level.WARNING, "Unable to record an LLM chat guardrail decision");
        }
    }

    private static OpenAiApi.Failure blocked() {
        return new OpenAiApi.Failure(
                422, "content_filter", "guardrail_blocked", null, "A Chat guardrail rejected this content.");
    }

    private static OpenAiApi.Failure unavailable(Direction direction) {
        return new OpenAiApi.Failure(
                direction == Direction.INPUT ? 503 : 502,
                "server_error",
                "guardrail_unavailable",
                null,
                "A Chat guardrail could not inspect this content.");
    }

    private static byte[] streamError(OpenAiApi.Failure failure) {
        var json = OpenAiChatJson.JSON.createObjectNode();
        json.putObject("error")
                .put("code", failure.code)
                .put("type", failure.type)
                .putNull("param")
                .put("message", failure.getMessage());
        return OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(json));
    }

    private static String text(ObjectNode owner, String field) {
        var value = owner.path(field);
        if (value.isMissingNode() || value.isNull()) return null;
        if (!value.isString()) throw new InspectionException();
        return value.stringValue();
    }

    private static String wire(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static <E extends Enum<E>> E readEnum(JsonNode value, E[] options) {
        if (value.isString()) for (var member : options) if (wire(member).equals(value.stringValue())) return member;
        throw invalidPolicy();
    }

    private static IllegalArgumentException invalidPolicy() {
        return new IllegalArgumentException("Invalid Chat guardrail policy.");
    }

    private static final class Evaluation {
        private final Mode mode;
        private final List<Rule> rules;
        private boolean blocked;
        private boolean redacted;

        private Evaluation(Mode mode, List<Rule> rules) {
            this.mode = mode;
            this.rules = rules;
        }

        private void inspect(Fragments fragments, boolean structured) {
            if (blocked || fragments.text.isEmpty()) return;
            String content = fragments.text.toString();
            BitSet masks = null;
            for (var rule : rules) {
                int match = content.indexOf(rule.literal());
                if (match < 0) continue;
                if (rule.action() == Action.BLOCK || mode == Mode.ENFORCE && structured) {
                    blocked = true;
                    return;
                }
                redacted = true;
                if (mode == Mode.MONITOR) continue;
                if (masks == null) masks = new BitSet(content.length());
                markMatches(content, rule.literal(), match, masks);
            }
            if (masks != null) fragments.mask(content, masks);
        }

        /** Keep matching linear even when a long literal overlaps itself at every offset. */
        private static void markMatches(String content, String literal, int first, BitSet masks) {
            int length = literal.length();
            int[] prefix = new int[length];
            for (int i = 1, matched = 0; i < length; i++) {
                char next = literal.charAt(i);
                while (matched > 0 && literal.charAt(matched) != next) matched = prefix[matched - 1];
                if (literal.charAt(matched) == next) matched++;
                prefix[i] = matched;
            }
            masks.set(first, first + length);
            for (int i = first + length, matched = prefix[length - 1]; i < content.length(); i++) {
                char next = content.charAt(i);
                while (matched > 0 && literal.charAt(matched) != next) matched = prefix[matched - 1];
                if (literal.charAt(matched) == next) matched++;
                if (matched == length) {
                    masks.set(i + 1 - length, i + 1);
                    matched = prefix[length - 1];
                }
            }
        }
    }

    private record Slot(ObjectNode owner, String field, int begin, int end) {}

    private static final class Fragments {
        private final StringBuilder text = new StringBuilder();
        private final List<Slot> slots = new ArrayList<>();

        static Fragments single(ObjectNode owner, String field) {
            var fragments = new Fragments();
            fragments.add(owner, field);
            return fragments;
        }

        void add(ObjectNode owner, String field) {
            String value = text(owner, field);
            if (value == null || value.isEmpty()) return;
            int begin = text.length();
            text.append(value);
            slots.add(new Slot(owner, field, begin, text.length()));
        }

        void mask(String original, BitSet masks) {
            int start = masks.nextSetBit(0);
            for (var slot : slots) {
                if (start < 0) return;
                if (start >= slot.end()) continue;
                var rewritten = new StringBuilder();
                int offset = slot.begin();
                while (start >= 0 && start < slot.end()) {
                    if (start >= offset) {
                        rewritten.append(original, offset, start).append(MASK);
                    }
                    int end = masks.nextClearBit(start);
                    offset = Math.min(end, slot.end());
                    if (end > slot.end()) break;
                    start = masks.nextSetBit(end);
                }
                rewritten.append(original, offset, slot.end());
                slot.owner().put(slot.field(), rewritten.toString());
            }
        }
    }

    private record Frame(
            byte[] bytes, ObjectNode json, ObjectNode delta, boolean terminal, boolean done, boolean error) {
        static Frame parse(byte[] bytes) {
            if (Arrays.equals(bytes, HEARTBEAT)) return new Frame(bytes, null, null, false, false, false);
            if (Arrays.equals(bytes, OpenAiStreamChunks.DONE)) return new Frame(bytes, null, null, false, true, false);
            if (bytes.length < DATA.length + 3
                    || Arrays.mismatch(DATA, 0, DATA.length, bytes, 0, DATA.length) >= 0
                    || bytes[bytes.length - 2] != '\n'
                    || bytes[bytes.length - 1] != '\n') throw new InspectionException();
            var json = OpenAiChatJson.object(Arrays.copyOfRange(bytes, DATA.length, bytes.length - 2));
            if (json == null) throw new InspectionException();
            if (json.has("error")) return new Frame(bytes, json, null, false, false, true);
            var choices = json.path("choices");
            if (!OpenAiChatJson.textEquals(json.path("object"), "chat.completion.chunk")
                    || !choices.isArray()
                    || choices.size() > 1) throw new InspectionException();
            if (choices.isEmpty()) return new Frame(bytes, json, null, false, false, false);
            var choice = choices.get(0);
            if (!OpenAiChatJson.whole(choice.path("index"))
                    || choice.get("index").longValue() != 0
                    || !(choice.get("delta") instanceof ObjectNode delta)) throw new InspectionException();
            var finish = choice.path("finish_reason");
            boolean terminal = finish.isString() && OpenAiChatJson.FINISH.contains(finish.stringValue());
            return new Frame(bytes, json, delta, terminal, false, false);
        }
    }

    private static final class HeldStream implements GatewayStreamSink {
        private final GatewayStreamSink downstream;
        private final List<Frame> frames = new ArrayList<>();
        private final Map<String, Fragments> fields = new HashMap<>();
        private int bytes;
        private boolean terminal;
        private boolean done;

        private HeldStream(GatewayStreamSink downstream) {
            this.downstream = downstream;
        }

        @Override
        public void write(byte[] chunk) {
            if (chunk.length > MAX_HELD_BYTES - bytes || frames.size() == MAX_HELD_FRAMES || done)
                throw new InspectionException();
            var frame = Frame.parse(chunk);
            if (frame.error() || frame.done() && !terminal || frame.delta() != null && terminal)
                throw new InspectionException();
            if (frame.delta() != null) {
                for (var field : OUTPUT_FIELDS)
                    fields.computeIfAbsent(field, key -> new Fragments()).add(frame.delta(), field);
            }
            frames.add(frame);
            bytes += chunk.length;
            terminal |= frame.terminal();
            done = frame.done();
        }

        @Override
        public boolean isOpen() {
            return downstream.isOpen();
        }

        List<byte[]> encode() {
            var result = new ArrayList<byte[]>(frames.size());
            int remaining = MAX_HELD_BYTES;
            for (var frame : frames) {
                var bytes = frame.delta() == null
                        ? frame.bytes()
                        : OpenAiStreamChunks.frame(OpenAiChatJson.JSON.writeValueAsBytes(frame.json()));
                if (bytes.length > remaining) throw new InspectionException();
                remaining -= bytes.length;
                result.add(bytes);
            }
            return result;
        }
    }

    private static final class InspectionException extends RuntimeException {
        private InspectionException() {
            super(null, null, false, false);
        }
    }
}
