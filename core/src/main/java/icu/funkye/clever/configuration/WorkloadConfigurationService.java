package icu.funkye.clever.configuration;

import icu.funkye.clever.auth.Principal;
import icu.funkye.clever.auth.WorkloadKind;
import icu.funkye.clever.auth.WorkloadRecord;
import icu.funkye.clever.auth.WorkloadStore;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Secret-free configuration round trip for workload/application/agent identities.
 *
 * <p>Credentials deliberately live outside this contract. A backup containing this format can reconstruct
 * workload authorization policy, but it can never recreate or disclose a bearer credential. Operators must
 * explicitly issue new credentials after import.</p>
 */
public final class WorkloadConfigurationService {
    public static final String SCHEMA = "clever.workloads.v1";
    private static final int MAX_WORKLOADS = 1_000;
    private static final int MAX_SCOPE_VALUES = 256;
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    public enum ConflictStrategy {
        SKIP,
        UPDATE,
        RENAME,
        FAIL;

        public static ConflictStrategy parse(String value) {
            try {
                return valueOf((value == null || value.isBlank() ? "update" : value.trim()).toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/WorkloadConfigurationService.java:45", e);
                throw new IllegalArgumentException("conflict_strategy must be skip, update, rename, or fail");
            }
        }
    }

    public record Plan(int total, int wouldCreate, int wouldUpdate, int wouldSkip, int conflicts, List<String> errors) {
        public Plan {
            errors = List.copyOf(errors == null ? List.of() : errors);
        }

        public boolean valid() {
            return errors.isEmpty();
        }

        public ObjectNode toJson() {
            ObjectNode root = JSON.createObjectNode();
            root.put("schema", SCHEMA);
            root.put("status", valid() ? "validated" : "failed");
            root.put("dry_run", true);
            root.put("total", total);
            root.put("would_create", wouldCreate);
            root.put("would_update", wouldUpdate);
            root.put("would_skip", wouldSkip);
            root.put("conflicts", conflicts);
            ArrayNode values = root.putArray("errors");
            errors.forEach(values::add);
            return root;
        }
    }

    public record ApplyResult(
            String status, int total, int created, int updated, int skipped, int failed, List<String> errors) {
        public ApplyResult {
            errors = List.copyOf(errors == null ? List.of() : errors);
        }

        public ObjectNode toJson() {
            ObjectNode root = JSON.createObjectNode();
            root.put("schema", SCHEMA);
            root.put("status", status);
            root.put("dry_run", false);
            root.put("total", total);
            root.put("created", created);
            root.put("updated", updated);
            root.put("skipped", skipped);
            root.put("failed", failed);
            ArrayNode values = root.putArray("errors");
            errors.forEach(values::add);
            return root;
        }
    }

    private final WorkloadStore workloads;

    public WorkloadConfigurationService(WorkloadStore workloads) {
        this.workloads = java.util.Objects.requireNonNull(workloads, "workloads");
    }

    public ObjectNode export(boolean includeDisabled) throws Exception {
        ObjectNode root = JSON.createObjectNode();
        root.put("schema", SCHEMA);
        root.put("exported_at", Instant.now().toString());
        root.put("credentials_included", false);
        ArrayNode values = root.putArray("workloads");
        for (WorkloadRecord workload : workloads.list(includeDisabled)) values.add(exportWorkload(workload));
        root.put("count", values.size());
        return root;
    }

    public Plan dryRun(Principal principal, ObjectNode importData, ConflictStrategy strategy) throws Exception {
        java.util.Objects.requireNonNull(principal, "principal");
        java.util.Objects.requireNonNull(strategy, "strategy");
        List<String> errors = new ArrayList<>();
        ArrayNode values = validateEnvelope(importData, errors);
        if (values.size() > MAX_WORKLOADS) return new Plan(values.size(), 0, 0, 0, 0, errors);
        int creates = 0, updates = 0, skips = 0, conflicts = 0;
        Set<String> incomingNames = new HashSet<>();
        for (JsonNode item : values) {
            try {
                ImportWorkload candidate = parse(item);
                workloads.validateServerScope(candidate.serverIds());
                String normalized = candidate.name().toLowerCase(Locale.ROOT);
                if (!incomingNames.add(normalized)) {
                    errors.add("Duplicate workload name in import: " + candidate.name());
                    continue;
                }
                WorkloadRecord existing = workloads.findByName(candidate.name()).orElse(null);
                if (existing == null) {
                    if (!principal.hasGlobalPermission("workloads.create"))
                        errors.add("Missing global permission: workloads.create for " + candidate.name());
                    else creates++;
                    continue;
                }
                conflicts++;
                switch (strategy) {
                    case SKIP -> skips++;
                    case FAIL -> errors.add("Workload name conflict: " + candidate.name());
                    case RENAME -> {
                        if (!principal.hasGlobalPermission("workloads.create"))
                            errors.add("Missing global permission: workloads.create for " + candidate.name());
                        else creates++;
                    }
                    case UPDATE -> {
                        if (!principal.hasGlobalPermission("workloads.update"))
                            errors.add("Missing global permission: workloads.update for " + candidate.name());
                        else updates++;
                    }
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/WorkloadConfigurationService.java:156", e);
                errors.add("Workload validation failed: " + safeMessage(e));
            }
        }
        return new Plan(values.size(), creates, updates, skips, conflicts, errors);
    }

    public ApplyResult apply(Principal principal, ObjectNode importData, ConflictStrategy strategy) throws Exception {
        Plan plan = dryRun(principal, importData, strategy);
        if (!plan.valid())
            return new ApplyResult(
                    "failed", plan.total(), 0, 0, 0, plan.errors().size(), plan.errors());
        ArrayNode values = (ArrayNode) importData.path("workloads");
        List<String> errors = new ArrayList<>();
        int created = 0, updated = 0, skipped = 0, failed = 0;
        for (JsonNode item : values) {
            ImportWorkload candidate = parse(item);
            try {
                // Revalidate immediately before each write so a Server deleted after dry-run cannot create stale scope.
                workloads.validateServerScope(candidate.serverIds());
                WorkloadRecord existing = workloads.findByName(candidate.name()).orElse(null);
                if (existing != null && strategy == ConflictStrategy.SKIP) {
                    skipped++;
                    continue;
                }
                if (existing != null && strategy == ConflictStrategy.FAIL) {
                    failed++;
                    errors.add("Workload name conflict: " + candidate.name());
                    continue;
                }
                String name = candidate.name();
                if (existing != null && strategy == ConflictStrategy.RENAME) {
                    requireGlobal(principal, "workloads.create");
                    name = uniqueName(candidate.name());
                    existing = null;
                }
                long now = Instant.now().getEpochSecond();
                if (existing == null) {
                    requireGlobal(principal, "workloads.create");
                    workloads.create(new WorkloadRecord(
                            importId(candidate.id()),
                            candidate.kind(),
                            name,
                            candidate.permissions(),
                            candidate.teams(),
                            candidate.serverIds(),
                            candidate.enabled(),
                            requiredSubject(principal),
                            now,
                            now,
                            0L));
                    created++;
                } else {
                    requireGlobal(principal, "workloads.update");
                    workloads.update(
                            new WorkloadRecord(
                                    existing.id(),
                                    candidate.kind(),
                                    candidate.name(),
                                    candidate.permissions(),
                                    candidate.teams(),
                                    candidate.serverIds(),
                                    candidate.enabled(),
                                    existing.createdBy(),
                                    existing.createdAt(),
                                    now,
                                    existing.version()),
                            existing.version());
                    updated++;
                }
            } catch (Exception e) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/WorkloadConfigurationService.java:228", e);
                failed++;
                errors.add("Workload apply failed for " + candidate.name() + ": " + safeMessage(e));
            }
        }
        String status =
                failed == 0 ? "completed" : (created + updated + skipped == 0 ? "failed" : "completed_with_errors");
        return new ApplyResult(status, values.size(), created, updated, skipped, failed, errors);
    }

    private static ObjectNode exportWorkload(WorkloadRecord workload) {
        ObjectNode node = JSON.createObjectNode();
        node.put("id", workload.id());
        node.put("kind", workload.kind().name().toLowerCase(Locale.ROOT));
        node.put("name", workload.name());
        ArrayNode permissions = node.putArray("permissions");
        workload.permissions().stream().sorted().forEach(permissions::add);
        scope(node, "all_teams", "teams", workload.teams());
        scope(node, "all_servers", "servers", workload.serverIds());
        node.put("enabled", workload.enabled());
        return node;
    }

    private static void scope(ObjectNode node, String allField, String valuesField, Set<String> values) {
        if (values == null) {
            node.put(allField, true);
            node.putNull(valuesField);
        } else {
            node.put(allField, false);
            ArrayNode array = node.putArray(valuesField);
            values.stream().sorted().forEach(array::add);
        }
    }

    private static ArrayNode validateEnvelope(ObjectNode importData, List<String> errors) {
        if (importData == null) {
            errors.add("import_data is required");
            return JSON.createArrayNode();
        }
        if (!SCHEMA.equals(importData.path("schema").asText())) errors.add("schema must be " + SCHEMA);
        rejectCredentialMaterial(importData, "import_data", errors);
        JsonNode values = importData.get("workloads");
        if (!(values instanceof ArrayNode array)) {
            errors.add("workloads must be an array");
            return JSON.createArrayNode();
        }
        if (array.size() > MAX_WORKLOADS) errors.add("workloads exceeds maximum of " + MAX_WORKLOADS);
        return array;
    }

    private static ImportWorkload parse(JsonNode item) {
        if (item == null || !item.isObject()) throw new IllegalArgumentException("workload item must be an object");
        rejectCredentialMaterial(item, "workload item", null);
        String id = nullableText(item, "id", 64);
        String name = requiredText(item, "name", 512);
        WorkloadKind kind;
        try {
            kind = WorkloadKind.valueOf(
                    requiredText(item, "kind", 32).toUpperCase(Locale.ROOT).replace('-', '_'));
        } catch (IllegalArgumentException e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/configuration/WorkloadConfigurationService.java:289", e);
            throw new IllegalArgumentException("kind must be agent, application, or service_account");
        }
        Set<String> permissions = stringSet(item.get("permissions"), "permissions", 256);
        Set<String> teams = scope(item, "all_teams", "teams");
        Set<String> serverIds = scope(item, "all_servers", "servers");
        boolean enabled = booleanValue(item.get("enabled"), true, "enabled");
        return new ImportWorkload(id, kind, name, permissions, teams, serverIds, enabled);
    }

    private static Set<String> scope(JsonNode item, String allField, String valuesField) {
        boolean hasAll = item.has(allField) && !item.get(allField).isNull();
        boolean all = hasAll && booleanValue(item.get(allField), false, allField);
        boolean hasValues = item.has(valuesField) && !item.get(valuesField).isNull();
        if (all && hasValues) throw new IllegalArgumentException(allField + "=true conflicts with " + valuesField);
        if (all) return null;
        if (hasValues) return stringSet(item.get(valuesField), valuesField, 64);
        return Set.of();
    }

    private static Set<String> stringSet(JsonNode node, String field, int maxLength) {
        if (!(node instanceof ArrayNode array)) throw new IllegalArgumentException(field + " must be an array");
        if (array.size() > MAX_SCOPE_VALUES) throw new IllegalArgumentException(field + " exceeds maximum entries");
        LinkedHashSet<String> result = new LinkedHashSet<>();
        for (JsonNode value : array) {
            if (!value.isTextual()) throw new IllegalArgumentException(field + " must contain only strings");
            String text = value.asText().trim();
            if (text.isEmpty() || text.length() > maxLength)
                throw new IllegalArgumentException("invalid " + field + " value");
            result.add(text);
        }
        return Set.copyOf(result);
    }

    private static boolean booleanValue(JsonNode value, boolean fallback, String field) {
        if (value == null || value.isNull()) return fallback;
        if (!value.isBoolean()) throw new IllegalArgumentException(field + " must be a boolean");
        return value.asBoolean();
    }

    private String importId(String requested) throws Exception {
        if (requested != null) {
            try {
                String id = UUID.fromString(requested).toString();
                if (workloads.get(id).isEmpty()) return id;
            } catch (IllegalArgumentException ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/configuration/WorkloadConfigurationService.java:336",
                        ignored);
            }
        }
        return UUID.randomUUID().toString();
    }

    private String uniqueName(String base) throws Exception {
        Set<String> names = new HashSet<>();
        for (WorkloadRecord value : workloads.list(true)) names.add(value.name().toLowerCase(Locale.ROOT));
        int suffix = 1;
        String candidate = base + "_imported";
        while (names.contains(candidate.toLowerCase(Locale.ROOT))) candidate = base + "_imported_" + suffix++;
        return candidate;
    }

    private static void rejectCredentialMaterial(JsonNode node, String label, List<String> errors) {
        if (node == null || !node.isObject()) return;
        for (String field : List.of(
                "credentials",
                "credential",
                "token",
                "secret",
                "secret_hash",
                "credential_hash",
                "access_token",
                "refresh_token")) {
            if (!node.has(field)) continue;
            String message = label + " must not contain credential material: " + field;
            if (errors == null) throw new IllegalArgumentException(message);
            errors.add(message);
        }
    }

    private static String requiredText(JsonNode node, String field, int max) {
        String value = nullableText(node, field, max);
        if (value == null) throw new IllegalArgumentException(field + " is required");
        return value;
    }

    private static String nullableText(JsonNode node, String field, int max) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) return null;
        if (!value.isTextual()) throw new IllegalArgumentException(field + " must be a string");
        String text = value.asText().trim();
        if (text.isEmpty() || text.length() > max) throw new IllegalArgumentException("invalid " + field);
        return text;
    }

    private static void requireGlobal(Principal principal, String permission) {
        if (principal == null || !principal.hasGlobalPermission(permission))
            throw new SecurityException("Missing global permission: " + permission);
    }

    private static String requiredSubject(Principal principal) {
        if (principal == null
                || principal.subject() == null
                || principal.subject().isBlank())
            throw new IllegalArgumentException("authenticated principal subject is required");
        return principal.subject();
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private record ImportWorkload(
            String id,
            WorkloadKind kind,
            String name,
            Set<String> permissions,
            Set<String> teams,
            Set<String> serverIds,
            boolean enabled) {}
}
