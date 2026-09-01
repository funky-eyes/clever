from pathlib import Path
import sys

root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path.cwd()


def replace_once(relative, old, new, label):
    path = root / relative
    text = path.read_text(encoding='utf-8')
    count = text.count(old)
    if count != 1:
        raise SystemExit(f'{label}: expected exactly one anchor in {relative}, found {count}')
    path.write_text(text.replace(old, new, 1), encoding='utf-8')


replace_once(
    'core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java',
    '    private static final int CACHE_SIZE = 256;\n',
    '    static final int READY_MAGIC = 0x4A515731;\n    private static final int CACHE_SIZE = 256;\n',
    'worker readiness magic')

replace_once(
    'core/src/main/java/icu/funkye/clever/localcatalog/JqWorkerMain.java',
    '''        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {\n            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {\n                return size() > CACHE_SIZE;\n            }\n        };\n        while (true) {\n''',
    '''        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {\n            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {\n                return size() > CACHE_SIZE;\n            }\n        };\n        // Worker startup is outside the tenant jq deadline. Warm the jq engine before announcing readiness.\n        JsonQuery warmup = JqFilterProgram.compileValidated(".");\n        JqFilterProgram.execute(warmup, JSON.nullNode(), ignored -> { });\n        out.writeInt(READY_MAGIC);\n        out.flush();\n        while (true) {\n''',
    'worker readiness handshake')

replace_once(
    'core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java',
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;\n',
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;\n    private static final Duration WORKER_STARTUP_TIMEOUT = Duration.ofSeconds(5);\n',
    'worker startup timeout')

replace_once(
    'core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java',
    '                worker = Worker.start();\n',
    '                worker = Worker.start(io, WORKER_STARTUP_TIMEOUT);\n',
    'worker startup call')

replace_once(
    'core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java',
    '''        static Worker start() throws Exception {\n            ProcessBuilder builder = new ProcessBuilder(command());\n            builder.environment().clear();\n            builder.redirectError(ProcessBuilder.Redirect.DISCARD);\n            return new Worker(builder.start());\n        }\n''',
    '''        static Worker start(ExecutorService io, Duration startupTimeout) throws Exception {\n            ProcessBuilder builder = new ProcessBuilder(command());\n            builder.environment().clear();\n            builder.redirectError(ProcessBuilder.Redirect.DISCARD);\n            Worker worker = new Worker(builder.start());\n            Future<Integer> ready = io.submit(worker.input::readInt);\n            try {\n                int magic = ready.get(startupTimeout.toMillis(), TimeUnit.MILLISECONDS);\n                if (magic != JqWorkerMain.READY_MAGIC) {\n                    worker.destroy();\n                    throw new JqExecutionException("jq filter worker returned an invalid startup frame");\n                }\n                return worker;\n            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failure) {\n                ready.cancel(true);\n                worker.destroy();\n                throw new JqExecutionException("jq filter worker failed to start");\n            } catch (InterruptedException interrupted) {\n                ready.cancel(true);\n                worker.destroy();\n                Thread.currentThread().interrupt();\n                throw new JqExecutionException("jq filter worker startup was interrupted");\n            }\n        }\n''',
    'worker startup implementation')

replace_once(
    'core/src/test/java/icu/funkye/clever/localcatalog/JqFilterSandboxTest.java',
    'new JqFilterSettings(Duration.ofMillis(1500), 1, 1024 * 1024)',
    'new JqFilterSettings(Duration.ofMillis(300), 1, 1024 * 1024)',
    'recovery deadline regression test')
