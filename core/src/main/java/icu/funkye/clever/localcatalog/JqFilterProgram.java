package icu.funkye.clever.localcatalog;

import net.thisptr.jackson.jq.BuiltinFunctionLoader;
import net.thisptr.jackson.jq.JsonQuery;
import net.thisptr.jackson.jq.Scope;
import net.thisptr.jackson.jq.Versions;
import tools.jackson.databind.JsonNode;

import java.util.Objects;
import java.util.function.Consumer;

/** Compile/execute boundary shared by management validation and isolated jq workers. */
public final class JqFilterProgram {
    private static final Scope ROOT = createRootScope();

    private JqFilterProgram() {}

    public static String validateForStorage(String raw) {
        String program = normalize(raw);
        if (program == null || "$".equals(program)) return program;
        JqFilterGuard.validate(program);
        compileValidated(program);
        return program;
    }

    static String normalize(String raw) {
        if (raw == null) return null;
        String value = raw.strip();
        return value.isEmpty() ? null : value;
    }

    static JsonQuery compileValidated(String program) {
        Objects.requireNonNull(program, "program");
        try {
            return JsonQuery.compile(program, Versions.JQ_1_6);
        } catch (Exception e) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterProgram.java:36", e);
            throw new IllegalArgumentException("jq filter is not a valid jq 1.6 program", e);
        }
    }

    static void execute(JsonQuery query, JsonNode input, Consumer<JsonNode> output) throws Exception {
        query.apply(Scope.newChildScope(ROOT), input, output::accept);
    }

    private static Scope createRootScope() {
        Scope root = Scope.newEmptyScope();
        BuiltinFunctionLoader.getInstance().loadFunctions(Versions.JQ_1_6, root);
        return root;
    }
}
