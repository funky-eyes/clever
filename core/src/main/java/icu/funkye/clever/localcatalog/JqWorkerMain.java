package icu.funkye.clever.localcatalog;

import net.thisptr.jackson.jq.JsonQuery;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;

/** Internal process entry point used by {@link JqFilterSandbox}; not a public application mode. */
public final class JqWorkerMain {
    public static final String INTERNAL_ARGUMENT = "--internal-jq-worker";
    private static final ObjectMapper JSON =
            tools.jackson.databind.json.JsonMapper.builderWithJackson2Defaults().build();
    private static final int MAX_FRAME_BYTES = 80 * 1024 * 1024;
    static final int READY_MAGIC = 0x4A515731;
    private static final int CACHE_SIZE = 256;

    private JqWorkerMain() {}

    public static boolean isWorkerInvocation(String[] args) {
        return args != null && args.length == 1 && INTERNAL_ARGUMENT.equals(args[0]);
    }

    public static void main(String[] args) throws Exception {
        if (!isWorkerInvocation(args)) throw new IllegalArgumentException("internal jq worker argument is required");
        run();
    }

    public static void run() throws Exception {
        run(System.in, System.out);
    }

    static void run(InputStream input, OutputStream output) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(input));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(output));
        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {
                return size() > CACHE_SIZE;
            }
        };
        // Worker startup is outside the tenant jq deadline. Warm the jq engine before announcing readiness.
        JsonQuery warmup = JqFilterProgram.compileValidated(".");
        JqFilterProgram.execute(warmup, JSON.nullNode(), ignored -> {});
        out.writeInt(READY_MAGIC);
        out.flush();
        while (true) {
            int length;
            try {
                length = in.readInt();
            } catch (EOFException eof) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:61", eof);
                return;
            }
            if (length <= 0 || length > MAX_FRAME_BYTES) return;
            byte[] frame = in.readNBytes(length);
            if (frame.length != length) return;
            byte[] response = handle(frame, cache);
            if (response.length > MAX_FRAME_BYTES) response = error("output_limit");
            out.writeInt(response.length);
            out.write(response);
            out.flush();
        }
    }

    private static byte[] handle(byte[] frame, Map<String, JsonQuery> cache) {
        try {
            JsonNode request = JSON.readTree(frame);
            if (request == null
                    || !request.isObject()
                    || !request.path("filter").isTextual()) return error("invalid");
            String filter = request.path("filter").asText();
            int maxOutput = request.path("max_output_bytes").asInt(0);
            if (maxOutput < 1024 || maxOutput > 64 * 1024 * 1024) return error("invalid");
            JsonNode input = request.get("input");
            if (input == null) input = JSON.nullNode();
            JqFilterGuard.validate(filter);
            JsonQuery query = cache.get(filter);
            if (query == null) {
                query = JqFilterProgram.compileValidated(filter);
                cache.put(filter, query);
            }
            ArrayNode result = JSON.createArrayNode();
            long[] bytes = {2L};
            JqFilterProgram.execute(query, input, value -> {
                byte[] encoded;
                try {
                    encoded = JSON.writeValueAsBytes(value);
                } catch (Exception e) {
                    icu.funkye.clever.logging.CaughtExceptionLogger.error(
                            "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:100", e);
                    throw new WorkerFailure("execution");
                }
                bytes[0] += encoded.length + (result.isEmpty() ? 0 : 1);
                if (bytes[0] > maxOutput) throw new WorkerFailure("output_limit");
                result.add(value == null ? JSON.nullNode() : value.deepCopy());
            });
            ObjectNode response = JSON.createObjectNode().put("ok", true);
            response.set("result", result);
            byte[] encoded = JSON.writeValueAsBytes(response);
            if (encoded.length > maxOutput + 128) return error("output_limit");
            return encoded;
        } catch (WorkerFailure failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:114", failure);
            return error(failure.code);
        } catch (IllegalArgumentException invalid) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:118", invalid);
            return error("invalid");
        } catch (Throwable failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:122", failure);
            return error("execution");
        }
    }

    private static byte[] error(String code) {
        try {
            return JSON.createObjectNode()
                    .put("ok", false)
                    .put("error", code)
                    .toString()
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable ignored) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java:136", ignored);
            return "{\"ok\":false,\"error\":\"execution\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static final class WorkerFailure extends RuntimeException {
        private final String code;

        private WorkerFailure(String code) {
            super(code, null, false, false);
            this.code = code;
        }
    }
}
