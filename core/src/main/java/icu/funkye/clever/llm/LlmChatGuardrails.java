package icu.funkye.clever.llm;

import icu.funkye.clever.llm.LlmUsageStore.GuardedStreamOutcome;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.GatewayStreamSink;
import icu.funkye.clever.routing.RequestAbortSignal;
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

/** Local and optional external inspection of normalized OpenAI Chat text. */
public final class LlmChatGuardrails {
    private static final int MAX_RULES = 32;
    private static final int MAX_LITERAL_LENGTH = 256;
    private static final int MAX_HELD_BYTES = 1024 * 1024;
    private static final int MAX_HELD_FRAMES = 4096;
    private static final String MASK = "[REDACTED]";
    private static final byte[] DATA = "data: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final String AUDIO_TRANSCRIPT = "audio.transcript";
    private static final List<String> OUTPUT_FIELDS =
            List.of("content", "refusal", "reasoning_content", AUDIO_TRANSCRIPT);
    private static final System.Logger LOGGER = System.getLogger(LlmChatGuardrails.class.getName());
    private static final Consumer<Event> LOG_EVENTS = event -> LOGGER.log(
            System.Logger.Level.INFO,
            "LLM chat guardrail direction={0} mode={1} outcome={2}",
            event.direction(),
            event.mode(),
            event.outcome());
    private static final LlmExternalChatInspector.BeforeDispatch NO_CHECK = () -> {};
    private final Consumer<Event> events;
    private final LlmExternalChatInspector inspector;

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

    /** Input window for the local rule set; external inspectors have their own policy. */
    public enum InputMessages {
        ALL,
        LATEST_TURN
    }

    public enum Outcome {
        BLOCK,
        REDACT,
        ERROR
    }

    public record Event(Direction direction, Mode mode, Outcome outcome) {}

    public record Rule(Direction direction, Action action, String literal, InputMessages inputMessages) {
        public Rule(Direction direction, Action action, String literal) {
            this(direction, action, literal, null);
        }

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

    public record Policy(Mode mode, List<Rule> rules, InputMessages inputMessages) {
        public Policy(Mode mode, List<Rule> rules) {
            this(mode, rules, InputMessages.ALL);
        }

        public Policy {
            Objects.requireNonNull(mode);
            Objects.requireNonNull(inputMessages);
            if (rules == null || rules.isEmpty() || rules.size() > MAX_RULES)
                throw new IllegalArgumentException("Expected one to 32 Chat guardrail rules.");
            rules = List.copyOf(rules);
        }

        public static Policy parse(JsonNode input) {
            if (input == null
                    || !input.isObject()
                    || !Set.of("mode", "rules", "input_messages").containsAll(input.propertyNames())
                    || !input.has("mode")
                    || !input.has("rules")) throw invalidPolicy();
            Mode mode = readEnum(input.get("mode"), Mode.values());
            InputMessages inputMessages = input.has("input_messages")
                    ? readEnum(input.get("input_messages"), InputMessages.values())
                    : InputMessages.ALL;
            var definitions = input.get("rules");
            if (!definitions.isArray() || definitions.isEmpty() || definitions.size() > MAX_RULES)
                throw invalidPolicy();
            var rules = new ArrayList<Rule>(definitions.size());
            for (var rule : definitions) {
                if (!rule.isObject()
                        || !Set.of("direction", "action", "literal", "input_messages")
                                .containsAll(rule.propertyNames())
                        || !rule.has("direction")
                        || !rule.has("action")
                        || !rule.has("literal")
                        || !rule.get("literal").isString()) throw invalidPolicy();
                rules.add(new Rule(
                        readEnum(rule.get("direction"), Direction.values()),
                        readEnum(rule.get("action"), Action.values()),
                        rule.get("literal").stringValue(),
                        rule.has("input_messages")
                                ? readEnum(rule.get("input_messages"), InputMessages.values())
                                : null));
            }
            return new Policy(mode, rules, inputMessages);
        }

        public ObjectNode toJson() {
            var result = OpenAiChatJson.JSON.createObjectNode().put("mode", wire(mode));
            if (inputMessages != InputMessages.ALL) result.put("input_messages", wire(inputMessages));
            var output = result.putArray("rules");
            for (var rule : rules) {
                var item = output.addObject()
                        .put("direction", wire(rule.direction()))
                        .put("action", wire(rule.action()))
                        .put("literal", rule.literal());
                if (rule.inputMessages() != null) item.put("input_messages", wire(rule.inputMessages()));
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
        this(null, LOG_EVENTS);
    }

    public LlmChatGuardrails(Consumer<Event> events) {
        this(null, events);
    }

    public LlmChatGuardrails(LlmExternalChatInspector inspector) {
        this(inspector, LOG_EVENTS);
    }

    public LlmChatGuardrails(LlmExternalChatInspector inspector, Consumer<Event> events) {
        this.inspector = inspector;
        this.events = Objects.requireNonNull(events);
    }

    /** Checks the validated request. Returns true for a match or an inspection error. */
    public boolean inspectInput(Policy policy, ObjectNode body) {
        if (policy == null) return false;
        var rules = policy.forDirection(Direction.INPUT);
        if (rules.isEmpty()) return false;
        var allRules = rules.stream()
                .filter(rule -> (rule.inputMessages() == null ? policy.inputMessages() : rule.inputMessages())
                        == InputMessages.ALL)
                .toList();
        boolean hasLatest = allRules.size() != rules.size();
        var evaluation = new Evaluation(policy.mode(), allRules);
        var latestEvaluation = hasLatest ? new Evaluation(policy.mode(), rules) : evaluation;
        try {
            var messages = body.path("messages");
            if (!messages.isArray() || messages.isEmpty()) throw new InspectionException();
            int start = 0;
            if (hasLatest) {
                int lastNonInstruction = -1;
                for (int i = 0; i < messages.size(); i++) {
                    if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
                    if (!instruction(message)) lastNonInstruction = i;
                }
                for (int i = lastNonInstruction - 1; i >= 0; i--) {
                    if (OpenAiChatJson.textEquals(messages.get(i).path("role"), "assistant")) {
                        start = i + 1;
                        break;
                    }
                }
            }
            for (int i = 0; i < messages.size(); i++) {
                if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
                var selected = hasLatest && i >= start && !instruction(message) ? latestEvaluation : evaluation;
                if (selected.rules.isEmpty()) continue;
                selected.inspect(messageContent(message), false);
                selected.inspect(Fragments.single(message, "reasoning_content"), false);
            }
        } catch (InspectionException e) {
            return inspectionError(Direction.INPUT, policy.mode());
        }
        evaluation.blocked |= latestEvaluation.blocked;
        evaluation.redacted |= latestEvaluation.redacted;
        return verdict(Direction.INPUT, policy.mode(), evaluation);
    }

    public boolean inspectInput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            ObjectNode body,
            long deadline,
            RequestAbortSignal abort) {
        return inspectInput(policy, config, credential, body, deadline, abort, NO_CHECK);
    }

    public boolean inspectInput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            ObjectNode body,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {
        boolean localMatch = inspectInput(policy, body);
        if (config == null || !config.applies(Direction.INPUT)) return localMatch;
        var external = new ExternalInspection(config, credential, deadline, abort, check);
        try {
            var fields = new ArrayList<InspectedField>();
            var messages = body.path("messages");
            if (!messages.isArray() || messages.isEmpty()) throw new InspectionException();
            for (var item : messages) {
                if (!(item instanceof ObjectNode message)) throw new InspectionException();
                addField(fields, messageContent(message), false);
                addField(fields, Fragments.single(message, "reasoning_content"), false);
            }
            var match = inspectExternal(Direction.INPUT, external, fields);
            return localMatch || match != Match.NONE;
        } catch (InspectionException e) {
            return inspectionError(Direction.INPUT, config.mode());
        }
    }

    private static boolean instruction(ObjectNode message) {
        return OpenAiChatJson.textEquals(message.path("role"), "system")
                || OpenAiChatJson.textEquals(message.path("role"), "developer");
    }

    private static Fragments messageContent(ObjectNode message) {
        var content = message.path("content");
        if (!content.isArray()) return Fragments.single(message, "content");
        var text = new Fragments();
        for (var part : content) {
            if (OpenAiChatJson.textEquals(part.path("type"), "text")) {
                if (!(part instanceof ObjectNode object)) throw new InspectionException();
                text.add(object, "text");
            }
        }
        return text;
    }

    public Output inspectOutput(Policy policy, GatewayResponse response) {
        return inspectOutput(policy, response, false);
    }

    public Output inspectOutput(Policy policy, GatewayResponse response, boolean structuredOutput) {
        return inspectOutput(policy, null, response, structuredOutput);
    }

    public Output inspectOutput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            GatewayResponse response,
            boolean structuredOutput,
            long deadline,
            RequestAbortSignal abort) {
        return inspectOutput(policy, config, credential, response, structuredOutput, deadline, abort, NO_CHECK);
    }

    public Output inspectOutput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            GatewayResponse response,
            boolean structuredOutput,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {
        var external = config == null || !config.applies(Direction.OUTPUT)
                ? null
                : new ExternalInspection(config, credential, deadline, abort, check);
        return inspectOutput(policy, external, response, structuredOutput);
    }

    private Output inspectOutput(
            Policy policy, ExternalInspection external, GatewayResponse response, boolean structuredOutput) {
        if (response.status() != 200) return new Output(response, false);
        var rules = policy == null ? List.<Rule>of() : policy.forDirection(Direction.OUTPUT);
        if (rules.isEmpty() && external == null) return new Output(response, !response.streaming());
        var localMode = rules.isEmpty() ? Mode.MONITOR : policy.mode();
        var effectiveMode = localMode == Mode.ENFORCE
                        || external != null && external.config().mode() == Mode.ENFORCE
                ? Mode.ENFORCE
                : Mode.MONITOR;
        if (response.streaming()) {
            var explanation = effectiveMode == Mode.ENFORCE ? LlmRequestExplanation.observeGuardedStream() : null;
            return new Output(
                    GatewayResponse.stream(
                            response.status(),
                            response.headers(),
                            sink -> {
                                if (effectiveMode == Mode.ENFORCE) {
                                    enforceStream(
                                            response, sink, rules, localMode, external, structuredOutput, explanation);
                                } else {
                                    monitorStream(response, sink, rules, external);
                                }
                            },
                            response::abortStream),
                    false);
        }
        var body = OpenAiChatJson.object(response.body());
        try {
            if (body == null
                    || !OpenAiChatJson.textEquals(body.path("object"), "chat.completion")
                    || !body.path("choices").isArray()
                    || body.path("choices").size() != 1
                    || !(body.get("choices").get(0).get("message") instanceof ObjectNode message))
                throw new InspectionException();
            var fields = outputFields(message, structuredOutput);
            var local = inspectLocalOutput(localMode, rules, fields);
            if (local == Match.REDACTED && external != null) fields = outputFields(message, structuredOutput);
            var remote = inspectExternal(Direction.OUTPUT, external, fields);
            if (local != Match.REDACTED && remote != Match.REDACTED) {
                return new Output(response, local == Match.NONE && remote == Match.NONE);
            }
            var headers = new HashMap<>(response.headers());
            headers.keySet().removeIf("content-length"::equalsIgnoreCase);
            var encoded = OpenAiChatJson.JSON.writeValueAsBytes(body);
            return new Output(new GatewayResponse(response.status(), headers, encoded), false);
        } catch (InspectionException | JacksonException e) {
            inspectionError(Direction.OUTPUT, effectiveMode);
            return new Output(response, false);
        }
    }

    private Match inspectLocalOutput(Mode mode, List<Rule> rules, List<InspectedField> fields) {
        if (rules.isEmpty()) return Match.NONE;
        var evaluation = new Evaluation(mode, rules);
        for (var field : fields) evaluation.inspect(field.fragments(), field.structured());
        if (!verdict(Direction.OUTPUT, mode, evaluation)) return Match.NONE;
        return mode == Mode.ENFORCE ? Match.REDACTED : Match.OBSERVED;
    }

    private Match inspectExternal(Direction direction, ExternalInspection external, List<InspectedField> fields) {
        if (external == null || fields.isEmpty()) return Match.NONE;
        var config = external.config();
        List<BitSet> spans;
        var texts = new ArrayList<String>(fields.size());
        try {
            int remaining = LlmExternalChatInspector.MAX_TEXT_UNITS;
            for (var field : fields) {
                var text = field.fragments().text;
                if (text.length() > remaining) throw new LlmExternalChatInspector.Unavailable();
                remaining -= text.length();
                texts.add(text.toString());
            }
            spans = externalSpans(external, texts);
        } catch (LlmExternalChatInspector.Unavailable e) {
            inspectionError(direction, config.mode());
            return Match.OBSERVED;
        }
        boolean blocked = false;
        boolean redacted = false;
        for (int i = 0; i < spans.size(); i++) {
            if (spans.get(i).isEmpty()) continue;
            if (config.action() == Action.BLOCK
                    || config.mode() == Mode.ENFORCE && fields.get(i).structured()) {
                blocked = true;
                break;
            }
            redacted = true;
        }
        if (blocked) {
            emit(direction, config.mode(), Outcome.BLOCK);
            if (config.mode() == Mode.ENFORCE) throw blocked();
            return Match.OBSERVED;
        }
        if (!redacted) return Match.NONE;
        emit(direction, config.mode(), Outcome.REDACT);
        if (config.mode() == Mode.MONITOR) return Match.OBSERVED;
        for (int i = 0; i < spans.size(); i++) fields.get(i).fragments().mask(texts.get(i), spans.get(i));
        return Match.REDACTED;
    }

    private List<BitSet> externalSpans(ExternalInspection external, List<String> texts) {
        if (inspector == null) throw new LlmExternalChatInspector.Unavailable();
        return inspector.inspect(
                external.config(),
                external.credential(),
                texts,
                external.deadline(),
                external.abort(),
                external.check());
    }

    private static List<InspectedField> outputFields(ObjectNode owner, boolean structuredOutput) {
        var fields = new ArrayList<InspectedField>(OUTPUT_FIELDS.size());
        for (var field : OUTPUT_FIELDS) {
            var source = outputOwner(owner, field);
            if (source != null)
                addField(fields, Fragments.single(source, outputName(field)), nonRedactable(field, structuredOutput));
        }
        return fields;
    }

    private static ObjectNode outputOwner(ObjectNode owner, String field) {
        if (!AUDIO_TRANSCRIPT.equals(field)) return owner;
        var audio = owner.path("audio");
        if (OpenAiTools.absent(audio)) return null;
        if (!(audio instanceof ObjectNode object)) throw new InspectionException();
        return object;
    }

    private static String outputName(String field) {
        return AUDIO_TRANSCRIPT.equals(field) ? "transcript" : field;
    }

    private static boolean nonRedactable(String field, boolean structuredOutput) {
        // Redacting an audio transcript cannot remove the corresponding words from the audio bytes.
        return AUDIO_TRANSCRIPT.equals(field) || structuredOutput && "content".equals(field);
    }

    private static void addField(List<InspectedField> fields, Fragments fragments, boolean structured) {
        if (fragments.text.isEmpty()) return;
        if (fields.size() == LlmExternalChatInspector.MAX_TEXT_FIELDS) throw new InspectionException();
        fields.add(new InspectedField(fragments, structured));
    }

    private void enforceStream(
            GatewayResponse response,
            GatewayStreamSink sink,
            List<Rule> rules,
            Mode localMode,
            ExternalInspection external,
            boolean structuredOutput,
            LlmRequestExplanation explanation)
            throws Exception {
        var held = new HeldStream(sink);
        GuardedStreamOutput output;
        try {
            response.stream().produce(held);
            if (!sink.isOpen()) return;
            if (!held.done) throw new InspectionException();
            output = inspectHeldStream(held, rules, localMode, external, structuredOutput);
        } catch (InspectionException | IOException | JacksonException e) {
            response.abortStream();
            if (!sink.isOpen()) return;
            emit(Direction.OUTPUT, Mode.ENFORCE, Outcome.ERROR);
            output = new GuardedStreamOutput(
                    List.of(streamError(unavailable(Direction.OUTPUT))), GuardedStreamOutcome.UNAVAILABLE);
        }
        for (var frame : output.frames()) {
            if (!sink.isOpen()) return;
            sink.write(frame);
        }
        // The provider attempt can finish before inspection or downstream delivery.
        if (explanation != null) explanation.finishGuardedStream(output.outcome());
    }

    private record GuardedStreamOutput(List<byte[]> frames, GuardedStreamOutcome outcome) {}

    private GuardedStreamOutput inspectHeldStream(
            HeldStream held, List<Rule> rules, Mode localMode, ExternalInspection external, boolean structuredOutput) {
        try {
            var fields = held.fields(structuredOutput);
            var local = inspectLocalOutput(localMode, rules, fields);
            if (local == Match.REDACTED && external != null) {
                held.rebuildFields();
                fields = held.fields(structuredOutput);
            }
            var remote = inspectExternal(Direction.OUTPUT, external, fields);
            var frames = local == Match.REDACTED || remote == Match.REDACTED
                    ? held.encode()
                    : held.frames.stream().map(Frame::bytes).toList();
            return new GuardedStreamOutput(frames, GuardedStreamOutcome.COMPLETED);
        } catch (OpenAiApi.Failure failure) {
            var outcome = "guardrail_blocked".equals(failure.code)
                    ? GuardedStreamOutcome.BLOCKED
                    : GuardedStreamOutcome.UNAVAILABLE;
            return new GuardedStreamOutput(List.of(streamError(failure)), outcome);
        }
    }

    private void monitorStream(
            GatewayResponse response, GatewayStreamSink downstream, List<Rule> rules, ExternalInspection external)
            throws Exception {
        var seen = EnumSet.noneOf(Outcome.class);
        var tails = new HashMap<String, String>();
        int keep =
                rules.stream().mapToInt(rule -> rule.literal().length()).max().orElse(1) - 1;
        var capture = external == null ? null : new MonitoredText();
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
                            var source = outputOwner(frame.delta(), field);
                            var piece = source == null ? null : text(source, outputName(field));
                            if (piece == null || piece.isEmpty()) continue;
                            if (!rules.isEmpty()) monitorLiterals(rules, seen, tails, keep, field, piece);
                            if (capture != null && !capture.append(field, piece) && seen.add(Outcome.ERROR))
                                emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                        }
                        if (capture != null) capture.terminal |= frame.terminal();
                    }
                    if (capture != null && frame.done() && downstream.isOpen()) {
                        inspectMonitoredOutput(external, capture);
                    }
                } catch (InspectionException e) {
                    if (capture != null) capture.invalidate();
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

    private void monitorLiterals(
            List<Rule> rules, EnumSet<Outcome> seen, Map<String, String> tails, int keep, String field, String text) {
        String joined = tails.getOrDefault(field, "") + text;
        for (var rule : rules) {
            if (joined.contains(rule.literal())) {
                var outcome = rule.action() == Action.BLOCK ? Outcome.BLOCK : Outcome.REDACT;
                if (seen.add(outcome)) emit(Direction.OUTPUT, Mode.MONITOR, outcome);
            }
        }
        tails.put(field, joined.substring(Math.max(0, joined.length() - keep)));
    }

    private void inspectMonitoredOutput(ExternalInspection external, MonitoredText capture) {
        if (!capture.valid) return;
        if (!capture.terminal) throw new InspectionException();
        var texts = OUTPUT_FIELDS.stream()
                .map(capture.fields::get)
                .filter(Objects::nonNull)
                .map(StringBuilder::toString)
                .toList();
        if (texts.isEmpty()) return;
        try {
            if (externalSpans(external, texts).stream().anyMatch(mask -> !mask.isEmpty())) {
                emit(
                        Direction.OUTPUT,
                        Mode.MONITOR,
                        external.config().action() == Action.BLOCK ? Outcome.BLOCK : Outcome.REDACT);
            }
        } catch (LlmExternalChatInspector.Unavailable e) {
            inspectionError(Direction.OUTPUT, Mode.MONITOR);
        }
    }

    private enum Match {
        NONE,
        OBSERVED,
        REDACTED
    }

    private record InspectedField(Fragments fragments, boolean structured) {}

    private record ExternalInspection(
            LlmExternalChatInspector.Config config,
            String credential,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {}

    private static final class MonitoredText {
        private final Map<String, StringBuilder> fields = new HashMap<>();
        private int remaining = LlmExternalChatInspector.MAX_TEXT_UNITS;
        private boolean terminal;
        private boolean valid = true;

        private boolean append(String field, String text) {
            if (!valid) return true;
            if (text.length() > remaining || terminal) {
                invalidate();
                return false;
            }
            remaining -= text.length();
            fields.computeIfAbsent(field, ignored -> new StringBuilder()).append(text);
            return true;
        }

        private void invalidate() {
            valid = false;
            fields.clear();
        }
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
            if (frame.delta() != null) appendFields(frame.delta());
            frames.add(frame);
            bytes += chunk.length;
            terminal |= frame.terminal();
            done = frame.done();
        }

        @Override
        public boolean isOpen() {
            return downstream.isOpen();
        }

        List<InspectedField> fields(boolean structuredOutput) {
            var result = new ArrayList<InspectedField>(OUTPUT_FIELDS.size());
            for (var field : OUTPUT_FIELDS) {
                var fragments = fields.get(field);
                if (fragments != null) addField(result, fragments, nonRedactable(field, structuredOutput));
            }
            return result;
        }

        void rebuildFields() {
            fields.clear();
            for (var frame : frames) {
                if (frame.delta() != null) appendFields(frame.delta());
            }
        }

        private void appendFields(ObjectNode delta) {
            for (var field : OUTPUT_FIELDS) {
                var source = outputOwner(delta, field);
                if (source != null)
                    fields.computeIfAbsent(field, key -> new Fragments()).add(source, outputName(field));
            }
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
