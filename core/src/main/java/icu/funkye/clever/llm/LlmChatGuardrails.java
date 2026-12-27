package icu.funkye.clever.llm;

import com.google.re2j.Pattern;
import com.google.re2j.PatternSyntaxException;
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
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Local and optional external inspection of normalized OpenAI Chat text. */
public final class LlmChatGuardrails {
    private static final int MAX_RULES = 32;
    private static final int MAX_LITERAL_LENGTH = 256;
    private static final int MAX_REGEX_PROGRAM = 512;
    private static final int MAX_REGEX_WORK = 16_000_000;
    private static final java.util.regex.Pattern COUNTED_REPEAT =
            java.util.regex.Pattern.compile("\\{([0-9]{1,4})(?:,([0-9]{0,4}))?}");
    private static final int MAX_JOINED_TEXT = 1024 * 1024;
    private static final int MAX_HELD_BYTES = 1024 * 1024;
    private static final int MAX_HELD_FRAMES = 4096;
    private static final String MASK = "[REDACTED]";
    private static final byte[] DATA = "data: ".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.US_ASCII);
    private static final String AUDIO_TRANSCRIPT = "audio.transcript";
    private static final String TOOL_ARGUMENTS = "tool.arguments.";
    private static final int MAX_TOOL_CALLS = 128;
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
    private final LlmGuardrailBindings bindings;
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

    /** Built-in local matchers. Only their stable wire names enter stored policies. */
    public enum Pii {
        EMAIL("\\b[\\w.+%-]+@[\\w.-]+\\.[a-zA-Z]{2,}\\b"),
        CHINA_MOBILE("\\b1[3-9][0-9]{9}\\b"),
        CHINA_ID_CARD("\\b[0-9]{17}[0-9Xx]\\b"),
        BANK_CARD(
                "\\b(?:[0-9]{13,19}|(?:2[2-7]|[3-689][0-9])[0-9]{2}(?:(?:[ -][0-9]{4}){3}(?:[ -][0-9]{3})?|[ -][0-9]{6}[ -][0-9]{4,5}))\\b"),
        US_SSN("\\b[0-9]{3}-[0-9]{2}-[0-9]{4}\\b"),
        IP_ADDRESS(
                "\\b(?:(?:2[0-4][0-9]|25[0-5]|1[0-9]{2}|[1-9]?[0-9])\\.){3}(?:2[0-4][0-9]|25[0-5]|1[0-9]{2}|[1-9]?[0-9])\\b"),
        API_KEY(
                "\\b(?:sk-[\\w-]{20,}|AKIA[A-Z0-9]{16}|gh[oprsu]_[a-zA-Z0-9]{36}|github_pat_\\w{22,}|xox[abprs]-[A-Za-z0-9-]{10,}|AIza[\\w-]{35})\\b"),
        JWT("\\beyJ[\\w-]{8,}\\.[\\w-]{8,}\\.[\\w-]{8,}\\b"),
        PRIVATE_KEY("(?s)-----BEGIN [ A-Z]*PRIVATE KEY-----.*?-----END [ A-Z]*PRIVATE KEY-----");

        private static final int[] ID_WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
        private final Pattern pattern;

        Pii(String expression) {
            this.pattern = Pattern.compile(expression);
        }

        private boolean accepts(String text, int start, int end) {
            if (this == CHINA_ID_CARD) {
                int sum = 0;
                for (int i = 0; i < ID_WEIGHTS.length; i++) sum += ID_WEIGHTS[i] * (text.charAt(start + i) - '0');
                return "10X98765432".charAt(sum % 11) == Character.toUpperCase(text.charAt(end - 1));
            }
            if (this != BANK_CARD) return true;
            // A valid grouped 16-digit card followed by a separate three-digit number must still be masked.
            return luhn(text, start, end) || (end - start == 23 && luhn(text, start, end - 4));
        }

        private static boolean luhn(String text, int start, int end) {
            int sum = 0;
            boolean twice = false;
            for (int i = end - 1; i >= start; i--) {
                char c = text.charAt(i);
                if (c < '0') continue; // Matching permits only spaces and hyphens between groups.
                int value = c - '0';
                if (twice) {
                    value *= 2;
                    if (value > 9) value -= 9;
                }
                sum += value;
                twice = !twice;
            }
            return sum % 10 == 0;
        }
    }

    public record Rule(
            Direction direction,
            Action action,
            String literal,
            InputMessages inputMessages,
            boolean caseSensitive,
            Pattern regex,
            boolean joinMessages,
            Pii pii,
            boolean firstCapture) {
        public Rule(
                Direction direction,
                Action action,
                String literal,
                InputMessages inputMessages,
                boolean caseSensitive,
                Pattern regex,
                boolean joinMessages) {
            this(direction, action, literal, inputMessages, caseSensitive, regex, joinMessages, null, false);
        }

        public Rule(
                Direction direction,
                Action action,
                String literal,
                InputMessages inputMessages,
                boolean caseSensitive,
                Pattern regex) {
            this(direction, action, literal, inputMessages, caseSensitive, regex, false);
        }

        public Rule(Direction direction, Action action, String literal) {
            this(direction, action, literal, null);
        }

        public Rule(Direction direction, Action action, String literal, InputMessages inputMessages) {
            this(direction, action, literal, inputMessages, true, null);
        }

        public Rule {
            Objects.requireNonNull(direction);
            Objects.requireNonNull(action);
            if (pii != null) {
                if (regex != null && regex != pii.pattern) throw invalidPolicy();
                regex = pii.pattern;
            }
            if (firstCapture
                    && (pii != null || regex == null || regex.matcher("").groupCount() == 0)) throw invalidPolicy();
            if (joinMessages && (regex != null || direction == Direction.OUTPUT)) throw invalidPolicy();
            if (regex == null) {
                validatePatternText(literal);
            } else {
                validatePatternText(regex.pattern());
                if (literal != null || !caseSensitive || regex.flags() != 0 || regex.programSize() > MAX_REGEX_PROGRAM)
                    throw invalidPolicy();
            }
        }

        private static Rule parse(JsonNode rule) {
            if (!rule.isObject()
                    || !Set.of(
                                    "direction",
                                    "action",
                                    "literal",
                                    "input_messages",
                                    "case_sensitive",
                                    "regex",
                                    "pii",
                                    "capture_group",
                                    "join_messages")
                            .containsAll(rule.propertyNames())
                    || !rule.has("direction")
                    || !rule.has("action")
                    || (rule.has("literal") ? 1 : 0) + (rule.has("regex") ? 1 : 0) + (rule.has("pii") ? 1 : 0) != 1)
                throw invalidPolicy();
            var direction = readEnum(rule.get("direction"), Direction.values());
            var action = readEnum(rule.get("action"), Action.values());
            var window =
                    rule.has("input_messages") ? readEnum(rule.get("input_messages"), InputMessages.values()) : null;
            var capture = rule.get("capture_group");
            if (capture != null
                    && (!rule.has("regex")
                            || !capture.isIntegralNumber()
                            || !capture.canConvertToInt()
                            || capture.intValue() != 1)) throw invalidPolicy();
            if (!rule.has("literal")) {
                if (rule.has("case_sensitive") || rule.has("join_messages")) throw invalidPolicy();
                Pii detector = rule.has("pii") ? readEnum(rule.get("pii"), Pii.values()) : null;
                return new Rule(
                        direction,
                        action,
                        null,
                        window,
                        true,
                        detector == null ? compileRegex(rule.path("regex").stringValue()) : null,
                        false,
                        detector,
                        capture != null);
            }
            var sensitivity = rule.path("case_sensitive");
            var join = rule.path("join_messages");
            if ((!sensitivity.isMissingNode() && !sensitivity.isBoolean())
                    || (!join.isMissingNode() && !join.isBoolean())) throw invalidPolicy();
            return new Rule(
                    direction,
                    action,
                    rule.path("literal").stringValue(),
                    window,
                    sensitivity.isMissingNode() || sensitivity.booleanValue(),
                    null,
                    join.asBoolean(false));
        }

        private ObjectNode toJson() {
            var item = OpenAiChatJson.JSON
                    .createObjectNode()
                    .put("direction", wire(direction))
                    .put("action", wire(action));
            if (regex == null) {
                item.put("literal", literal);
                if (!caseSensitive) item.put("case_sensitive", false);
                if (joinMessages) item.put("join_messages", true);
            } else if (pii != null) {
                item.put("pii", wire(pii));
            } else {
                item.put("regex", regex.pattern());
                if (firstCapture) item.put("capture_group", 1);
            }
            if (inputMessages != null) item.put("input_messages", wire(inputMessages));
            return item;
        }
    }

    private static void validatePatternText(String value) {
        if (value == null
                || value.isBlank()
                || value.length() > MAX_LITERAL_LENGTH
                || !StandardCharsets.UTF_8.newEncoder().canEncode(value)) throw invalidPolicy();
    }

    private static Pattern compileRegex(String expression) {
        validatePatternText(expression);
        // Bound expansion before compilation. Counting even escaped repetitions keeps the check conservative.
        var repetitions = COUNTED_REPEAT.matcher(expression);
        int expansion = 1;
        while (repetitions.find()) {
            String upper = repetitions.group(2);
            String count = upper == null || upper.isEmpty() ? repetitions.group(1) : upper;
            expansion *= Math.max(1, Integer.parseInt(count));
            if (expansion > 128) throw invalidPolicy();
        }
        try {
            return Pattern.compile(expression);
        } catch (PatternSyntaxException failure) {
            throw invalidPolicy();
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
            for (var rule : definitions) rules.add(Rule.parse(rule));
            return new Policy(mode, rules, inputMessages);
        }

        public ObjectNode toJson() {
            var result = OpenAiChatJson.JSON.createObjectNode().put("mode", wire(mode));
            if (inputMessages != InputMessages.ALL) result.put("input_messages", wire(inputMessages));
            var output = result.putArray("rules");
            for (var rule : rules) output.add(rule.toJson());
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

    public LlmChatGuardrails(LlmExternalChatInspector inspector, LlmGuardrailBindings bindings) {
        this(inspector, LOG_EVENTS, bindings);
    }

    public LlmChatGuardrails(LlmExternalChatInspector inspector, Consumer<Event> events) {
        this(inspector, events, LlmGuardrailBindings.EMPTY);
    }

    LlmChatGuardrails(LlmExternalChatInspector inspector, Consumer<Event> events, LlmGuardrailBindings bindings) {
        this.inspector = inspector;
        this.events = Objects.requireNonNull(events);
        this.bindings = Objects.requireNonNull(bindings);
    }

    Scope scope(LlmCallerAccess.Caller caller, LlmRegistry.Route route, LlmSemanticProbe probe) {
        return modelScope(LlmGuardrailBindings.Surface.CHAT, caller, route, probe);
    }

    Scope modelScope(
            LlmGuardrailBindings.Surface surface,
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            LlmSemanticProbe probe) {
        if (bindings == LlmGuardrailBindings.EMPTY) return Scope.EMPTY;
        var definitions = bindings.resolve(
                surface,
                LlmGuardrailBindings.Context.model(
                        route.modelId(),
                        LlmCallerAccess.singleTeam(caller.teams()),
                        caller.credentialId(),
                        route.routingTags().primary()));
        return definitions.isEmpty() ? Scope.EMPTY : new Scope(definitions, caller, probe, route.alias());
    }

    Scope passthroughScope(LlmCallerAccess.Caller caller, LlmRegistry.Route route) {
        if (bindings == LlmGuardrailBindings.EMPTY) return Scope.EMPTY;
        var definitions = bindings.resolve(
                LlmGuardrailBindings.Surface.PASSTHROUGH,
                new LlmGuardrailBindings.Context(
                        route.modelId(),
                        LlmCallerAccess.singleTeam(caller.teams()),
                        caller.credentialId(),
                        route.routingTags().primary(),
                        null,
                        null,
                        route.modelId()));
        return definitions.isEmpty() ? Scope.EMPTY : new Scope(definitions, caller, null);
    }

    record Scope(
            List<LlmGuardrailBindings.Definition> definitions,
            LlmCallerAccess.Caller caller,
            LlmSemanticProbe probe,
            String requestedModel) {
        Scope(
                List<LlmGuardrailBindings.Definition> definitions,
                LlmCallerAccess.Caller caller,
                LlmSemanticProbe probe) {
            this(definitions, caller, probe, null);
        }

        Scope withModel(LlmExternalChatInspector.Config config, String alias) {
            return config != null && config.service() instanceof LlmScreeningService.Custom hook && hook.includeModel()
                    ? new Scope(definitions, caller, probe, alias)
                    : this;
        }

        static final Scope EMPTY = new Scope(List.of(), null, null);

        boolean active() {
            return !definitions.isEmpty();
        }

        boolean enforcesOutput() {
            return applies(Direction.OUTPUT, Mode.ENFORCE);
        }

        boolean applies(Direction direction, Mode mode) {
            return definitions.stream()
                    .anyMatch(definition -> definition.local() != null
                            ? definition.local().mode() == mode
                                    && !definition
                                            .local()
                                            .forDirection(direction)
                                            .isEmpty()
                            : definition.external() != null
                                    ? definition.external().config().mode() == mode
                                            && definition.external().config().applies(direction)
                                    : definition.semantic().mode() == mode
                                            && definition.semantic().applies(direction));
        }

        boolean applies(Direction direction) {
            return applies(direction, Mode.ENFORCE) || applies(direction, Mode.MONITOR);
        }

        List<Policy> localPolicies(Policy alias, Mode mode) {
            var policies = new ArrayList<Policy>();
            if (alias != null && alias.mode() == mode) policies.add(alias);
            for (var definition : definitions) {
                var local = definition.local();
                if (local != null && local.mode() == mode) policies.add(local);
            }
            return policies;
        }

        List<LlmSemanticGuardrail.Settings> semanticPolicies(Direction direction) {
            return definitions.stream()
                    .map(LlmGuardrailBindings.Definition::semantic)
                    .filter(Objects::nonNull)
                    .filter(semantic -> semantic.applies(direction))
                    .toList();
        }
    }

    /** Checks the validated request. Returns true for a match or an inspection error. */
    public boolean inspectInput(Policy policy, ObjectNode body) {
        return policy != null && inspectLocalInput(policy.mode(), List.of(policy), body);
    }

    private boolean inspectLocalInput(Mode mode, List<Policy> policies, ObjectNode body) {
        if (policies.isEmpty()) return false;
        var allRules = new ArrayList<Rule>();
        var rules = new ArrayList<Rule>();
        var joinedAll = new ArrayList<Rule>();
        var joinedLatest = new ArrayList<Rule>();
        for (var policy : policies) {
            for (var rule : policy.forDirection(Direction.INPUT)) {
                var window = rule.inputMessages() == null ? policy.inputMessages() : rule.inputMessages();
                rules.add(rule);
                if (window == InputMessages.ALL) allRules.add(rule);
                if (rule.joinMessages()) (window == InputMessages.ALL ? joinedAll : joinedLatest).add(rule);
            }
        }
        if (!joinedAll.isEmpty() || !joinedLatest.isEmpty()) {
            try {
                return inspectJoinedInput(mode, body, allRules, rules, joinedAll, joinedLatest);
            } catch (InspectionException invalid) {
                return inspectionError(Direction.INPUT, mode);
            }
        }
        if (rules.isEmpty()) return false;
        boolean hasLatest = allRules.size() != rules.size();
        var evaluation = new Evaluation(mode, allRules);
        var latestEvaluation = hasLatest ? new Evaluation(mode, rules) : evaluation;
        try {
            var messages = messages(body);
            int start = hasLatest ? latestTurn(messages) : 0;
            for (int i = 0; i < messages.size(); i++) {
                if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
                var selected = hasLatest && i >= start && !instruction(message) ? latestEvaluation : evaluation;
                if (selected.rules.isEmpty()) continue;
                selected.inspect(messageContent(message), false);
                selected.inspect(Fragments.single(message, "reasoning_content"), false);
                inputToolFields(message, (name, arguments) -> {
                    selected.inspect(name, true);
                    selected.inspectArguments(arguments);
                });
                if (selected.blocked) return verdict(Direction.INPUT, mode, selected);
            }
        } catch (InspectionException e) {
            return inspectionError(Direction.INPUT, mode);
        }
        evaluation.redacted |= latestEvaluation.redacted;
        return verdict(Direction.INPUT, mode, evaluation);
    }

    private boolean inspectJoinedInput(
            Mode mode,
            ObjectNode body,
            List<Rule> all,
            List<Rule> current,
            List<Rule> joinedAll,
            List<Rule> joinedLatest) {
        var messages = messages(body);
        int latest = latestTurn(messages);
        var previous = new Evaluation(mode, all);
        var now = new Evaluation(mode, current);
        var whole = new Evaluation(mode, joinedAll);
        var turn = new Evaluation(mode, joinedLatest);
        var fields = new ArrayList<PendingMask>();
        var wholeText = new JoinedInput();
        var turnText = new JoinedInput();
        // The fields joined rules see, kept so that they can be joined once more with arguments resolved.
        var wholeFields = new ArrayList<PendingMask>();
        var turnFields = new ArrayList<PendingMask>();
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
            boolean inTurn = i >= latest && !instruction(message);
            var evaluation = inTurn ? now : previous;
            var content = new PendingMask(messageContent(message), evaluation);
            var reasoning = new PendingMask(Fragments.single(message, "reasoning_content"), evaluation);
            if (evaluation.blocked) return verdict(Direction.INPUT, mode, evaluation);
            fields.add(content);
            fields.add(reasoning);
            if (!joinedAll.isEmpty()) {
                wholeText.add(content);
                wholeFields.add(content);
            }
            if (inTurn && !joinedLatest.isEmpty()) {
                turnText.add(content);
                turnFields.add(content);
            }
            inputToolFields(message, (name, arguments) -> {
                var nameField = new PendingMask(name, evaluation, true, false);
                var argumentsField = new PendingMask(arguments, evaluation, true, true);
                for (var field : List.of(nameField, argumentsField)) {
                    fields.add(field);
                    if (!joinedAll.isEmpty()) {
                        wholeText.add(field);
                        wholeFields.add(field);
                    }
                    if (inTurn && !joinedLatest.isEmpty()) {
                        turnText.add(field);
                        turnFields.add(field);
                    }
                }
            });
            if (evaluation.blocked) return verdict(Direction.INPUT, mode, evaluation);
        }
        wholeText.inspect(whole);
        if (whole.blocked) return verdict(Direction.INPUT, mode, whole);
        turnText.inspect(turn);
        if (turn.blocked) return verdict(Direction.INPUT, mode, turn);
        inspectResolvedJoined(wholeFields, whole);
        if (whole.blocked) return verdict(Direction.INPUT, mode, whole);
        inspectResolvedJoined(turnFields, turn);
        if (turn.blocked) return verdict(Direction.INPUT, mode, turn);
        if (mode == Mode.ENFORCE) fields.forEach(PendingMask::apply);
        previous.redacted |= now.redacted || whole.redacted || turn.redacted;
        return verdict(Direction.INPUT, mode, previous);
    }

    /**
     * Joins the same fields as {@link JoinedInput}, with each tool call's arguments replaced by the text with its
     * JSON string escapes resolved, and matches the joined rules on it. A joined rule can therefore find a word
     * that only exists once those escapes are resolved, including one formed across fields. Only a match inside
     * resolved arguments matters here: the fields as they stand were already matched and masked, and a match
     * inside arguments refuses the request because arguments are never rewritten.
     */
    private static void inspectResolvedJoined(List<PendingMask> fields, Evaluation evaluation) {
        if (evaluation.blocked || fields.stream().noneMatch(PendingMask::resolved)) return;
        var text = new StringBuilder();
        var ranges = new ArrayList<int[]>();
        for (var field : fields) {
            String value = field.resolvedText();
            if (value.isEmpty()) continue;
            int delimiter = text.isEmpty() ? 0 : 1;
            if (value.length() > MAX_JOINED_TEXT - text.length() - delimiter) throw new InspectionException();
            if (delimiter != 0) text.append('\n');
            ranges.add(new int[] {text.length(), text.length() + value.length(), field.resolved() ? 1 : 0});
            text.append(value);
        }
        var matches = evaluation.inspect(text.toString(), false);
        if (matches == null) return;
        for (var range : ranges) {
            if (range[2] == 1 && matches.nextSetBit(range[0]) >= 0 && matches.nextSetBit(range[0]) < range[1]) {
                evaluation.blocked = true;
                return;
            }
        }
    }

    private static final class PendingMask {
        private final Fragments fragments;
        private final String original;
        private final boolean structured;
        private final BitSet mask = new BitSet();
        /** For arguments whose escapes change the text: the arguments with the escapes resolved, else null. */
        private final String resolved;

        private PendingMask(Fragments fragments, Evaluation evaluation) {
            this(fragments, evaluation, false, false);
        }

        private PendingMask(Fragments fragments, Evaluation evaluation, boolean structured, boolean arguments) {
            this.fragments = fragments;
            this.structured = structured;
            original = fragments.text.toString();
            resolved = arguments ? decodedJsonString(original) : original;
            var matches = evaluation.inspect(original, structured);
            if (matches != null) mask.or(matches);
            // Tool arguments are a JSON document carried as one string, so a word in them can hide behind JSON
            // string escapes. The resolved text is only used to refuse the request: its positions are never
            // written back, because arguments are structured and must stay as they are.
            if (resolved != original && !evaluation.blocked) evaluation.inspect(resolved, true);
        }

        boolean resolved() {
            return resolved != original;
        }

        /** The arguments with their escapes resolved; the field as it stands for any other field. */
        String resolvedText() {
            return resolved;
        }

        void apply() {
            if (!mask.isEmpty()) fragments.mask(original, mask);
        }
    }

    private record JoinedMessage(int start, PendingMask field) {}

    private static final class JoinedInput {
        private final StringBuilder text = new StringBuilder();
        private final List<JoinedMessage> messages = new ArrayList<>();

        void add(PendingMask field) {
            if (field.original.isEmpty()) return;
            int delimiter = text.isEmpty() ? 0 : 1;
            if (field.original.length() > MAX_JOINED_TEXT - text.length() - delimiter) throw new InspectionException();
            if (delimiter != 0) text.append('\n');
            messages.add(new JoinedMessage(text.length(), field));
            text.append(field.original);
        }

        void inspect(Evaluation evaluation) {
            var matches = evaluation.inspect(text.toString(), false);
            if (matches == null || matches.isEmpty()) return;
            for (var message : messages) {
                var field = message.field();
                int first = matches.nextSetBit(message.start());
                if (field.structured && first >= 0 && first < message.start() + field.original.length()) {
                    evaluation.blocked = true;
                    return;
                }
                field.mask.or(matches.get(message.start(), message.start() + field.original.length()));
            }
        }
    }

    private static JsonNode messages(ObjectNode body) {
        var messages = body.path("messages");
        if (!messages.isArray() || messages.isEmpty()) throw new InspectionException();
        return messages;
    }

    private static int latestTurn(JsonNode messages) {
        int lastNonInstruction = -1;
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
            if (!instruction(message)) lastNonInstruction = i;
        }
        for (int i = lastNonInstruction - 1; i >= 0; i--) {
            if (OpenAiChatJson.textEquals(messages.get(i).path("role"), "assistant")) return i + 1;
        }
        return 0;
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
        return inspectInput(policy, config, credential, body, deadline, abort, check, Scope.EMPTY);
    }

    boolean inspectInput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            ObjectNode body,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check,
            Scope scope) {
        boolean localMatch = inspectInputPolicies(policy, body, deadline, abort, check, scope);
        if (config == null || !config.applies(Direction.INPUT)) return localMatch;
        var external = new ExternalInspection(config, credential, deadline, abort, check, scope.requestedModel());
        try {
            var fields = new ArrayList<InspectedField>();
            var messages = messages(body);
            boolean latest = config.inputMessages() == InputMessages.LATEST_TURN;
            int first = latest ? latestTurn(messages) : 0;
            for (int i = first; i < messages.size(); i++) {
                if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
                if (latest && instruction(message)) continue;
                if (config.service() instanceof LlmScreeningService.Azure azure
                        && azure.moderation() != null
                        && azure.moderation().textSource().equals("concatenate_user_content")
                        && !OpenAiChatJson.textEquals(message.path("role"), "user")) continue;
                addField(fields, messageContent(message), false, false);
                addField(fields, Fragments.single(message, "reasoning_content"), false, false);
                // Only the arguments are decoded, and only in the text handed to the inspector. A structured
                // field that matches is refused in enforce mode and never rewritten in either mode.
                inputToolFields(message, (name, arguments) -> {
                    addField(fields, name, true, false);
                    addField(fields, arguments, true, true);
                });
            }
            var match = inspectExternal(Direction.INPUT, external, fields);
            if (match == Match.REWRITTEN) inspectInputPolicies(policy, body, deadline, abort, check, scope);
            return localMatch || match != Match.NONE;
        } catch (InspectionException e) {
            return inspectionError(Direction.INPUT, config.mode());
        }
    }

    private boolean inspectInputPolicies(
            Policy policy,
            ObjectNode body,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check,
            Scope scope) {
        boolean localMatch;
        if (scope.active()) {
            localMatch = inspectLocalInput(Mode.MONITOR, scope.localPolicies(policy, Mode.MONITOR), body);
            localMatch |= inspectLocalInput(Mode.ENFORCE, scope.localPolicies(policy, Mode.ENFORCE), body);
            var sem = new SemanticInspection(scope, scope.semanticPolicies(Direction.INPUT), deadline, abort, check);
            localMatch |= inspectSemantic(Direction.INPUT, sem, settings -> inputTexts(body, settings.inputMessages()));
        } else {
            localMatch = inspectInput(policy, body);
        }
        return localMatch;
    }

    static List<String> inputTexts(ObjectNode body, InputMessages window) {
        var messages = messages(body);
        boolean latest = window == InputMessages.LATEST_TURN;
        int first = latest ? latestTurn(messages) : 0;
        var texts = new ArrayList<String>();
        int remaining = LlmSemanticGuardrail.MAX_TEXT_UNITS;
        for (int i = first; i < messages.size(); i++) {
            if (!(messages.get(i) instanceof ObjectNode message)) throw new InspectionException();
            if (latest && instruction(message)) continue;
            // Tool arguments are handed over with their JSON string escapes resolved; everything else as it
            // stands. The resolved text is never longer than the arguments as they stand, so nothing is added
            // to what may be sent.
            var fields = new ArrayList<String>();
            fields.add(messageContent(message).text.toString());
            fields.add(Fragments.single(message, "reasoning_content").text.toString());
            inputToolFields(message, (name, arguments) -> {
                fields.add(name.text.toString());
                fields.add(decodedJsonString(arguments.text.toString()));
            });
            for (String text : fields) {
                if (text.isEmpty()) continue;
                if (text.length() > remaining || texts.size() == LlmSemanticGuardrail.MAX_TEXTS)
                    throw new InspectionException();
                remaining -= text.length();
                if (!text.isBlank()) texts.add(text);
            }
        }
        return texts;
    }

    private static boolean instruction(ObjectNode message) {
        return OpenAiChatJson.textEquals(message.path("role"), "system")
                || OpenAiChatJson.textEquals(message.path("role"), "developer");
    }

    /** Tool IDs are correlation tokens, not user text, and must remain unchanged. */
    private static void inputToolFields(
            ObjectNode message, java.util.function.BiConsumer<Fragments, Fragments> consumer) {
        toolArguments(
                message,
                false,
                (key, function) ->
                        consumer.accept(Fragments.single(function, "name"), Fragments.single(function, "arguments")));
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
        return inspectOutput(policy, null, null, response, structuredOutput, 0, RequestAbortSignal.NONE, NO_CHECK);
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
        return inspectOutput(
                policy, config, credential, response, structuredOutput, deadline, abort, check, Scope.EMPTY);
    }

    Output inspectOutput(
            Policy policy,
            LlmExternalChatInspector.Config config,
            String credential,
            GatewayResponse response,
            boolean structuredOutput,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check,
            Scope scope) {
        var external = config == null || !config.applies(Direction.OUTPUT)
                ? null
                : new ExternalInspection(config, credential, deadline, abort, check, scope.requestedModel());
        if (response.status() != 200) return new Output(response, false);
        if (policy == null && external == null && !scope.active()) return new Output(response, !response.streaming());
        var sem = new SemanticInspection(scope, scope.semanticPolicies(Direction.OUTPUT), deadline, abort, check);
        return inspectOutput(policy, external, sem, response, structuredOutput);
    }

    private Output inspectOutput(
            Policy policy,
            ExternalInspection external,
            SemanticInspection semantic,
            GatewayResponse response,
            boolean structuredOutput) {
        var local = new OutputRules(
                outputRules(policy, semantic.scope(), Mode.MONITOR),
                outputRules(policy, semantic.scope(), Mode.ENFORCE));
        if (local.monitor().isEmpty() && local.enforce().isEmpty() && external == null && !semantic.active())
            return new Output(response, !response.streaming());
        var effectiveMode = !local.enforce().isEmpty()
                        || external != null && external.config().mode() == Mode.ENFORCE
                        || semantic.settings().stream().anyMatch(settings -> settings.mode() == Mode.ENFORCE)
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
                                            response, sink, local, external, semantic, structuredOutput, explanation);
                                } else {
                                    monitorStream(response, sink, local.monitor(), external, semantic);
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
            var localMatch = inspectLocalOutput(local, fields);
            if (localMatch == Match.REDACTED && (external != null || semantic.active()))
                fields = outputFields(message, structuredOutput);
            boolean semanticMatch = inspectSemanticOutput(semantic, fields);
            var remote = inspectExternal(Direction.OUTPUT, external, fields);
            if (remote == Match.REWRITTEN)
                recheckOutput(local, semantic, () -> outputFields(message, structuredOutput));
            if (localMatch != Match.REDACTED && !remote.edited()) {
                return new Output(response, !semanticMatch && localMatch == Match.NONE && remote == Match.NONE);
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

    // A rewrite is new content. Check it with the same rules and deadline without
    // sending it back to the external service, which could rewrite it again.
    private void recheckOutput(
            OutputRules rules, SemanticInspection semantic, java.util.function.Supplier<List<InspectedField>> rebuilt) {
        var fields = rebuilt.get();
        if (inspectLocalOutput(rules, fields) == Match.REDACTED) fields = rebuilt.get();
        inspectSemanticOutput(semantic, fields);
    }

    private record OutputRules(List<Rule> monitor, List<Rule> enforce) {}

    private static List<Rule> outputRules(Policy policy, Scope scope, Mode mode) {
        return scope.localPolicies(policy, mode).stream()
                .flatMap(local -> local.forDirection(Direction.OUTPUT).stream())
                .toList();
    }

    private Match inspectLocalOutput(OutputRules rules, List<InspectedField> fields) {
        Match observed = inspectLocalOutput(Mode.MONITOR, rules.monitor(), fields);
        Match enforced = inspectLocalOutput(Mode.ENFORCE, rules.enforce(), fields);
        return enforced == Match.NONE ? observed : enforced;
    }

    private Match inspectLocalOutput(Mode mode, List<Rule> rules, List<InspectedField> fields) {
        if (rules.isEmpty()) return Match.NONE;
        var evaluation = new Evaluation(mode, rules);
        for (var field : fields) {
            if (field.arguments()) evaluation.inspectArguments(field.fragments());
            else evaluation.inspect(field.fragments(), field.structured());
        }
        if (!verdict(Direction.OUTPUT, mode, evaluation)) return Match.NONE;
        return mode == Mode.ENFORCE ? Match.REDACTED : Match.OBSERVED;
    }

    private record SemanticInspection(
            Scope scope,
            List<LlmSemanticGuardrail.Settings> settings,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {
        boolean active() {
            return !settings.isEmpty();
        }
    }

    private boolean inspectSemantic(
            Direction direction,
            SemanticInspection inspection,
            java.util.function.Function<LlmSemanticGuardrail.Settings, List<String>> text) {
        boolean observed = false;
        if (!inspection.active()) return false;
        long phaseDeadline = Math.min(inspection.deadline(), System.nanoTime() + TimeUnit.SECONDS.toNanos(1));
        for (var settings : inspection.settings()) {
            LlmSemanticGuardrail.Decision decision;
            try {
                decision = LlmSemanticGuardrail.inspect(
                        settings,
                        text.apply(settings),
                        inspection.scope().probe(),
                        inspection.scope().caller(),
                        phaseDeadline,
                        inspection.abort(),
                        inspection.check());
            } catch (InspectionException invalid) {
                decision = LlmSemanticGuardrail.Decision.UNAVAILABLE;
            }
            if (decision == LlmSemanticGuardrail.Decision.BLOCK) {
                emit(direction, settings.mode(), Outcome.BLOCK);
                if (settings.mode() == Mode.ENFORCE) throw blocked();
                observed = true;
            } else if (decision == LlmSemanticGuardrail.Decision.UNAVAILABLE) {
                emit(direction, settings.mode(), Outcome.ERROR);
                if (!settings.failsOpen(direction)) throw unavailable(direction);
                observed = true;
            }
        }
        return observed;
    }

    void inspectProtocolText(
            Scope scope,
            Direction direction,
            List<String> text,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check) {
        for (var mode : Mode.values()) {
            var rules = scope.localPolicies(null, mode).stream()
                    .flatMap(policy -> policy.forDirection(direction).stream())
                    .toList();
            if (rules.isEmpty()) continue;
            var evaluation = new Evaluation(mode, rules);
            try {
                for (var field : text) evaluation.inspect(field, true);
                verdict(direction, mode, evaluation);
            } catch (InspectionException invalid) {
                inspectionError(direction, mode);
            }
        }
        inspectSemantic(
                direction,
                new SemanticInspection(scope, scope.semanticPolicies(direction), deadline, abort, check),
                settings -> text.stream().filter(field -> !field.isBlank()).toList());
        for (var definition : scope.definitions()) {
            var binding = definition.external();
            if (binding == null || !binding.config().applies(direction)) continue;
            var config = binding.config();
            var external = new ExternalInspection(
                    config, binding.credential(), deadline, abort, check, scope.requestedModel());
            try {
                var review = externalSpans(direction, external, text);
                // Protocol payloads can carry structured content. A finding is never rewritten here.
                if (review.blocked() || review.spans().stream().anyMatch(span -> !span.isEmpty())) {
                    externalBlock(direction, config);
                }
            } catch (LlmExternalChatInspector.Unavailable e) {
                externalFailure(direction, config, e);
            }
        }
    }

    void protocolInspectionError(Scope scope, Direction direction) {
        if (scope.applies(direction, Mode.MONITOR)) inspectionError(direction, Mode.MONITOR);
        if (scope.applies(direction, Mode.ENFORCE)) inspectionError(direction, Mode.ENFORCE);
    }

    private boolean inspectSemanticOutput(SemanticInspection semantic, List<InspectedField> fields) {
        return inspectSemantic(Direction.OUTPUT, semantic, settings -> fields.stream()
                .map(InspectedField::text)
                .filter(text -> !text.isBlank())
                .toList());
    }

    private Match inspectExternal(Direction direction, ExternalInspection external, List<InspectedField> fields) {
        if (external == null || fields.isEmpty()) return Match.NONE;
        var config = external.config();
        LlmScreeningResult review;
        var texts = new ArrayList<String>(fields.size());
        try {
            int remaining = LlmExternalChatInspector.MAX_TEXT_UNITS;
            for (var field : fields) {
                // The limit is counted on the text as it stands, which is never shorter than what is sent.
                int length = field.fragments().text.length();
                if (length > remaining) throw new LlmExternalChatInspector.Unavailable();
                remaining -= length;
                texts.add(field.text());
            }
            review = externalSpans(direction, external, texts);
        } catch (LlmExternalChatInspector.Unavailable e) {
            externalFailure(direction, config, e);
            return Match.OBSERVED;
        }
        var spans = review.spans();
        boolean blocked = review.blocked();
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
            externalBlock(direction, config);
            return Match.OBSERVED;
        }
        if (!redacted) return Match.NONE;
        emit(direction, config.mode(), Outcome.REDACT);
        if (config.mode() == Mode.MONITOR) return Match.OBSERVED;
        for (int i = 0; i < spans.size(); i++) {
            if (spans.get(i).isEmpty()) continue;
            var fragments = fields.get(i).fragments();
            if (review.replacements().isEmpty()) fragments.mask(texts.get(i), spans.get(i));
            else fragments.replace(review.replacements().get(i));
        }
        return review.replacements().isEmpty() ? Match.REDACTED : Match.REWRITTEN;
    }

    private void externalBlock(Direction direction, LlmExternalChatInspector.Config config) {
        emit(direction, config.mode(), Outcome.BLOCK);
        if (config.mode() == Mode.ENFORCE) throw blocked();
    }

    private void externalFailure(
            Direction direction, LlmExternalChatInspector.Config config, LlmExternalChatInspector.Unavailable e) {
        boolean failOpen = direction == Direction.OUTPUT ? config.outputFailOpen() : config.failOpen();
        if (failOpen && e.failOpenAllowed()) emit(direction, config.mode(), Outcome.ERROR);
        else inspectionError(direction, config.mode());
    }

    private LlmScreeningResult externalSpans(Direction direction, ExternalInspection external, List<String> texts) {
        if (inspector == null) throw new LlmExternalChatInspector.Unavailable();
        return inspector.review(
                direction,
                external.config(),
                external.credential(),
                texts,
                external.deadline(),
                external.abort(),
                external.check(),
                external.requestedModel());
    }

    private static List<InspectedField> outputFields(ObjectNode owner, boolean structuredOutput) {
        var fields = new ArrayList<InspectedField>(OUTPUT_FIELDS.size());
        for (var field : OUTPUT_FIELDS) {
            var source = outputOwner(owner, field);
            if (source != null)
                addField(
                        fields,
                        Fragments.single(source, outputName(field)),
                        nonRedactable(field, structuredOutput),
                        false);
        }
        toolArguments(
                owner, false, (key, source) -> addField(fields, Fragments.single(source, "arguments"), true, true));
        return fields;
    }

    /** Keep each tool's structured arguments separate, including across streaming deltas. */
    private static void toolArguments(
            ObjectNode owner, boolean streaming, java.util.function.BiConsumer<String, ObjectNode> consumer) {
        var calls = owner.path("tool_calls");
        if (!OpenAiTools.absent(calls)) {
            if (!calls.isArray() || calls.size() > MAX_TOOL_CALLS) throw new InspectionException();
            int position = 0;
            for (var call : calls) {
                if (!call.isObject()) throw new InspectionException();
                var index = call.path("index");
                if (streaming && (!OpenAiChatJson.whole(index) || index.longValue() >= MAX_TOOL_CALLS))
                    throw new InspectionException();
                String key = TOOL_ARGUMENTS + (streaming ? index.intValue() : position);
                position++;
                var function = call.path("function");
                if (function.isMissingNode() && streaming) continue;
                if (!(function instanceof ObjectNode object)) throw new InspectionException();
                consumer.accept(key, object);
            }
        }
        // A legacy function_call is a single {name, arguments} object on the message or delta.
        var legacy = owner.path("function_call");
        if (!OpenAiTools.absent(legacy)) {
            if (!(legacy instanceof ObjectNode object)) throw new InspectionException();
            consumer.accept(TOOL_ARGUMENTS + "legacy", object);
        }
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

    private static void addField(
            List<InspectedField> fields, Fragments fragments, boolean structured, boolean arguments) {
        if (fragments.text.isEmpty()) return;
        if (fields.size() == LlmExternalChatInspector.MAX_TEXT_FIELDS) throw new InspectionException();
        fields.add(new InspectedField(fragments, structured, arguments));
    }

    private void enforceStream(
            GatewayResponse response,
            GatewayStreamSink sink,
            OutputRules rules,
            ExternalInspection external,
            SemanticInspection semantic,
            boolean structuredOutput,
            LlmRequestExplanation explanation)
            throws Exception {
        var held = new HeldStream(sink);
        GuardedStreamOutput output;
        try {
            response.stream().produce(held);
            if (!sink.isOpen()) return;
            if (!held.done) throw new InspectionException();
            output = inspectHeldStream(held, rules, external, semantic, structuredOutput);
            if (semantic.scope().active() && output.outcome() == GuardedStreamOutcome.COMPLETED) {
                try {
                    semantic.check().run();
                } catch (Exception stale) {
                    if (stale instanceof InterruptedException)
                        Thread.currentThread().interrupt();
                    throw new InspectionException();
                }
            }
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
            HeldStream held,
            OutputRules rules,
            ExternalInspection external,
            SemanticInspection semantic,
            boolean structuredOutput) {
        try {
            var fields = held.fields(structuredOutput);
            var local = inspectLocalOutput(rules, fields);
            if (local == Match.REDACTED && (external != null || semantic.active())) {
                held.rebuildFields();
                fields = held.fields(structuredOutput);
            }
            inspectSemanticOutput(semantic, fields);
            var remote = inspectExternal(Direction.OUTPUT, external, fields);
            if (remote == Match.REWRITTEN)
                recheckOutput(rules, semantic, () -> {
                    held.rebuildFields();
                    return held.fields(structuredOutput);
                });
            var frames = local == Match.REDACTED || remote.edited()
                    ? held.encode()
                    : held.frames.stream().map(Frame::bytes).toList();
            return new GuardedStreamOutput(frames, GuardedStreamOutcome.COMPLETED);
        } catch (OpenAiApi.Failure | LlmCallerAccess.Denied | LlmRegistry.Conflict failure) {
            var mapped = authorizationFailure(failure);
            var outcome = "guardrail_blocked".equals(mapped.code)
                    ? GuardedStreamOutcome.BLOCKED
                    : GuardedStreamOutcome.UNAVAILABLE;
            return new GuardedStreamOutput(List.of(streamError(mapped)), outcome);
        }
    }

    private static OpenAiApi.Failure authorizationFailure(RuntimeException failure) {
        if (failure instanceof OpenAiApi.Failure explicit) return explicit;
        if (failure instanceof LlmCallerAccess.IpRestricted)
            return new OpenAiApi.Failure(
                    403, "permission_error", "ip_restricted", "model", "The client IP is not allowed for this model.");
        return new OpenAiApi.Failure(403, "permission_error", "model_access_denied", "model", "Model access denied.");
    }

    private void monitorStream(
            GatewayResponse response,
            GatewayStreamSink downstream,
            List<Rule> rules,
            ExternalInspection external,
            SemanticInspection semantic)
            throws Exception {
        var seen = EnumSet.noneOf(Outcome.class);
        var tails = new HashMap<String, String>();
        var literalRules = rules.stream().filter(rule -> rule.regex() == null).toList();
        var regexRules = rules.stream().filter(rule -> rule.regex() != null).toList();
        // A Unicode supplementary character can straddle two delta frames.
        int keep = literalRules.stream()
                .mapToInt(rule -> rule.caseSensitive()
                        ? rule.literal().length() - 1
                        : 2 * rule.literal().length() - 1)
                .max()
                .orElse(0);
        // Tool arguments are matched once more with their JSON string escapes resolved. Between frames that
        // keeps the end of the resolved text, as long as the start of a match needs, and at most one unfinished
        // escape (see monitorResolvedLiterals). It is one small buffer per tool call.
        var resolvedTails = new HashMap<String, ResolvedTail>();
        var capture = external == null && regexRules.isEmpty() && !semantic.active() ? null : new MonitoredText();
        boolean[] done = {false};
        response.stream().produce(new GatewayStreamSink() {
            private boolean denied;

            @Override
            public void write(byte[] chunk) throws Exception {
                try {
                    if (denied) return;
                    var frame = Frame.parse(chunk);
                    if (done[0] || frame.error()) throw new InspectionException();
                    done[0] = frame.done();
                    if (frame.delta() != null) {
                        for (var field : OUTPUT_FIELDS) {
                            var source = outputOwner(frame.delta(), field);
                            var piece = source == null ? null : text(source, outputName(field));
                            if (piece == null || piece.isEmpty()) continue;
                            if (!literalRules.isEmpty()) monitorLiterals(literalRules, seen, tails, keep, field, piece);
                            if (capture != null && !capture.append(field, piece) && seen.add(Outcome.ERROR))
                                emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                        }
                        toolArguments(frame.delta(), true, (field, source) -> {
                            var piece = text(source, "arguments");
                            if (piece == null || piece.isEmpty()) return;
                            if (!literalRules.isEmpty()) {
                                monitorLiterals(literalRules, seen, tails, keep, field, piece);
                                monitorResolvedLiterals(literalRules, seen, resolvedTails, keep, field, piece);
                            }
                            if (capture != null && !capture.append(field, piece) && seen.add(Outcome.ERROR))
                                emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                        });
                        if (capture != null) capture.terminal |= frame.terminal();
                    }
                    if (capture != null && frame.done() && downstream.isOpen()) {
                        try {
                            inspectMonitoredOutput(external, semantic, regexRules, capture, seen);
                        } catch (OpenAiApi.Failure | LlmCallerAccess.Denied | LlmRegistry.Conflict failure) {
                            // Earlier monitor frames have already been delivered. Replace only the terminal frame.
                            denied = true;
                            if (seen.add(Outcome.ERROR)) emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                            downstream.write(streamError(authorizationFailure(failure)));
                            return;
                        }
                    }
                } catch (InspectionException e) {
                    if (capture != null) capture.invalidate();
                    if (seen.add(Outcome.ERROR)) emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
                }
                downstream.write(chunk);
            }

            @Override
            public boolean isOpen() {
                // After an explicit denial the stream is finished for the producer, even if the client is open.
                return !denied && downstream.isOpen();
            }
        });
        if (!done[0] && downstream.isOpen() && seen.add(Outcome.ERROR))
            emit(Direction.OUTPUT, Mode.MONITOR, Outcome.ERROR);
    }

    private void monitorLiterals(
            List<Rule> rules, EnumSet<Outcome> seen, Map<String, String> tails, int keep, String field, String text) {
        String joined = tails.getOrDefault(field, "") + text;
        for (var rule : rules) {
            if (rule.caseSensitive() ? joined.contains(rule.literal()) : foldedMatches(joined, rule.literal(), null)) {
                var outcome = rule.action() == Action.BLOCK ? Outcome.BLOCK : Outcome.REDACT;
                if (seen.add(outcome)) emit(Direction.OUTPUT, Mode.MONITOR, outcome);
            }
        }
        tails.put(field, joined.substring(Math.max(0, joined.length() - keep)));
    }

    /**
     * Matches literal rules on tool arguments with their JSON string escapes resolved, for a stream that is not
     * held. Each frame is resolved once, together with the start of an escape that an earlier frame left
     * unfinished. What was resolved before is kept as resolved text and is never resolved again, so the result
     * is the same as resolving the whole arguments once, whatever the frames. The kept text is bounded: the end
     * of the resolved text, as long as needed for the start of a match, and at most one unfinished escape.
     * A match is only recorded: the stream is delivered as it stands.
     */
    private void monitorResolvedLiterals(
            List<Rule> rules,
            EnumSet<Outcome> seen,
            Map<String, ResolvedTail> tails,
            int keep,
            String field,
            String text) {
        var tail = tails.computeIfAbsent(field, ignored -> new ResolvedTail());
        String window = tail.pending + text;
        tail.pending = unfinished(window);
        String resolved =
                tail.decoded + decodedJsonString(window.substring(0, window.length() - tail.pending.length()));
        tail.decoded = resolved.length() <= keep ? resolved : resolved.substring(resolved.length() - keep);
        // The text is still kept, because plain text before a frame can complete a match that the escapes in
        // the frame begin. The rules only run once a backslash has been seen: without one the resolved text is
        // the text as written, which monitorLiterals has matched already.
        if (!tail.started) {
            if (window.indexOf((char) 92) < 0) return;
            tail.started = true;
        }
        for (var rule : rules) {
            if (rule.caseSensitive()
                    ? resolved.contains(rule.literal())
                    : foldedMatches(resolved, rule.literal(), null)) {
                var outcome = rule.action() == Action.BLOCK ? Outcome.BLOCK : Outcome.REDACT;
                if (seen.add(outcome)) emit(Direction.OUTPUT, Mode.MONITOR, outcome);
            }
        }
    }

    /**
     * The end of {@code text} that cannot be resolved yet because the escape at its end may be incomplete. It
     * starts at the last backslash that begins an escape, so the text before it ends between escapes and is
     * never cut inside a run of backslashes. Nothing is pending when the text ends with an even number of
     * backslashes, because they pair up, or when the escape is already whole.
     */
    private static String unfinished(String text) {
        int last = text.lastIndexOf((char) 92);
        if (last < 0) return "";
        int run = 1;
        while (last - run >= 0 && text.charAt(last - run) == (char) 92) run++;
        // An even run pairs up and its last backslash is an escaped one; an odd run ends in one that begins an escape.
        return run % 2 == 1 && partialEscape(text, last) ? text.substring(last) : "";
    }

    /** Whether the escape that begins at {@code start} may still be completed by text that follows. */
    private static boolean partialEscape(String text, int start) {
        int length = text.length() - start;
        if (length == 1) return true;
        if (text.charAt(start + 1) != 'u') return false;
        for (int i = start + 2; i < text.length(); i++) if (hexDigit(text.charAt(i)) < 0) return false;
        if (length < 6) return true;
        if (!Character.isHighSurrogate((char) hex4(text, start + 2))) return false;
        // A high surrogate is written as two escapes; the second may still be incomplete.
        return length == 6 || text.charAt(start + 6) == (char) 92 && text.charAt(start + 7) == 'u' && length < 12;
    }

    /** What one tool call's arguments contributed to the resolved text: the part already resolved and the part pending. */
    private static final class ResolvedTail {
        private boolean started;
        private String decoded = "";
        private String pending = "";
    }

    private void inspectMonitoredOutput(
            ExternalInspection external,
            SemanticInspection semantic,
            List<Rule> regexRules,
            MonitoredText capture,
            EnumSet<Outcome> seen) {
        if (!capture.valid) return;
        if (!capture.terminal) throw new InspectionException();
        var texts = new ArrayList<>(OUTPUT_FIELDS.stream()
                .map(capture.fields::get)
                .filter(Objects::nonNull)
                .map(StringBuilder::toString)
                .toList());
        // The arguments as they stand go into both lists. The semantic and external inspectors get the other
        // list, where each tool call's arguments appear with their JSON string escapes resolved, which is never
        // longer than the arguments as they stand.
        var inspected = new ArrayList<>(texts);
        var resolved = new ArrayList<String>();
        for (var entry : capture.fields.entrySet()) {
            if (!entry.getKey().startsWith(TOOL_ARGUMENTS)) continue;
            if (texts.size() == LlmExternalChatInspector.MAX_TEXT_FIELDS) throw new InspectionException();
            String raw = entry.getValue().toString();
            String value = decodedJsonString(raw);
            texts.add(raw);
            inspected.add(value);
            if (value != raw) resolved.add(value);
        }
        if (texts.isEmpty()) return;
        var evaluation = new Evaluation(Mode.MONITOR, regexRules);
        // A regular expression is matched on the arguments as written, as before, and on the resolved text,
        // so it also finds a word hidden behind escapes.
        for (String value : texts) evaluation.inspect(value, false);
        for (String value : resolved) evaluation.inspect(value, false);
        var outcome = evaluation.blocked ? Outcome.BLOCK : evaluation.redacted ? Outcome.REDACT : null;
        if (outcome != null && seen.add(outcome)) emit(Direction.OUTPUT, Mode.MONITOR, outcome);
        inspectSemantic(Direction.OUTPUT, semantic, settings -> inspected.stream()
                .filter(value -> !value.isBlank())
                .toList());
        if (external == null) return;
        try {
            var review = externalSpans(Direction.OUTPUT, external, inspected);
            if (review.spans().stream().anyMatch(mask -> !mask.isEmpty())) {
                emit(
                        Direction.OUTPUT,
                        Mode.MONITOR,
                        review.blocked() || external.config().action() == Action.BLOCK
                                ? Outcome.BLOCK
                                : Outcome.REDACT);
            }
        } catch (LlmExternalChatInspector.Unavailable e) {
            inspectionError(Direction.OUTPUT, Mode.MONITOR);
        }
    }

    private enum Match {
        NONE,
        OBSERVED,
        REDACTED,
        REWRITTEN;

        boolean edited() {
            return this == REDACTED || this == REWRITTEN;
        }
    }

    /**
     * One output field. {@code structured} means it cannot be rewritten, so a match refuses the response.
     * {@code arguments} marks a tool call's arguments, the one field that is a JSON document carried as a
     * string and can hide a word behind JSON string escapes.
     */
    private record InspectedField(Fragments fragments, boolean structured, boolean arguments) {
        /** The text handed to semantic and external inspection: arguments with their escapes resolved. */
        String text() {
            String raw = fragments.text.toString();
            return arguments ? decodedJsonString(raw) : raw;
        }
    }

    private record ExternalInspection(
            LlmExternalChatInspector.Config config,
            String credential,
            long deadline,
            RequestAbortSignal abort,
            LlmExternalChatInspector.BeforeDispatch check,
            String requestedModel) {}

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

    /**
     * The same text with JSON string escapes resolved, for inspection only. Tool arguments travel as a string
     * whose content is itself JSON, so a word can be hidden there as {@code \\uXXXX} or an escaped quote. The
     * result is never written back: it is used to detect a match, and a structured field that matches is refused
     * rather than rewritten. The output is never longer than the input. An escape that is incomplete or invalid is
     * kept as written, so malformed arguments are still scanned as their raw text.
     */
    static String decodedJsonString(String raw) {
        int escape = raw.indexOf('\\');
        if (escape < 0) return raw;
        var decoded = new StringBuilder(raw.length());
        decoded.append(raw, 0, escape);
        for (int i = escape; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c != '\\' || i + 1 >= raw.length()) {
                decoded.append(c);
                continue;
            }
            char next = raw.charAt(++i);
            switch (next) {
                case '"' -> decoded.append('"');
                case '\\' -> decoded.append('\\');
                case '/' -> decoded.append('/');
                case 'b' -> decoded.append('\b');
                case 'f' -> decoded.append('\f');
                case 'n' -> decoded.append('\n');
                case 'r' -> decoded.append('\r');
                case 't' -> decoded.append('\t');
                case 'u' -> {
                    int code = hex4(raw, i + 1);
                    if (code < 0) {
                        // Not four hex digits: keep the escape exactly as written.
                        decoded.append('\\').append('u');
                        continue;
                    }
                    i += 4;
                    if (Character.isHighSurrogate((char) code) && raw.startsWith("\\u", i + 1)) {
                        int low = hex4(raw, i + 3);
                        if (low >= 0 && Character.isLowSurrogate((char) low)) {
                            decoded.appendCodePoint(Character.toCodePoint((char) code, (char) low));
                            i += 6;
                            continue;
                        }
                    }
                    decoded.append((char) code);
                }
                default -> decoded.append('\\').append(next);
            }
        }
        return decoded.toString();
    }

    private static int hex4(String text, int from) {
        if (from + 4 > text.length()) return -1;
        int code = 0;
        for (int i = from; i < from + 4; i++) {
            int digit = hexDigit(text.charAt(i));
            if (digit < 0) return -1;
            code = code << 4 | digit;
        }
        return code;
    }

    /** The value of an ASCII hex digit, or -1 for any other character: JSON admits only these in an escape. */
    private static int hexDigit(char c) {
        return c >= '0' && c <= '9'
                ? c - '0'
                : c >= 'a' && c <= 'f' ? c - 'a' + 10 : c >= 'A' && c <= 'F' ? c - 'A' + 10 : -1;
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
        private final RegexBudget regexBudget = new RegexBudget();
        private boolean blocked;
        private boolean redacted;

        private Evaluation(Mode mode, List<Rule> rules) {
            this.mode = mode;
            this.rules = rules;
        }

        private void inspect(Fragments fragments, boolean structured) {
            if (blocked || fragments.text.isEmpty()) return;
            String content = fragments.text.toString();
            var masks = inspect(content, structured);
            if (masks != null) fragments.mask(content, masks);
        }

        /**
         * Tool arguments are a JSON document carried as one string, so a word in them can be hidden behind JSON
         * string escapes. They are checked as they stand and, only when resolving the escapes changes the text,
         * once more with the escapes resolved. The resolved text is only used to find a match: arguments are
         * structured, so a match refuses the request and is never written back.
         */
        private void inspectArguments(Fragments fragments) {
            inspect(fragments, true);
            if (blocked || fragments.text.isEmpty()) return;
            String raw = fragments.text.toString();
            String resolved = decodedJsonString(raw);
            if (resolved != raw) inspect(resolved, true);
        }

        private BitSet inspect(String content, boolean structured) {
            if (blocked || content.isEmpty()) return null;
            BitSet masks = mode == Mode.ENFORCE ? new BitSet() : null;
            for (var rule : rules) {
                boolean block = rule.action() == Action.BLOCK || mode == Mode.ENFORCE && structured;
                var target = block ? null : masks;
                boolean match;
                if (rule.regex() != null) {
                    match = regexMatches(rule, content, target);
                    if (blocked) return null;
                } else if (!rule.caseSensitive()) {
                    match = foldedMatches(content, rule.literal(), target);
                } else {
                    int first = content.indexOf(rule.literal());
                    match = first >= 0;
                    if (match && target != null) markMatches(content, rule.literal(), first, target);
                }
                if (!match) continue;
                if (block) {
                    blocked = true;
                    return null;
                }
                redacted = true;
            }
            return masks;
        }

        private boolean regexMatches(Rule rule, String content, BitSet masks) {
            var pattern = rule.regex();
            var matcher = pattern.matcher(content);
            int group = rule.firstCapture() ? 1 : 0;
            int next = 0;
            boolean found = false;
            while (next <= content.length()) {
                regexBudget.spend(pattern, content.length() - next);
                if (!matcher.find(next)) return found;
                int start = matcher.start(group);
                int end = matcher.end(group);
                next = matcher.end();
                if (start < 0) {
                    // An alternative did not participate. Advance by a full code point on zero-width matches.
                    if (matcher.start() == next) {
                        if (next == content.length()) return found;
                        next += Character.charCount(content.codePointAt(next));
                    }
                    continue;
                }
                if (rule.pii() != null && !rule.pii().accepts(content, start, end)) continue;
                if (masks == null) return true;
                if (start == end) {
                    // An enforcing redaction cannot safely mask a zero-width match.
                    blocked = true;
                    return true;
                }
                masks.set(start, end);
                found = true;
            }
            return found;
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

    private static final class RegexBudget {
        private long remaining = MAX_REGEX_WORK;

        private void spend(Pattern pattern, int remainingTextUnits) {
            remaining -= (long) pattern.programSize() * (remainingTextUnits + 1);
            if (remaining < 0) throw new InspectionException();
        }
    }

    /** Unicode simple folding keeps offsets in the original text and preserves overlapping masks. */
    private static boolean foldedMatches(String text, String literal, BitSet masks) {
        int[] needle = literal.codePoints().map(LlmChatGuardrails::fold).toArray();
        var prefix = new int[needle.length];
        for (int i = 1, matched = 0; i < needle.length; i++) {
            while (matched > 0 && needle[matched] != needle[i]) matched = prefix[matched - 1];
            if (needle[matched] == needle[i]) matched++;
            prefix[i] = matched;
        }
        boolean found = false;
        int[] offsets = masks == null ? null : new int[needle.length];
        int next = 0;
        for (int offset = 0, matched = 0; offset < text.length(); ) {
            if (offsets != null) {
                offsets[next++] = offset;
                if (next == offsets.length) next = 0;
            }
            int point = text.codePointAt(offset);
            int folded = fold(point);
            offset += Character.charCount(point);
            while (matched > 0 && needle[matched] != folded) matched = prefix[matched - 1];
            if (needle[matched] == folded) matched++;
            if (matched == needle.length) {
                if (masks == null) return true;
                masks.set(offsets[next], offset);
                found = true;
                matched = prefix[matched - 1];
            }
        }
        return found;
    }

    private static int fold(int point) {
        return Character.toLowerCase(Character.toUpperCase(point));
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

        void replace(String value) {
            // Reassemble the text in the first slot and erase every later chunk of the original.
            for (var slot : slots) slot.owner().put(slot.field(), slot.begin() == 0 ? value : "");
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
        private boolean providerError;

        private HeldStream(GatewayStreamSink downstream) {
            this.downstream = downstream;
        }

        @Override
        public void write(byte[] chunk) {
            if (chunk.length > MAX_HELD_BYTES - bytes || frames.size() == MAX_HELD_FRAMES || done || providerError)
                throw new InspectionException();
            var frame = Frame.parse(chunk);
            if (frame.error()) {
                // Let the producer settle the upstream failure. Without DONE the guardrail discards all held frames.
                providerError = true;
                return;
            }
            if (frame.done() && !terminal || frame.delta() != null && terminal) throw new InspectionException();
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
                if (fragments != null) addField(result, fragments, nonRedactable(field, structuredOutput), false);
            }
            for (var entry : fields.entrySet())
                if (entry.getKey().startsWith(TOOL_ARGUMENTS)) addField(result, entry.getValue(), true, true);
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
            toolArguments(delta, true, (key, source) -> fields.computeIfAbsent(key, ignored -> new Fragments())
                    .add(source, "arguments"));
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
