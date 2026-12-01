package icu.funkye.clever.llm;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

/** Fixed request windows and optional suspensions for an authorized LLM team. */
public record LlmQuotaPolicy(String id, long version, Definition definition) {
    public static final int MAX_POLICIES_PER_SCOPE = 100;
    private static final JsonMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final Set<String> DEFINITION_FIELDS =
            Set.of("name", "enabled", "match", "group_by", "window", "max_requests", "schedules");
    private static final Set<String> MATCH_FIELDS = Set.of("caller_id", "model_id", "provider_id");
    private static final Set<String> SCHEDULE_FIELDS =
            Set.of("timezone", "days_of_week", "dates", "start_time", "end_time");

    public enum Group {
        TEAM,
        CALLER;

        public String bucket(String team, String caller) {
            return this == CALLER ? caller : team;
        }
    }

    public enum Window {
        SECOND(1_000),
        MINUTE(60_000),
        HOUR(3_600_000),
        DAY(86_400_000);

        private final long millis;

        Window(long millis) {
            this.millis = millis;
        }

        public long slot(long now) {
            return Math.floorDiv(now, millis);
        }

        public long retryAfter(long now) {
            return (millis - Math.floorMod(now, millis) + 999) / 1000;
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
            List<Suspension> suspensions) {
        public Definition {
            if (name == null
                    || name.isBlank()
                    || name.length() > 100
                    || name.chars().anyMatch(Character::isISOControl)
                    || match == null
                    || group == null
                    || window == null
                    || maxRequests <= 0
                    || suspensions == null
                    || suspensions.size() > 8) {
                throw new IllegalArgumentException("Invalid LLM quota policy definition");
            }
            suspensions = List.copyOf(suspensions);
        }

        public boolean active(Instant when) {
            return enabled && suspensions.stream().noneMatch(schedule -> schedule.includes(when));
        }

        public ObjectNode toJson() {
            var node = JSON.createObjectNode()
                    .put("name", name)
                    .put("enabled", enabled)
                    .put("group_by", wire(group))
                    .put("window", wire(window))
                    .put("max_requests", maxRequests);
            var selectors = node.putObject("match");
            if (match.callerId() != null) selectors.put("caller_id", match.callerId());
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
        var requests = object.path("max_requests");
        if (!requests.isIntegralNumber() || !requests.canConvertToLong() || requests.longValue() <= 0) {
            throw new IllegalArgumentException("Expected positive max_requests");
        }
        return new Definition(
                text(object, "name", null),
                enabled == null || enabled.booleanValue(),
                new Match(optional(match, "caller_id"), optional(match, "model_id"), optional(match, "provider_id")),
                group(text(object, "group_by", "team")),
                window(text(object, "window", null)),
                requests.longValue(),
                schedules(object.get("schedules")));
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

    private static void validateId(String value, int limit) {
        if (value != null && (value.length() > limit || !value.matches("[A-Za-z0-9_-]+"))) {
            throw new IllegalArgumentException("Invalid quota match identifier");
        }
    }

    private static String wire(Enum<?> value) {
        return value.name().toLowerCase(Locale.ROOT);
    }

    private static Group group(String value) {
        return switch (value) {
            case "team" -> Group.TEAM;
            case "caller" -> Group.CALLER;
            default -> throw new IllegalArgumentException("Invalid group_by");
        };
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
