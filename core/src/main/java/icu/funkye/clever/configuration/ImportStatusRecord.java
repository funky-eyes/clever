package icu.funkye.clever.configuration;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/** Durable, replica-independent status for a configuration import operation. */
public record ImportStatusRecord(
        String importId,
        String subjectId,
        String status,
        boolean dryRun,
        String conflictStrategy,
        int total,
        int processed,
        int created,
        int updated,
        int skipped,
        int failed,
        List<String> errors,
        List<String> warnings,
        long startedAt,
        long updatedAt,
        Long completedAt) {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();

    public ImportStatusRecord {
        if (importId == null || importId.isBlank()) throw new IllegalArgumentException("import id is required");
        if (subjectId == null || subjectId.isBlank()) throw new IllegalArgumentException("subject id is required");
        if (status == null || status.isBlank()) throw new IllegalArgumentException("status is required");
        conflictStrategy = conflictStrategy == null || conflictStrategy.isBlank() ? "update" : conflictStrategy;
        errors = List.copyOf(errors == null ? List.of() : errors);
        warnings = List.copyOf(warnings == null ? List.of() : warnings);
    }

    public ObjectNode toJson() {
        ObjectNode root = JSON.createObjectNode();
        root.put("import_id", importId);
        root.put("status", status);
        root.put("dry_run", dryRun);
        root.put("conflict_strategy", conflictStrategy);
        ObjectNode progress = root.putObject("progress");
        progress.put("total", total);
        progress.put("processed", processed);
        progress.put("created", created);
        progress.put("updated", updated);
        progress.put("skipped", skipped);
        progress.put("failed", failed);
        ArrayNode errorArray = root.putArray("errors");
        errors.forEach(errorArray::add);
        ArrayNode warningArray = root.putArray("warnings");
        warnings.forEach(warningArray::add);
        root.put("started_at", java.time.Instant.ofEpochMilli(startedAt).toString());
        root.put("updated_at", java.time.Instant.ofEpochMilli(updatedAt).toString());
        if (completedAt == null) root.putNull("completed_at");
        else
            root.put("completed_at", java.time.Instant.ofEpochMilli(completedAt).toString());
        return root;
    }
}
