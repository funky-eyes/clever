from pathlib import Path

BASE = Path('.')


def read(path):
    return (BASE / path).read_text(encoding='utf-8')


def write(path, content):
    p = BASE / path
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(content, encoding='utf-8')


def replace_once(path, old, new):
    text = read(path)
    if text.count(old) != 1:
        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')
    write(path, text.replace(old, new, 1))


def remove_java_method(path, marker):
    text = read(path)
    start = text.find(marker)
    if start < 0:
        raise SystemExit(f'method marker not found in {path}: {marker}')
    brace = text.find('{', start)
    if brace < 0:
        raise SystemExit(f'opening brace not found in {path}: {marker}')
    depth = 0
    i = brace
    state = 'code'
    while i < len(text):
        ch = text[i]
        nxt = text[i + 1] if i + 1 < len(text) else ''
        if state == 'code':
            if ch == '"': state = 'string'
            elif ch == "'": state = 'char'
            elif ch == '/' and nxt == '/': state = 'line'; i += 1
            elif ch == '/' and nxt == '*': state = 'block'; i += 1
            elif ch == '{': depth += 1
            elif ch == '}':
                depth -= 1
                if depth == 0:
                    end = i + 1
                    while end < len(text) and text[end] in ' \t': end += 1
                    if end < len(text) and text[end] == '\r': end += 1
                    if end < len(text) and text[end] == '\n': end += 1
                    write(path, text[:start] + text[end:])
                    return
        elif state == 'string':
            if ch == '\\': i += 1
            elif ch == '"': state = 'code'
        elif state == 'char':
            if ch == '\\': i += 1
            elif ch == "'": state = 'code'
        elif state == 'line':
            if ch == '\n': state = 'code'
        elif state == 'block':
            if ch == '*' and nxt == '/': state = 'code'; i += 1
        i += 1
    raise SystemExit(f'unterminated method in {path}: {marker}')


write('core/src/main/java/icu/funkye/clever/localcatalog/JqFilterGuard.java', r'''package icu.funkye.clever.localcatalog;

import java.util.Set;

/** Static deny-list guard for tenant-controlled jq programs. */
public final class JqFilterGuard {
    static final int MAX_PROGRAM_CHARS = 16 * 1024;
    private static final Set<String> DENIED = Set.of(
            "env", "$ENV", "input", "inputs", "input_filename", "input_line_number",
            "$__loc__", "debug", "stderr", "include", "import", "modulemeta");

    private JqFilterGuard() {}

    public static void validate(String program) {
        if (program == null || program.isBlank()) return;
        if (program.length() > MAX_PROGRAM_CHARS) {
            throw new IllegalArgumentException("jq filter exceeds the maximum program length");
        }
        int end = scanCode(program, 0, false);
        if (end != program.length()) throw new IllegalArgumentException("jq filter is malformed");
    }

    private static int scanCode(String source, int index, boolean stopAtRightParen) {
        while (index < source.length()) {
            char ch = source.charAt(index);
            if (ch == '#') {
                while (index < source.length() && source.charAt(index) != '\n') index++;
                continue;
            }
            if (ch == '"') {
                index = scanString(source, index + 1);
                continue;
            }
            if (ch == '(') {
                index = scanCode(source, index + 1, true);
                continue;
            }
            if (ch == ')') {
                if (!stopAtRightParen) throw new IllegalArgumentException("jq filter has an unmatched ')'");
                return index + 1;
            }
            if (ch == '$') {
                int end = index + 1;
                while (end < source.length() && isIdentifierPart(source.charAt(end))) end++;
                if (end > index + 1) reject(source.substring(index, end));
                index = end;
                continue;
            }
            if (isIdentifierStart(ch)) {
                int end = index + 1;
                while (end < source.length() && isIdentifierPart(source.charAt(end))) end++;
                if (!(index > 0 && source.charAt(index - 1) == '.')) reject(source.substring(index, end));
                index = end;
                continue;
            }
            index++;
        }
        if (stopAtRightParen) throw new IllegalArgumentException("jq filter has an unterminated interpolation or group");
        return index;
    }

    private static int scanString(String source, int index) {
        while (index < source.length()) {
            char ch = source.charAt(index);
            if (ch == '"') return index + 1;
            if (ch == '\\') {
                if (index + 1 >= source.length()) throw new IllegalArgumentException("jq filter has an unterminated string escape");
                if (source.charAt(index + 1) == '(') {
                    index = scanCode(source, index + 2, true);
                } else {
                    index += 2;
                }
                continue;
            }
            index++;
        }
        throw new IllegalArgumentException("jq filter has an unterminated string");
    }

    private static void reject(String token) {
        if (DENIED.contains(token)) throw new IllegalArgumentException("jq filter uses a disabled builtin");
    }

    private static boolean isIdentifierStart(char ch) {
        return Character.isLetter(ch) || ch == '_';
    }

    private static boolean isIdentifierPart(char ch) {
        return Character.isLetterOrDigit(ch) || ch == '_';
    }
}
''')

write('core/src/main/java/icu/funkye/clever/localcatalog/JqFilterProgram.java', r'''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import java.util.function.Consumer;
import net.thisptr.jackson.jq.BuiltinFunctionLoader;
import net.thisptr.jackson.jq.JsonQuery;
import net.thisptr.jackson.jq.Scope;
import net.thisptr.jackson.jq.Versions;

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
''')

write('core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSettings.java', r'''package icu.funkye.clever.localcatalog;

import java.time.Duration;
import java.util.Map;

/** Bounded resource settings for isolated jq response filtering. */
public record JqFilterSettings(Duration timeout, int workers, int maxOutputBytes) {
    public JqFilterSettings {
        if (timeout == null || timeout.isZero() || timeout.isNegative() || timeout.compareTo(Duration.ofSeconds(60)) > 0) {
            throw new IllegalArgumentException("jq filter timeout must be > 0 and <= 60 seconds");
        }
        if (workers < 1 || workers > 32) throw new IllegalArgumentException("jq filter workers must be between 1 and 32");
        if (maxOutputBytes < 1024 || maxOutputBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("jq filter max output bytes must be between 1 KiB and 64 MiB");
        }
    }

    public static JqFilterSettings fromSystem() { return from(System.getenv()); }

    static JqFilterSettings from(Map<String, String> env) {
        long timeoutMs = number(env, "CLEVER_JQ_FILTER_TIMEOUT_MS", 2000);
        int workers = Math.toIntExact(number(env, "CLEVER_JQ_FILTER_WORKERS", 2));
        int maxOutput = Math.toIntExact(number(env, "CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", 4L * 1024 * 1024));
        return new JqFilterSettings(Duration.ofMillis(timeoutMs), workers, maxOutput);
    }

    private static long number(Map<String, String> env, String key, long fallback) {
        String raw = env.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Long.parseLong(raw.trim()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(key + " must be an integer", e); }
    }
}
''')

write('core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java', r'''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import net.thisptr.jackson.jq.JsonQuery;

/** Internal process entry point used by {@link JqFilterSandbox}; not a public application mode. */
public final class JqWorkerMain {
    public static final String INTERNAL_ARGUMENT = "--internal-jq-worker";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_FRAME_BYTES = 80 * 1024 * 1024;
    private static final int CACHE_SIZE = 256;

    private JqWorkerMain() {}

    public static boolean isWorkerInvocation(String[] args) {
        return args != null && args.length == 1 && INTERNAL_ARGUMENT.equals(args[0]);
    }

    public static void main(String[] args) throws Exception {
        if (!isWorkerInvocation(args)) throw new IllegalArgumentException("internal jq worker argument is required");
        run();
    }

    public static void run() throws Exception { run(System.in, System.out); }

    static void run(InputStream input, OutputStream output) throws Exception {
        DataInputStream in = new DataInputStream(new BufferedInputStream(input));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(output));
        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {
                return size() > CACHE_SIZE;
            }
        };
        while (true) {
            int length;
            try { length = in.readInt(); }
            catch (EOFException eof) { return; }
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
            if (request == null || !request.isObject() || !request.path("filter").isTextual()) return error("invalid");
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
                try { encoded = JSON.writeValueAsBytes(value); }
                catch (Exception e) { throw new WorkerFailure("execution"); }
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
            return error(failure.code);
        } catch (IllegalArgumentException invalid) {
            return error("invalid");
        } catch (Throwable failure) {
            return error("execution");
        }
    }

    private static byte[] error(String code) {
        try { return JSON.createObjectNode().put("ok", false).put("error", code).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8); }
        catch (Throwable ignored) { return "{\"ok\":false,\"error\":\"execution\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8); }
    }

    private static final class WorkerFailure extends RuntimeException {
        private final String code;
        private WorkerFailure(String code) { super(code, null, false, false); this.code = code; }
    }
}
''')

write('core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java', r'''package icu.funkye.clever.localcatalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Hard process isolation for attacker-controlled jq filters. */
public final class JqFilterSandbox implements AutoCloseable {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;
    private final JqFilterSettings settings;
    private final int maxInputBytes;
    private final Semaphore permits;
    private final ConcurrentLinkedQueue<Worker> idle = new ConcurrentLinkedQueue<>();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();

    public JqFilterSandbox(JqFilterSettings settings, int maxInputBytes) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        if (maxInputBytes <= 0 || maxInputBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("jq filter max input bytes must be between 1 byte and 64 MiB");
        }
        this.maxInputBytes = maxInputBytes;
        this.permits = new Semaphore(settings.workers(), true);
    }

    public JsonNode apply(JsonNode input, String rawProgram) throws BusyException, TimeoutException,
            OutputLimitException, JqExecutionException {
        String program = JqFilterProgram.normalize(rawProgram);
        if (program == null || "$".equals(program)) return input == null ? JSON.nullNode() : input.deepCopy();
        JqFilterGuard.validate(program);
        if (closed.get()) throw new JqExecutionException("jq filter sandbox is closed");
        if (!permits.tryAcquire()) throw new BusyException();
        Worker worker = null;
        boolean reusable = false;
        try {
            worker = idle.poll();
            if (worker == null || !worker.alive()) {
                if (worker != null) worker.destroy();
                worker = Worker.start();
            }
            Worker leased = worker;
            Future<JsonNode> future = io.submit(() -> leased.invoke(program, input, maxInputBytes, settings.maxOutputBytes()));
            try {
                JsonNode result = future.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
                reusable = true;
                return result;
            } catch (java.util.concurrent.TimeoutException timeout) {
                future.cancel(true);
                worker.destroy();
                worker = null;
                throw new TimeoutException("jq filter execution exceeded its deadline");
            } catch (java.util.concurrent.ExecutionException failure) {
                Throwable cause = failure.getCause();
                if (cause instanceof OutputLimitException outputLimit) throw outputLimit;
                if (cause instanceof JqExecutionException jqFailure) throw jqFailure;
                throw new JqExecutionException("jq filter worker failed");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                worker.destroy();
                worker = null;
                throw new JqExecutionException("jq filter execution was interrupted");
            }
        } catch (BusyException | TimeoutException | OutputLimitException | JqExecutionException known) {
            throw known;
        } catch (Exception failure) {
            if (worker != null) worker.destroy();
            worker = null;
            throw new JqExecutionException("jq filter worker failed");
        } finally {
            if (worker != null) {
                if (reusable && !closed.get() && worker.alive()) idle.offer(worker);
                else worker.destroy();
            }
            permits.release();
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        Worker worker;
        while ((worker = idle.poll()) != null) worker.destroy();
        io.shutdownNow();
    }

    public static final class BusyException extends Exception {
        private BusyException() { super("jq filter workers are busy", null, false, false); }
    }
    public static final class TimeoutException extends Exception {
        private TimeoutException(String message) { super(message, null, false, false); }
    }
    public static final class OutputLimitException extends Exception {
        private OutputLimitException() { super("jq filter output exceeds the configured limit", null, false, false); }
    }
    public static final class JqExecutionException extends Exception {
        private JqExecutionException(String message) { super(message, null, false, false); }
    }

    private static final class Worker {
        private final Process process;
        private final DataInputStream input;
        private final DataOutputStream output;

        private Worker(Process process) {
            this.process = process;
            this.input = new DataInputStream(new BufferedInputStream(process.getInputStream()));
            this.output = new DataOutputStream(new BufferedOutputStream(process.getOutputStream()));
        }

        static Worker start() throws Exception {
            ProcessBuilder builder = new ProcessBuilder(command());
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            return new Worker(builder.start());
        }

        JsonNode invoke(String filter, JsonNode value, int maxInputBytes, int maxOutputBytes) throws Exception {
            byte[] inputBytes = JSON.writeValueAsBytes(value == null ? JSON.nullNode() : value);
            if (inputBytes.length > maxInputBytes) throw new OutputLimitException();
            ObjectNode request = JSON.createObjectNode().put("filter", filter).put("max_output_bytes", maxOutputBytes);
            request.set("input", value == null ? JSON.nullNode() : value);
            byte[] frame = JSON.writeValueAsBytes(request);
            if (frame.length > maxInputBytes + JqFilterGuard.MAX_PROGRAM_CHARS + RESPONSE_OVERHEAD_BYTES) {
                throw new OutputLimitException();
            }
            output.writeInt(frame.length);
            output.write(frame);
            output.flush();
            int length = input.readInt();
            if (length <= 0 || length > maxOutputBytes + RESPONSE_OVERHEAD_BYTES) {
                throw new JqExecutionException("jq filter worker returned an invalid frame");
            }
            byte[] responseBytes = input.readNBytes(length);
            if (responseBytes.length != length) throw new JqExecutionException("jq filter worker closed unexpectedly");
            JsonNode response = JSON.readTree(responseBytes);
            if (response == null || !response.isObject()) throw new JqExecutionException("jq filter worker returned an invalid response");
            if (!response.path("ok").asBoolean(false)) {
                String code = response.path("error").asText("execution");
                if ("output_limit".equals(code)) throw new OutputLimitException();
                throw new JqExecutionException("jq filter worker rejected the program");
            }
            JsonNode result = response.get("result");
            if (result == null || !result.isArray()) throw new JqExecutionException("jq filter worker returned an invalid result");
            return result.deepCopy();
        }

        boolean alive() { return process.isAlive(); }

        void destroy() {
            try { output.close(); } catch (Exception ignored) { }
            try { input.close(); } catch (Exception ignored) { }
            process.destroyForcibly();
        }

        private static List<String> command() {
            if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
                String executable = ProcessHandle.current().info().command().orElseGet(() -> {
                    Path proc = Path.of("/proc/self/exe");
                    try { return Files.readSymbolicLink(proc).toString(); }
                    catch (Exception e) { throw new IllegalStateException("Cannot resolve native executable for jq worker", e); }
                });
                return List.of(executable, JqWorkerMain.INTERNAL_ARGUMENT);
            }
            String java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java").toString();
            String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
            List<String> command = new ArrayList<>();
            command.add(java);
            command.add("-Xms16m");
            command.add("-Xmx64m");
            command.add("-XX:+ExitOnOutOfMemoryError");
            command.add("-cp");
            command.add(classpath);
            command.add(JqWorkerMain.class.getName());
            command.add(JqWorkerMain.INTERNAL_ARGUMENT);
            return List.copyOf(command);
        }

        private static boolean isWindows() {
            return System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win");
        }
    }
}
''')

replace_once('pom.xml',
             '    <jackson.version>2.20.0</jackson.version>\n',
             '    <jackson.version>2.20.0</jackson.version>\n    <jackson-jq.version>1.6.2</jackson-jq.version>\n')
replace_once('dependencies/pom.xml',
             '      <dependency><groupId>com.fasterxml.jackson.dataformat</groupId><artifactId>jackson-dataformat-yaml</artifactId><version>${jackson.version}</version></dependency>\n',
             '      <dependency><groupId>com.fasterxml.jackson.dataformat</groupId><artifactId>jackson-dataformat-yaml</artifactId><version>${jackson.version}</version></dependency>\n      <dependency><groupId>net.thisptr</groupId><artifactId>jackson-jq</artifactId><version>${jackson-jq.version}</version></dependency>\n')
replace_once('core/pom.xml',
             '    <dependency><groupId>com.fasterxml.jackson.dataformat</groupId><artifactId>jackson-dataformat-yaml</artifactId></dependency>\n',
             '    <dependency><groupId>com.fasterxml.jackson.dataformat</groupId><artifactId>jackson-dataformat-yaml</artifactId></dependency>\n    <dependency><groupId>net.thisptr</groupId><artifactId>jackson-jq</artifactId></dependency>\n')

replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java',
             'public final class LocalToolExecutor {',
             'public final class LocalToolExecutor implements AutoCloseable {')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java',
             '    private final PlatformRuntimeMetrics metrics;\n    private final JsonSchemaOutputValidator outputValidator = new JsonSchemaOutputValidator();\n',
             '    private final PlatformRuntimeMetrics metrics;\n    private final JqFilterSandbox jqFilters;\n    private final JsonSchemaOutputValidator outputValidator = new JsonSchemaOutputValidator();\n')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java',
             '''    LocalToolExecutor(HttpClient client, Duration defaultTimeout, int maxRequestBytes, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, LocalToolOAuthTokenProvider oauthTokens,
                      PlatformRuntimeMetrics metrics) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.defaultTimeout = java.util.Objects.requireNonNull(defaultTimeout, "defaultTimeout");
        if (maxRequestBytes <= 0) throw new IllegalArgumentException("maxRequestBytes must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("maxResponseBytes must be positive");
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.oauthTokens = oauthTokens;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
    }
''',
             '''    LocalToolExecutor(HttpClient client, Duration defaultTimeout, int maxRequestBytes, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, LocalToolOAuthTokenProvider oauthTokens,
                      PlatformRuntimeMetrics metrics) {
        this(client, defaultTimeout, maxRequestBytes, maxResponseBytes, targetPolicy, oauthTokens, metrics,
                new JqFilterSandbox(JqFilterSettings.fromSystem(), maxResponseBytes));
    }

    LocalToolExecutor(HttpClient client, Duration defaultTimeout, int maxRequestBytes, int maxResponseBytes,
                      UpstreamTargetPolicy targetPolicy, LocalToolOAuthTokenProvider oauthTokens,
                      PlatformRuntimeMetrics metrics, JqFilterSandbox jqFilters) {
        this.client = java.util.Objects.requireNonNull(client, "client");
        this.defaultTimeout = java.util.Objects.requireNonNull(defaultTimeout, "defaultTimeout");
        if (maxRequestBytes <= 0) throw new IllegalArgumentException("maxRequestBytes must be positive");
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("maxResponseBytes must be positive");
        this.maxRequestBytes = maxRequestBytes;
        this.maxResponseBytes = maxResponseBytes;
        this.targetPolicy = java.util.Objects.requireNonNull(targetPolicy, "targetPolicy");
        this.oauthTokens = oauthTokens;
        this.metrics = java.util.Objects.requireNonNull(metrics, "metrics");
        this.jqFilters = java.util.Objects.requireNonNull(jqFilters, "jqFilters");
    }

    @Override
    public void close() { jqFilters.close(); }
''')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java',
             '        JsonNode parsed = parseBody(body, mediaType);\n        JsonNode selected = applySimpleJsonPath(parsed, tool.jsonPathFilter());\n',
             '''        JsonNode parsed = parseBody(body, mediaType);
        JsonNode selected;
        try {
            selected = jqFilters.apply(parsed, tool.jsonPathFilter());
        } catch (JqFilterSandbox.BusyException e) {
            throw new McpServiceException(-32001, "Local Tool response filter capacity is exhausted");
        } catch (JqFilterSandbox.TimeoutException e) {
            throw new McpServiceException(-32001, "Local Tool response filter timed out");
        } catch (JqFilterSandbox.OutputLimitException e) {
            throw new McpServiceException(-32001, "Local Tool response filter output exceeds its configured limit");
        } catch (JqFilterSandbox.JqExecutionException e) {
            throw new McpServiceException(-32603, "Local Tool response filter failed");
        }
''')
remove_java_method('core/src/main/java/icu/funkye/clever/localcatalog/LocalToolExecutor.java',
                   '    private static JsonNode applySimpleJsonPath')

replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java',
             '        ArrayNode pluginChainPost = arrayOrEmpty(body.get("plugin_chain_post"));\n        validatePassthrough(url, baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,\n',
             '        ArrayNode pluginChainPost = arrayOrEmpty(body.get("plugin_chain_post"));\n        String jsonPathFilter = JqFilterProgram.validateForStorage(nullableText(body, "jsonpath_filter"));\n        validatePassthrough(url, baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,\n')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java',
             '                extensionMetadata, nullableText(body, "jsonpath_filter"), arrayOrEmpty(body.get("tags")), nullableText(body, "auth_type"),\n',
             '                extensionMetadata, jsonPathFilter, arrayOrEmpty(body.get("tags")), nullableText(body, "auth_type"),\n')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java',
             '        Long timeout = hasAny(body, "timeout_ms", "timeout") ? nullableLong(first(body, "timeout_ms", "timeout")) : existing.timeoutMs();\n        validatePassthrough(url, baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,\n',
             '        Long timeout = hasAny(body, "timeout_ms", "timeout") ? nullableLong(first(body, "timeout_ms", "timeout")) : existing.timeoutMs();\n        String jsonPathFilter = body.has("jsonpath_filter")\n                ? JqFilterProgram.validateForStorage(nullableText(body, "jsonpath_filter")) : existing.jsonPathFilter();\n        validatePassthrough(url, baseUrl, pathTemplate, queryMapping, headerMapping, cookieMapping,\n')
replace_once('core/src/main/java/icu/funkye/clever/localcatalog/LocalCatalogManagementApi.java',
             '                body.has("jsonpath_filter") ? nullableText(body, "jsonpath_filter") : existing.jsonPathFilter(),\n',
             '                jsonPathFilter,\n')

replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
             'import icu.funkye.clever.localcatalog.LocalToolExecutor;\n',
             'import icu.funkye.clever.localcatalog.LocalToolExecutor;\nimport icu.funkye.clever.localcatalog.JqWorkerMain;\n')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
             '    public static void main(String[] args) throws Exception {\n        CleverConfig config = CleverConfig.fromSystem();\n',
             '    public static void main(String[] args) throws Exception {\n        if (JqWorkerMain.isWorkerInvocation(args)) { JqWorkerMain.run(); return; }\n        CleverConfig config = CleverConfig.fromSystem();\n')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
             '            appBridgeCleanup.close();\n            pluginPipeline.close();\n            try { server.close(); } finally {\n',
             '            appBridgeCleanup.close();\n            if (localToolExecutor != null) localToolExecutor.close();\n            pluginPipeline.close();\n            try { server.close(); } finally {\n')
replace_once('core/src/main/java/icu/funkye/clever/CleverApplication.java',
             '            appBridgeCleanup.close();\n            pluginPipeline.close();\n            try { server.close(); } finally {\n',
             '            appBridgeCleanup.close();\n            if (localToolExecutor != null) localToolExecutor.close();\n            pluginPipeline.close();\n            try { server.close(); } finally {\n')
