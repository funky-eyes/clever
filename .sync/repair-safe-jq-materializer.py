from pathlib import Path
import sys

path = Path(sys.argv[1])
text = path.read_text(encoding='utf-8')


def replace_required(old, new, label):
    global text
    if old not in text:
        raise SystemExit(f'{label} anchor missing')
    text = text.replace(old, new, 1)


replace_required(
    """    if text.count(old) != 1:\n        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')\n    write(path, text.replace(old, new, 1))\n""",
    """    if text.count(old) < 1:\n        raise SystemExit(f'anchor not found in {path}: {old[:120]!r}')\n    write(path, text.replace(old, new, 1))\n""",
    'replace_once helper')
replace_required(
    '        } catch (BusyException | TimeoutException | OutputLimitException | JqExecutionException known) {',
    '        } catch (TimeoutException | OutputLimitException | JqExecutionException known) {',
    'checked multi-catch')
text = text.replace('import java.util.concurrent.TimeoutException;\\n', '', 1)

replace_required(
    '    private static final int CACHE_SIZE = 256;\\n',
    '    static final int READY_MAGIC = 0x4A515731;\\n    private static final int CACHE_SIZE = 256;\\n',
    'worker ready magic')
replace_required(
    '''        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {\n            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {\n                return size() > CACHE_SIZE;\n            }\n        };\n        while (true) {\n''',
    '''        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {\n            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {\n                return size() > CACHE_SIZE;\n            }\n        };\n        JsonQuery warmup = JqFilterProgram.compileValidated(".");\n        JqFilterProgram.execute(warmup, JSON.nullNode(), ignored -> { });\n        out.writeInt(READY_MAGIC);\n        out.flush();\n        while (true) {\n''',
    'worker startup warmup')
replace_required(
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;\\n',
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;\\n    private static final Duration WORKER_STARTUP_TIMEOUT = Duration.ofSeconds(5);\\n',
    'sandbox startup timeout')
replace_required(
    '                worker = Worker.start();',
    '                worker = Worker.start(io, WORKER_STARTUP_TIMEOUT);',
    'sandbox worker start call')
replace_required(
    '''        static Worker start() throws Exception {\n            ProcessBuilder builder = new ProcessBuilder(command());\n            builder.environment().clear();\n            builder.redirectError(ProcessBuilder.Redirect.DISCARD);\n            return new Worker(builder.start());\n        }\n''',
    '''        static Worker start(ExecutorService io, Duration startupTimeout) throws Exception {\n            ProcessBuilder builder = new ProcessBuilder(command());\n            builder.environment().clear();\n            builder.redirectError(ProcessBuilder.Redirect.DISCARD);\n            Worker worker = new Worker(builder.start());\n            Future<Integer> ready = io.submit(worker.input::readInt);\n            try {\n                int magic = ready.get(startupTimeout.toMillis(), TimeUnit.MILLISECONDS);\n                if (magic != JqWorkerMain.READY_MAGIC) {\n                    worker.destroy();\n                    throw new JqExecutionException("jq filter worker returned an invalid startup frame");\n                }\n                return worker;\n            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failure) {\n                ready.cancel(true);\n                worker.destroy();\n                throw new JqExecutionException("jq filter worker failed to start");\n            } catch (InterruptedException interrupted) {\n                ready.cancel(true);\n                worker.destroy();\n                Thread.currentThread().interrupt();\n                throw new JqExecutionException("jq filter worker startup was interrupted");\n            }\n        }\n''',
    'worker startup handshake')

path.write_text(text, encoding='utf-8')