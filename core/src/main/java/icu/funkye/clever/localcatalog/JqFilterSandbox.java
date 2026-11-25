package icu.funkye.clever.localcatalog;

import icu.funkye.clever.execution.BucketConcurrencyGate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Hard process isolation for attacker-controlled jq filters. */
public final class JqFilterSandbox implements AutoCloseable {
    private static final ObjectMapper JSON =
            JsonMapper.builderWithJackson2Defaults().build();
    private static final int RESPONSE_OVERHEAD_BYTES = 64 * 1024;
    private static final int UNLIMITED_MAX_IDLE_WORKERS = 2;
    private static final Duration WORKER_STARTUP_TIMEOUT = Duration.ofSeconds(5);
    private final JqFilterSettings settings;
    private final int maxInputBytes;
    private final BucketConcurrencyGate permits;
    private final ConcurrentLinkedQueue<Worker> idle = new ConcurrentLinkedQueue<>();
    private final AtomicInteger idleCount = new AtomicInteger();
    private final AtomicInteger leasedCount = new AtomicInteger();
    private final Set<Worker> live = ConcurrentHashMap.newKeySet();
    private final ExecutorService io = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();

    public JqFilterSandbox(JqFilterSettings settings, int maxInputBytes) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        if (maxInputBytes <= 0 || maxInputBytes > 64 * 1024 * 1024) {
            throw new IllegalArgumentException("jq filter max input bytes must be between 1 byte and 64 MiB");
        }
        this.maxInputBytes = maxInputBytes;
        this.permits = settings.workers() == 0 ? null : new BucketConcurrencyGate(settings.workers());
    }

    public JsonNode apply(JsonNode input, String rawProgram)
            throws BusyException, TimeoutException, OutputLimitException, JqExecutionException {
        String program = JqFilterProgram.normalize(rawProgram);
        if (program == null || "$".equals(program)) return input == null ? JSON.nullNode() : input.deepCopy();
        JqFilterGuard.validate(program);
        if (closed.get()) throw new JqExecutionException("jq filter sandbox is closed");
        if (permits != null && !permits.tryAcquire()) throw new BusyException();
        leasedCount.incrementAndGet();
        Worker worker = null;
        boolean reusable = false;
        try {
            worker = idle.poll();
            if (worker != null) idleCount.decrementAndGet();
            if (worker == null || !worker.alive()) {
                if (worker != null) {
                    live.remove(worker);
                    worker.destroy();
                }
                worker = Worker.start(io, WORKER_STARTUP_TIMEOUT, live, closed);
            }
            if (closed.get()) {
                live.remove(worker);
                worker.destroy();
                worker = null;
                throw new JqExecutionException("jq filter sandbox is closed");
            }
            Worker leased = worker;
            Future<JsonNode> future =
                    io.submit(() -> leased.invoke(program, input, maxInputBytes, settings.maxOutputBytes()));
            try {
                JsonNode result = future.get(settings.timeout().toMillis(), TimeUnit.MILLISECONDS);
                reusable = true;
                return result;
            } catch (java.util.concurrent.TimeoutException timeout) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:88", timeout);
                future.cancel(true);
                live.remove(worker);
                worker.destroy();
                worker = null;
                throw new TimeoutException("jq filter execution exceeded its deadline");
            } catch (java.util.concurrent.ExecutionException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:96", failure);
                Throwable cause = failure.getCause();
                if (cause instanceof OutputLimitException outputLimit) throw outputLimit;
                if (cause instanceof JqExecutionException jqFailure) throw jqFailure;
                throw new JqExecutionException("jq filter worker failed");
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:103", interrupted);
                Thread.currentThread().interrupt();
                live.remove(worker);
                worker.destroy();
                worker = null;
                throw new JqExecutionException("jq filter execution was interrupted");
            }
        } catch (TimeoutException | OutputLimitException | JqExecutionException known) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:112", known);
            throw known;
        } catch (Exception failure) {
            icu.funkye.clever.logging.CaughtExceptionLogger.error(
                    "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:116", failure);
            if (worker != null) {
                live.remove(worker);
                worker.destroy();
            }
            worker = null;
            throw new JqExecutionException("jq filter worker failed");
        } finally {
            if (worker != null) {
                if (reusable && !closed.get() && worker.alive() && reserveIdleSlot()) {
                    idle.offer(worker);
                    if (closed.get() && idle.remove(worker)) {
                        idleCount.decrementAndGet();
                        live.remove(worker);
                        worker.destroy();
                    }
                } else {
                    live.remove(worker);
                    worker.destroy();
                }
            }
            leasedCount.decrementAndGet();
            if (permits != null) permits.release();
        }
    }

    private boolean reserveIdleSlot() {
        int maxIdle = settings.workers() == 0 ? UNLIMITED_MAX_IDLE_WORKERS : settings.workers();
        for (; ; ) {
            int current = idleCount.get();
            if (current >= maxIdle) return false;
            if (idleCount.compareAndSet(current, current + 1)) return true;
        }
    }

    int leasedWorkersForTesting() {
        return leasedCount.get();
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        idle.clear();
        for (Worker worker : live) worker.destroy();
        live.clear();
        io.shutdownNow();
    }

    public static final class BusyException extends Exception {
        private BusyException() {
            super("jq filter workers are busy", null, false, false);
        }
    }

    public static final class TimeoutException extends Exception {
        private TimeoutException(String message) {
            super(message, null, false, false);
        }
    }

    public static final class OutputLimitException extends Exception {
        private OutputLimitException() {
            super("jq filter output exceeds the configured limit", null, false, false);
        }
    }

    public static final class JqExecutionException extends Exception {
        private JqExecutionException(String message) {
            super(message, null, false, false);
        }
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

        static Worker start(ExecutorService io, Duration startupTimeout, Set<Worker> live, AtomicBoolean closed)
                throws Exception {
            ProcessBuilder builder = new ProcessBuilder(command());
            builder.environment().clear();
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Worker worker = new Worker(builder.start());
            live.add(worker);
            if (closed.get()) {
                live.remove(worker);
                worker.destroy();
                throw new JqExecutionException("jq filter sandbox is closed");
            }
            Future<Integer> ready = io.submit(worker.input::readInt);
            try {
                int magic = ready.get(startupTimeout.toMillis(), TimeUnit.MILLISECONDS);
                if (magic != JqWorkerMain.READY_MAGIC) {
                    live.remove(worker);
                    worker.destroy();
                    throw new JqExecutionException("jq filter worker returned an invalid startup frame");
                }
                return worker;
            } catch (java.util.concurrent.TimeoutException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:222", failure);
                ready.cancel(true);
                live.remove(worker);
                worker.destroy();
                throw new JqExecutionException("jq filter worker failed to start: startup deadline exceeded");
            } catch (java.util.concurrent.ExecutionException failure) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:229", failure);
                ready.cancel(true);
                live.remove(worker);
                worker.destroy();
                throw new JqExecutionException("jq filter worker failed to start: startup stream read failed");
            } catch (InterruptedException interrupted) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:236", interrupted);
                ready.cancel(true);
                live.remove(worker);
                worker.destroy();
                Thread.currentThread().interrupt();
                throw new JqExecutionException("jq filter worker startup was interrupted");
            }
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
            if (response == null || !response.isObject())
                throw new JqExecutionException("jq filter worker returned an invalid response");
            if (!response.path("ok").asBoolean(false)) {
                String code = response.path("error").asText("execution");
                if ("output_limit".equals(code)) throw new OutputLimitException();
                throw new JqExecutionException("jq filter worker rejected the program");
            }
            JsonNode result = response.get("result");
            if (result == null || !result.isArray())
                throw new JqExecutionException("jq filter worker returned an invalid result");
            return result.deepCopy();
        }

        boolean alive() {
            return process.isAlive();
        }

        void destroy() {
            try {
                output.close();
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:286", ignored);
            }
            try {
                input.close();
            } catch (Exception ignored) {
                icu.funkye.clever.logging.CaughtExceptionLogger.error(
                        "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:292", ignored);
            }
            process.destroyForcibly();
        }

        private static List<String> command() {
            if (System.getProperty("org.graalvm.nativeimage.imagecode") != null) {
                String executable = ProcessHandle.current().info().command().orElseGet(() -> {
                    Path proc = Path.of("/proc/self/exe");
                    try {
                        return Files.readSymbolicLink(proc).toString();
                    } catch (Exception e) {
                        icu.funkye.clever.logging.CaughtExceptionLogger.error(
                                "core/src/main/java/icu/funkye/clever/localcatalog/JqFilterSandbox.java:305", e);
                        throw new IllegalStateException("Cannot resolve native executable for jq worker", e);
                    }
                });
                return List.of(executable, JqWorkerMain.INTERNAL_ARGUMENT);
            }
            String java = Path.of(System.getProperty("java.home"), "bin", isWindows() ? "java.exe" : "java")
                    .toString();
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
            return System.getProperty("os.name", "")
                    .toLowerCase(java.util.Locale.ROOT)
                    .contains("win");
        }
    }
}
