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
    """    if text.count(old) != 1:
        raise SystemExit(f'expected exactly one anchor in {path}: {old[:120]!r}; count={text.count(old)}')
    write(path, text.replace(old, new, 1))
""",
    """    if text.count(old) < 1:
        raise SystemExit(f'anchor not found in {path}: {old[:120]!r}')
    write(path, text.replace(old, new, 1))
""",
    'replace_once helper')
replace_required(
    '        } catch (BusyException | TimeoutException | OutputLimitException | JqExecutionException known) {',
    '        } catch (TimeoutException | OutputLimitException | JqExecutionException known) {',
    'checked multi-catch')
text = text.replace('import java.util.concurrent.TimeoutException;', '', 1)

replace_required(
    '    private static final int CACHE_SIZE = 256;',
    '    static final int READY_MAGIC = 0x4A515731;\n    private static final int CACHE_SIZE = 256;',
    'worker ready magic')
replace_required(
    """        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {
                return size() > CACHE_SIZE;
            }
        };
        while (true) {
""",
    """        Map<String, JsonQuery> cache = new LinkedHashMap<>(32, 0.75f, true) {
            @Override protected boolean removeEldestEntry(Map.Entry<String, JsonQuery> eldest) {
                return size() > CACHE_SIZE;
            }
        };
        JsonQuery warmup = JqFilterProgram.compileValidated(".");
        JqFilterProgram.execute(warmup, JSON.nullNode(), ignored -> { });
        out.writeInt(READY_MAGIC);
        out.flush();
        while (true) {
""",
    'worker startup warmup')
replace_required(
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;',
    '    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;\n    private static final Duration WORKER_STARTUP_TIMEOUT = Duration.ofSeconds(5);',
    'sandbox startup timeout')
replace_required(
    '                worker = Worker.start();',
    '                worker = Worker.start(io, WORKER_STARTUP_TIMEOUT);',
    'sandbox worker start call')
replace_required(
    """        static Worker start() throws Exception {
            ProcessBuilder builder = new ProcessBuilder(command());
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            return new Worker(builder.start());
        }
""",
    """        static Worker start(ExecutorService io, Duration startupTimeout) throws Exception {
            ProcessBuilder builder = new ProcessBuilder(command());
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Worker worker = new Worker(builder.start());
            Future<Integer> ready = io.submit(worker.input::readInt);
            try {
                int magic = ready.get(startupTimeout.toMillis(), TimeUnit.MILLISECONDS);
                if (magic != JqWorkerMain.READY_MAGIC) {
                    worker.destroy();
                    throw new JqExecutionException("jq filter worker returned an invalid startup frame");
                }
                return worker;
            } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException failure) {
                ready.cancel(true);
                worker.destroy();
                throw new JqExecutionException("jq filter worker failed to start");
            } catch (InterruptedException interrupted) {
                ready.cancel(true);
                worker.destroy();
                Thread.currentThread().interrupt();
                throw new JqExecutionException("jq filter worker startup was interrupted");
            }
        }
""",
    'worker startup handshake')

path.write_text(text, encoding='utf-8')