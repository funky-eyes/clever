from pathlib import Path

BASE = Path('.')

def read(path): return (BASE / path).read_text(encoding='utf-8')
def write(path, content):
    p = BASE / path; p.parent.mkdir(parents=True, exist_ok=True); p.write_text(content, encoding='utf-8')
def replace_once(path, old, new):
    text = read(path)
    if old not in text: raise SystemExit(f'anchor missing in {path}: {old[:120]!r}')
    write(path, text.replace(old, new, 1))

write('core/src/test/java/icu/funkye/clever/localcatalog/JqFilterGuardTest.java', r'''package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JqFilterGuardTest {
    @Test
    void rejectsEnvironmentIoModuleAndDebugBuiltins() {
        for (String token : new String[]{"env", "$ENV", "input", "inputs", "input_filename", "input_line_number",
                "$__loc__", "debug", "stderr", "include", "import", "modulemeta"}) {
            assertThatThrownBy(() -> JqFilterGuard.validate(token))
                    .as(token).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("disabled builtin");
        }
    }

    @Test
    void allowsFieldNamesStringLiteralsAndCommentsButScansInterpolation() {
        assertThatCode(() -> JqFilterGuard.validate(".env | .input | {value: \"env input import\"} # env input\n | .safe"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JqFilterGuard.validate("\"value \\(env)\""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disabled builtin");
    }

    @Test
    void rejectsOversizedProgramsBeforeCompilation() {
        assertThatThrownBy(() -> JqFilterGuard.validate(".".repeat(JqFilterGuard.MAX_PROGRAM_CHARS + 1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("maximum program length");
    }
}
''')

write('core/src/test/java/icu/funkye/clever/localcatalog/JqFilterProgramTest.java', r'''package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class JqFilterProgramTest {
    @Test
    void validatesJq16AndPreservesLegacyIdentityAlias() {
        assertThat(JqFilterProgram.validateForStorage(null)).isNull();
        assertThat(JqFilterProgram.validateForStorage("   ")).isNull();
        assertThat(JqFilterProgram.validateForStorage(" $ ")).isEqualTo("$");
        assertThat(JqFilterProgram.validateForStorage(" .items[] | select(.active) | .id "))
                .isEqualTo(".items[] | select(.active) | .id");
        assertThat(JqFilterProgram.validateForStorage(".name | test(\"^a\"; \"i\")"))
                .isEqualTo(".name | test(\"^a\"; \"i\")");
    }

    @Test
    void rejectsInvalidOrDangerousProgramsBeforePersistence() {
        assertThatThrownBy(() -> JqFilterProgram.validateForStorage(".["))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("valid jq 1.6");
        assertThatThrownBy(() -> JqFilterProgram.validateForStorage("env | keys"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("disabled builtin");
    }
}
''')

write('core/src/test/java/icu/funkye/clever/localcatalog/JqFilterSettingsTest.java', r'''package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JqFilterSettingsTest {
    @Test
    void usesBoundedSecureDefaultsAndOverrides() {
        JqFilterSettings defaults = JqFilterSettings.from(Map.of());
        assertThat(defaults.timeout().toMillis()).isEqualTo(2000);
        assertThat(defaults.workers()).isEqualTo(2);
        assertThat(defaults.maxOutputBytes()).isEqualTo(4 * 1024 * 1024);

        Map<String, String> env = new HashMap<>();
        env.put("CLEVER_JQ_FILTER_TIMEOUT_MS", "750");
        env.put("CLEVER_JQ_FILTER_WORKERS", "4");
        env.put("CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", "8192");
        JqFilterSettings configured = JqFilterSettings.from(env);
        assertThat(configured.timeout().toMillis()).isEqualTo(750);
        assertThat(configured.workers()).isEqualTo(4);
        assertThat(configured.maxOutputBytes()).isEqualTo(8192);
    }

    @Test
    void rejectsUnboundedSettings() {
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_TIMEOUT_MS", "0")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_WORKERS", "33")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JqFilterSettings.from(Map.of("CLEVER_JQ_FILTER_MAX_OUTPUT_BYTES", "999")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
''')

write('core/src/test/java/icu/funkye/clever/localcatalog/JqFilterSandboxTest.java', r'''package icu.funkye.clever.localcatalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class JqFilterSandboxTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void executesFullJqAndRegexInAnIsolatedWorker() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 2, 1024 * 1024), 1024 * 1024)) {
            var input = JSON.readTree("{\"data\":{\"items\":[{\"id\":1},{\"id\":2}]},\"name\":\"Alice\"}");
            assertThat(sandbox.apply(input, ".data.items[].id")).isEqualTo(JSON.readTree("[1,2]"));
            assertThat(sandbox.apply(input, ".name | test(\"^a\"; \"i\")")).isEqualTo(JSON.readTree("[true]"));
            assertThat(sandbox.apply(input, "$ ")).isEqualTo(input);
            assertThat(sandbox.apply(input, null)).isEqualTo(input);
        }
    }

    @Test
    void enforcesOutputLimitWithoutReturningPartialData() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024), 1024 * 1024)) {
            var input = JSON.createObjectNode().put("payload", "x".repeat(8192));
            assertThatThrownBy(() -> sandbox.apply(input, ".payload"))
                    .isInstanceOf(JqFilterSandbox.OutputLimitException.class)
                    .hasMessageContaining("configured limit");
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":7}"), ".ok")).isEqualTo(JSON.readTree("[7]"));
        }
    }

    @Test
    void killsTimedOutWorkerAndRecoversWithReplacement() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofMillis(300), 1, 1024 * 1024), 1024 * 1024)) {
            assertThat(sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm")).isEqualTo(JSON.readTree("[1]"));
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"),
                    "reduce range(0; 1000000000) as $i (0; . + $i)"))
                    .isInstanceOf(JqFilterSandbox.TimeoutException.class);
            assertThat(sandbox.apply(JSON.readTree("{\"ok\":9}"), ".ok")).isEqualTo(JSON.readTree("[9]"));
        }
    }

    @Test
    void refusesToQueueWhenAllWorkersAreLeased() throws Exception {
        try (JqFilterSandbox sandbox = new JqFilterSandbox(new JqFilterSettings(Duration.ofSeconds(3), 1, 1024 * 1024), 1024 * 1024)) {
            sandbox.apply(JSON.readTree("{\"warm\":1}"), ".warm");
            CompletableFuture<Throwable> first = CompletableFuture.supplyAsync(() -> {
                try {
                    sandbox.apply(JSON.readTree("{}"), "reduce range(0; 1000000000) as $i (0; . + $i)");
                    return null;
                } catch (Throwable failure) { return failure; }
            });
            Thread.sleep(100);
            assertThatThrownBy(() -> sandbox.apply(JSON.readTree("{}"), "."))
                    .isInstanceOf(JqFilterSandbox.BusyException.class);
            assertThat(first.get(5, TimeUnit.SECONDS)).isInstanceOf(JqFilterSandbox.TimeoutException.class);
        }
    }
}
''')

path = 'core/src/test/java/icu/funkye/clever/localcatalog/LocalToolExecutorTest.java'
insert = r'''
    @Test
    void appliesJqResponseFilterAsContextForgeCompatibleOutputList() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/jq", exchange -> {
            byte[] response = "{\"items\":[{\"id\":3},{\"id\":5}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            LocalToolRecord base = tool("http://127.0.0.1:" + port + "/jq",
                    "http://127.0.0.1:" + port, "/jq", JSON.createObjectNode(), JSON.createObjectNode(),
                    JSON.createArrayNode().add("127.0.0.1:" + port), JSON.createArrayNode(), JSON.createArrayNode());
            LocalToolRecord filtered = withJsonPathFilter(base, ".items[].id");
            try (LocalToolExecutor executor = executor()) {
                var result = executor.execute(filtered, JSON.createObjectNode());
                assertThat(result.path("structuredContent")).isEqualTo(JSON.readTree("[3,5]"));
                assertThat(result.path("content").get(0).path("text").asText()).isEqualTo("[3,5]");
            }
            try (LocalToolExecutor executor = executor()) {
                var legacy = executor.execute(withJsonPathFilter(base, "$"), JSON.createObjectNode());
                assertThat(legacy.path("structuredContent").path("items").size()).isEqualTo(2);
            }
        } finally {
            server.stop(0);
        }
    }

'''
replace_once(path, '    private static LocalToolExecutor executor() {\n', insert + '    private static LocalToolExecutor executor() {\n')
helper = r'''
    private static LocalToolRecord withJsonPathFilter(LocalToolRecord tool, String filter) {
        return new LocalToolRecord(tool.id(), tool.name(), tool.displayName(), tool.url(), tool.requestType(),
                tool.description(), tool.headers(), tool.inputSchema(), tool.outputSchema(), tool.annotations(),
                filter, tool.tags(), tool.authType(), tool.authConfig(), tool.rateLimit(),
                tool.timeoutMs(), tool.baseUrl(), tool.pathTemplate(), tool.queryMapping(), tool.headerMapping(),
                tool.cookieMapping(), tool.bodyMode(), tool.bodyArgument(), tool.bodyContentType(),
                tool.exposePassthrough(), tool.allowlist(), tool.pluginChainPre(), tool.pluginChainPost(),
                tool.enabled(), tool.visibility(), tool.teamId(), tool.ownerId(), tool.createdAt(),
                tool.updatedAt(), tool.version());
    }

'''
replace_once(path, '    private static LocalToolRecord withOutputSchema(LocalToolRecord tool,\n', helper + '    private static LocalToolRecord withOutputSchema(LocalToolRecord tool,\n')
