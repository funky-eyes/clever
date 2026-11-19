package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.List;

/** Public, reflection-free facade over Clever's bounded Native-Image-safe JSON Schema engine. */
public final class BoundedJsonSchemaValidator {
    private final JsonSchemaOutputValidator delegate = new JsonSchemaOutputValidator();

    public Validation validateSchema(JsonNode schema) {
        return convert(delegate.validateSchema(schema));
    }

    public Validation validate(JsonNode schema, JsonNode value) {
        return convert(delegate.validate(schema, value));
    }

    private static Validation convert(JsonSchemaOutputValidator.Result result) {
        return new Validation(
                result.valid(),
                result.violations().stream()
                        .map(v -> new Violation(v.path(), v.keyword(), v.message()))
                        .toList());
    }

    public record Violation(String path, String keyword, String message) {}

    public record Validation(boolean valid, List<Violation> violations) {
        public Validation {
            violations = List.copyOf(violations == null ? List.of() : violations);
        }

        public String summary() {
            if (valid) return "valid";
            if (violations.isEmpty()) return "value does not satisfy schema";
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < violations.size(); i++) {
                if (i > 0) out.append("; ");
                Violation v = violations.get(i);
                out.append(v.path())
                        .append(" [")
                        .append(v.keyword())
                        .append("]: ")
                        .append(v.message());
            }
            return out.toString();
        }
    }
}
