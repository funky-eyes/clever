package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.StableKeyHash;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/** Per-gateway quotas and optional suspensions for an authorized LLM team. */
public record LlmQuotaPolicy(String id, long version, Definition definition) {
    public static final int MAX_POLICIES_PER_SCOPE = 100;
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    static final Set<String> DEFINITION_FIELDS = Set.of(
            "name",
            "enabled",
            "match",
            "conditions",
            "group_by",
            "window",
            "window_type",
            "max_requests",
            "limits",
            "action",
            "schedules");
    private static final Set<String> MATCH_FIELDS = Set.of("caller_id", "member_id", "model_id", "provider_id");
    private static final Set<String> SCHEDULE_FIELDS =
            Set.of("timezone", "days_of_week", "dates", "start_time", "end_time");

    /** A canonical set. Single-team and single-caller policies retain their original database keys. */
    public record Group(List<String> dimensions) {
        private static final List<String> FIXED =
                List.of("team", "member", "caller", "model", "provider", "provider_key");
        private static final int MAX_DIMENSIONS = 8;
        public static final Group TEAM = new Group(List.of("team"));
        public static final Group CALLER = new Group(List.of("caller"));

        public Group {
            if (dimensions.size() > MAX_DIMENSIONS) throw new IllegalArgumentException("Too many group_by dimensions");
            var unique = new HashSet<String>();
            for (String raw : dimensions) {
                String dimension = "api_key".equals(raw) ? "caller" : raw;
                if (dimension == null
                        || !(FIXED.contains(dimension) || dimension.matches("(?:caller_)?tag:[a-z][a-z0-9_]{0,62}"))
                        || !unique.add(dimension))
                    throw new IllegalArgumentException("Invalid or repeated group_by dimension");
            }
            if (unique.isEmpty()) unique.add("team");
            dimensions = unique.stream()
                    .sorted(Comparator.comparingInt(
                                    (String key) -> key.contains(":") ? FIXED.size() : FIXED.indexOf(key))
                            .thenComparing(Comparator.naturalOrder()))
                    .toList();
        }

        private boolean perTarget() {
            return dimensions.stream()
                    .anyMatch(key -> key.equals("provider") || key.equals("provider_key") || key.startsWith("tag:"));
        }

        private String bucket(String caller, LlmRegistry.Model model) {
            if (equals(TEAM)) return model.teamId();
            if (equals(CALLER)) return caller;
            var tuple = new StringBuilder();
            for (var key : dimensions) {
                String value =
                        switch (key) {
                            case "team" -> model.teamId();
                            case "caller" -> caller;
                            case "member" -> model.selectedMemberId();
                            case "model" -> model.id();
                            case "provider" -> model.providerId();
                            case "provider_key" -> model.selectedAccountId();
                            default -> {
                                if (key.startsWith("caller_tag:"))
                                    yield model.budgetTags().caller().get(key.substring("caller_tag:".length()));
                                String tag = key.substring("tag:".length());
                                yield model.selectedAccountTags()
                                        .getOrDefault(
                                                tag,
                                                model.selectedProviderTags().get(tag));
                            }
                        };
                if (value == null) return null;
                tuple.append(key.length())
                        .append(':')
                        .append(key)
                        .append(value.length())
                        .append(':')
                        .append(value);
            }
            return StableKeyHash.composite(model.teamId(), tuple.toString());
        }
    }

    public enum Window {
        SECOND(1_000, 1_000),
        MINUTE(60_000, 10_000),
        HOUR(3_600_000, 300_000),
        DAY(86_400_000, 3_600_000);

        private final long millis;
        private final long step;

        Window(long millis, long step) {
            this.millis = millis;
            this.step = step;
        }

        public long slot(long now) {
            return Math.floorDiv(now, millis);
        }

        public long retryAfter(long now) {
            return (millis - Math.floorMod(now, millis) + 999) / 1000;
        }

        long stepMillis(boolean sliding) {
            return sliding ? step : millis;
        }

        int slots(boolean sliding) {
            return sliding && this != SECOND ? Math.toIntExact(millis / step) + 1 : 1;
        }
    }

    public record Match(String callerId, String modelId, String providerId) {
        public Match {
            validateId(callerId, 64);
            validateId(modelId, 36);
            validateId(providerId, 36);
        }

        public boolean includes(String caller, LlmRegistry.Model model) {
            return (callerId == null || callerId.equals(caller))
                    && (modelId == null || modelId.equals(model.id()))
                    && (providerId == null || providerId.equals(model.providerId()));
        }
    }

    public record Suspension(ZoneId timezone, Set<DayOfWeek> days, Set<LocalDate> dates, int start, int end) {
        public Suspension {
            days = Set.copyOf(days);
            dates = Set.copyOf(dates);
            if (timezone == null
                    || !ZoneId.getAvailableZoneIds().contains(timezone.getId())
                    || days.isEmpty() == dates.isEmpty()
                    || dates.size() > 32
                    || start < 0
                    || start >= 1440
                    || end < 0
                    || end > 1440
                    || start == end) {
                throw new IllegalArgumentException("Invalid quota suspension window");
            }
        }

        public boolean includes(Instant instant) {
            var local = instant.atZone(timezone);
            var day = local.toLocalDate();
            int minute = local.getHour() * 60 + local.getMinute();
            if (end > start) return minute >= start && minute < end && on(day);
            return minute >= start && on(day) || minute < end && on(day.minusDays(1));
        }

        private boolean on(LocalDate day) {
            return days.contains(day.getDayOfWeek()) || dates.contains(day);
        }
    }

    public record Definition(
            String name,
            boolean enabled,
            Match match,
            Group group,
            Window window,
            long maxRequests,
            List<Suspension> suspensions,
            String memberId,
            LlmQuotaConditions conditions,
            boolean sliding,
            LlmQuotaLimits limits) {
        public Definition(
                String name,
                boolean enabled,
                Match match,
                Group group,
                Window window,
                long maxRequests,
                List<Suspension> suspensions,
                String memberId,
                LlmQuotaConditions conditions,
                boolean sliding) {
            this(name, enabled, match, group, window, maxRequests, suspensions, memberId, conditions, sliding, null);
        }

        public Definition(
                String name,
                boolean enabled,
                Match match,
                Group group,
                Window window,
                long maxRequests,
                List<Suspension> suspensions,
                String memberId) {
            this(
                    name,
                    enabled,
                    match,
                    group,
                    window,
                    maxRequests,
                    suspensions,
                    memberId,
                    LlmQuotaConditions.EMPTY,
                    false);
        }

        public Definition(
                String name,
                boolean enabled,
                Match match,
                Group group,
                Window window,
                long maxRequests,
                List<Suspension> suspensions) {
            this(name, enabled, match, group, window, maxRequests, suspensions, null);
        }

        public Definition {
            validateId(memberId, 36);
            boolean invalidLimits = limits == null
                    ? window == null || maxRequests <= 0 || sliding && window == Window.SECOND
                    : window != null || maxRequests != 0 || sliding;
            if (name == null
                    || name.isBlank()
                    || name.length() > 100
                    || name.chars().anyMatch(Character::isISOControl)
                    || match == null
                    || group == null
                    || invalidLimits
                    || conditions == null
                    || suspensions == null
                    || suspensions.size() > 8) {
                throw new IllegalArgumentException("Invalid LLM quota policy definition");
            }
            if (limits != null && limits.perRequest() && targetOnly(match, group, conditions))
                throw new IllegalArgumentException("Per-request quotas cannot depend on the selected target");
            if (limits != null
                    && limits.ccrTurn()
                    && (match.providerId() != null || group.perTarget() || conditions.providerCondition()))
                throw new IllegalArgumentException("CCR turn quotas cannot depend on providers or credentials");
            suspensions = List.copyOf(suspensions);
        }

        public boolean active(Instant when) {
            if (!enabled) return false;
            for (int i = 0; i < suspensions.size(); i++) {
                if (suspensions.get(i).includes(when)) return false;
            }
            return true;
        }

        /** Missing grouping data makes the entire policy inapplicable to this attempt. */
        public String bucket(String caller, LlmRegistry.Model model, Instant when) {
            if (memberId != null && !memberId.equals(model.selectedMemberId())) return null;
            return match.includes(caller, model) && active(when) && conditions.matches(caller, model)
                    ? group.bucket(caller, model)
                    : null;
        }

        public boolean targetOnly() {
            return targetOnly(match, group, conditions);
        }

        private static boolean targetOnly(Match match, Group group, LlmQuotaConditions conditions) {
            return match.providerId() != null || group.perTarget() || conditions.perTarget();
        }

        /** Called after a match. A shared arm of an OR can make the denial apply to all targets. */
        public boolean targetOnly(String caller, LlmRegistry.Model model) {
            return match.providerId() != null || group.perTarget() || conditions.canVary(caller, model);
        }

        /** Only the original fixed request window can be seeded from or deferred to SQL. */
        public boolean persistentWindow() {
            return limits == null && !sliding;
        }

        public ObjectNode toJson() {
            var node = JSON.createObjectNode().put("name", name).put("enabled", enabled);
            if (limits == null) {
                node.put("window", wire(window)).put("max_requests", maxRequests);
                if (sliding) node.put("window_type", "sliding");
            } else limits.write(node.putObject("limits"));
            conditions.write(node);
            if (group.dimensions().size() == 1)
                node.put("group_by", group.dimensions().getFirst());
            else group.dimensions().forEach(node.putArray("group_by")::add);
            var selectors = node.putObject("match");
            if (match.callerId() != null) selectors.put("caller_id", match.callerId());
            if (memberId != null) selectors.put("member_id", memberId);
            if (match.modelId() != null) selectors.put("model_id", match.modelId());
            if (match.providerId() != null) selectors.put("provider_id", match.providerId());
            var schedules = node.putArray("schedules");
            for (var schedule : suspensions) {
                var item = schedules
                        .addObject()
                        .put("timezone", schedule.timezone().getId())
                        .put("start_time", clockTime(schedule.start()))
                        .put("end_time", clockTime(schedule.end()));
                if (schedule.days().isEmpty()) {
                    var values = item.putArray("dates");
                    schedule.dates().stream().sorted().map(LocalDate::toString).forEach(values::add);
                } else {
                    var values = item.putArray("days_of_week");
                    schedule.days().stream()
                            .sorted()
                            .map(LlmQuotaPolicy::dayName)
                            .forEach(values::add);
                }
            }
            return node;
        }
    }

    public ObjectNode toJson() {
        return definition.toJson().put("id", id).put("version", version);
    }

    public static Definition fromJson(String json) {
        return parse(JSON.readTree(json));
    }

    public static Definition parse(JsonNode value) {
        if (!(value instanceof ObjectNode object)) throw new IllegalArgumentException("Expected quota policy");
        var fields = new HashSet<>(object.propertyNames());
        fields.remove("version");
        if (!DEFINITION_FIELDS.containsAll(fields)) throw new IllegalArgumentException("Invalid quota policy field");
        JsonNode match = object.get("match");
        if (match == null) match = JSON.createObjectNode();
        requireFields(match, MATCH_FIELDS);
        var enabled = object.get("enabled");
        if (enabled != null && !enabled.isBoolean()) throw new IllegalArgumentException("Expected boolean enabled");
        LlmQuotaLimits limits = null;
        Window window = null;
        long maximum = 0;
        if (object.has("limits")) {
            if (object.has("max_requests")
                    || object.has("window")
                    || object.has("window_type")
                    || !"reject".equals(text(object, "action", "reject")))
                throw new IllegalArgumentException("Invalid combined quota fields");
            limits = LlmQuotaLimits.parse(object.get("limits"));
        } else {
            var requests = object.path("max_requests");
            if (object.has("action")
                    || !requests.isIntegralNumber()
                    || !requests.canConvertToLong()
                    || requests.longValue() <= 0) throw new IllegalArgumentException("Expected positive max_requests");
            maximum = requests.longValue();
            window = window(text(object, "window", null));
        }
        return new Definition(
                text(object, "name", null),
                enabled == null || enabled.booleanValue(),
                new Match(optional(match, "caller_id"), optional(match, "model_id"), optional(match, "provider_id")),
                group(object.get("group_by")),
                window,
                maximum,
                schedules(object.get("schedules")),
                optional(match, "member_id"),
                LlmQuotaConditions.parse(object.get("conditions")),
                sliding(object),
                limits);
    }

    static boolean sliding(JsonNode object) {
        return switch (text(object, "window_type", "fixed")) {
            case "fixed" -> false;
            case "sliding" -> true;
            default -> throw new IllegalArgumentException("Invalid quota window type");
        };
    }

    private static List<Suspension> schedules(JsonNode value) {
        if (value == null) return List.of();
        if (!value.isArray() || value.size() > 8) throw new IllegalArgumentException("Expected up to eight schedules");
        var result = new ArrayList<Suspension>(value.size());
        for (var schedule : value) {
            requireFields(schedule, SCHEDULE_FIELDS);
            result.add(new Suspension(
                    ZoneId.of(text(schedule, "timezone", null)),
                    options(schedule.get("days_of_week"), 7, LlmQuotaPolicy::parseDay),
                    options(schedule.get("dates"), 32, LlmQuotaPolicy::parseDate),
                    minutes(text(schedule, "start_time", null)),
                    minutes(text(schedule, "end_time", null))));
        }
        return List.copyOf(result);
    }

    private static <T> Set<T> options(JsonNode nodes, int max, Function<String, T> parse) {
        if (nodes == null) return Set.of();
        if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > max) {
            throw new IllegalArgumentException("Invalid schedule days or dates");
        }
        Set<T> values = new HashSet<>();
        for (var node : nodes) {
            if (!node.isTextual() || !values.add(parse.apply(node.textValue()))) {
                throw new IllegalArgumentException("Invalid or duplicate schedule day or date");
            }
        }
        return values;
    }

    private static LocalDate parseDate(String value) {
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}")) {
            throw new IllegalArgumentException("Expected a schedule date in YYYY-MM-DD");
        }
        return LocalDate.parse(value);
    }

    private static DayOfWeek parseDay(String value) {
        for (var day : DayOfWeek.values()) {
            if (value.equals(dayName(day))) return day;
        }
        throw new IllegalArgumentException("Invalid schedule day");
    }

    private static String dayName(DayOfWeek day) {
        return wire(day).substring(0, 3);
    }

    private static int minutes(String value) {
        if (!value.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]|24:00")) {
            throw new IllegalArgumentException("Expected schedule time in HH:MM");
        }
        return Integer.parseInt(value.substring(0, 2)) * 60 + Integer.parseInt(value.substring(3));
    }

    private static String clockTime(int minute) {
        return String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60);
    }

    private static void requireFields(JsonNode node, Set<String> fields) {
        if (!(node instanceof ObjectNode object) || !fields.containsAll(object.propertyNames())) {
            throw new IllegalArgumentException("Invalid quota match or schedule");
        }
    }

    private static String optional(JsonNode node, String field) {
        return node.has(field) ? text(node, field, null) : null;
    }

    private static String text(JsonNode node, String field, String fallback) {
        var value = node.get(field);
        if (value == null && fallback != null) return fallback;
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return value.textValue();
    }

    static void validateId(String value, int limit) {
        if (value != null && (value.length() > limit || !value.matches("[A-Za-z0-9_-]+"))) {
            throw new IllegalArgumentException("Invalid quota match identifier");
        }
    }

    private static String wire(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static Group group(JsonNode value) {
        if (value == null) return Group.TEAM;
        if (value.isTextual()) return new Group(List.of(value.textValue()));
        if (!value.isArray() || value.size() > Group.MAX_DIMENSIONS)
            throw new IllegalArgumentException("Invalid group_by");
        var dimensions = new ArrayList<String>(value.size());
        for (var key : value) {
            if (!key.isTextual()) throw new IllegalArgumentException("Invalid group_by dimension");
            dimensions.add(key.textValue());
        }
        return new Group(dimensions);
    }

    private static Window window(String value) {
        return switch (value) {
            case "second" -> Window.SECOND;
            case "minute" -> Window.MINUTE;
            case "hour" -> Window.HOUR;
            case "day" -> Window.DAY;
            default -> throw new IllegalArgumentException("Invalid request window");
        };
    }
}
