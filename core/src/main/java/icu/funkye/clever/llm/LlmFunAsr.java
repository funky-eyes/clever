package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.GatewayResponse;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.SslContext;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SHUTDOWN;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.TIMEOUT;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;

final class LlmFunAsr implements WebSocketEndpoint, AutoCloseable {
    private final ReentrantLock sessionsLock = new ReentrantLock();

    private static final int MAX_TASKS_PER_CONNECTION = 128;
    private final LlmCallerAccess callers;
    private final UpstreamTargetPolicy targets;
    private final LlmUsageStore usage;
    private final LlmChatGuardrails guardrails;
    private final PlatformRuntimeMetrics metrics;
    private final EventLoopGroup loops;
    private final SslContext tls;
    private final Duration connectTimeout;
    private final Duration lifetime;
    private final Duration idle;
    private final Duration grantAge;
    private final Semaphore slots;
    private final Set<Connection> sessions = new HashSet<>();
    private final java.util.concurrent.ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private boolean stopping;

    LlmFunAsr(
            LlmCallerAccess callers,
            UpstreamTargetPolicy targets,
            LlmUsageStore usage,
            PlatformRuntimeMetrics metrics,
            EventLoopGroup loops,
            SslContext tls,
            Duration connectTimeout,
            Duration lifetime,
            Duration idle,
            Duration grantAge,
            Semaphore slots,
            LlmChatGuardrails guardrails) {
        this.guardrails = guardrails;
        this.callers = callers;
        this.targets = targets;
        this.usage = usage;
        this.metrics = metrics;
        this.loops = loops;
        this.tls = tls;
        this.connectTimeout = connectTimeout;
        this.lifetime = lifetime;
        this.idle = idle;
        this.grantAge = grantAge;
        this.slots = slots;
    }

    @Override
    public OpenResult open(GatewayRequest request, Peer client) {
        if (request.query() != null && !request.query().isEmpty())
            return reject(400, "invalid_request", "Fun-ASR selects its model in run-task");
        try {
            callers.verify(request);
        } catch (AuthenticationStoreUnavailableException unavailable) {
            return reject(503, "auth_unavailable", "Fun-ASR authorization unavailable");
        } catch (AuthenticationException denied) {
            return reject(401, "invalid_api_key", "A valid LLM caller token is required");
        }
        sessionsLock.lock();
        try {
            if (stopping) return reject(503, "fun_asr_unavailable", "Fun-ASR gateway unavailable");
            if (!slots.tryAcquire()) return reject(429, "fun_asr_capacity", "Fun-ASR connection capacity exhausted");
            var connection = new Connection(request, client);
            sessions.add(connection);
            return OpenResult.accept(connection);
        } finally {
            sessionsLock.unlock();
        }
    }

    private static OpenResult reject(int status, String code, String message) {
        return OpenResult.reject(GatewayResponse.problem(status, code, "Fun-ASR", message));
    }

    @Override
    public void close() {
        List<Connection> active;
        sessionsLock.lock();
        try {
            if (stopping) return;
            stopping = true;
            active = List.copyOf(sessions);
        } finally {
            sessionsLock.unlock();
        }
        for (var connection : active) connection.end(1001, "Gateway shutdown", SHUTDOWN);
        workers.shutdown();
        try {
            workers.awaitTermination(3, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private interface Command {
        CompletionStage<Void> run() throws Exception;
    }

    private final class Connection implements Session {
        private final ReentrantLock lock = new ReentrantLock();

        private final GatewayRequest request;
        private final icu.funkye.clever.routing.Router.McpHttpSnapshot httpPolicy;
        private final Peer client;
        private final long opened = System.nanoTime();
        private final Set<String> taskIds = new HashSet<>();
        private final AtomicBoolean failing = new AtomicBoolean();
        private volatile long lastActivity = opened;
        private volatile Task active;
        private volatile boolean ended;
        private boolean connected;
        private volatile ScheduledFuture<?> watchdog;

        private Connection(GatewayRequest request, Peer client) {
            this.request = request;
            this.httpPolicy = icu.funkye.clever.routing.Router.selectedLlmHttpSnapshot();
            this.client = client;
        }

        @Override
        public void connected() {
            lock.lock();
            try {
                if (ended) {
                    client.close(1001, "Gateway shutdown");
                    return;
                }
                connected = true;
            } finally {
                lock.unlock();
            }
            long interval = Math.max(1, Math.min(1_000, idle.toMillis()));
            watchdog = loops.next().scheduleWithFixedDelay(this::checkTime, interval, interval, TimeUnit.MILLISECONDS);
            if (ended) watchdog.cancel(false);
        }

        private void checkTime() {
            long now = System.nanoTime();
            var task = active;
            if (now - opened >= lifetime.toNanos()
                    || now - lastActivity >= idle.toNanos()
                    || task != null && task.finishSent != 0 && now - task.finishSent >= idle.toNanos())
                end(1001, "Fun-ASR timeout", TIMEOUT);
        }

        @Override
        public CompletionStage<Void> text(String message) {
            return execute(() -> {
                var task = active;
                if (task != null) return task.finishCommand(message);
                var command = LlmFunAsrWire.start(message);
                if (command == null) return deny("", "invalid_request", "Expected an audio/asr/recognition run-task");
                Task next;
                lock.lock();
                try {
                    if (ended) return closed();
                    if (taskIds.size() >= MAX_TASKS_PER_CONNECTION || !taskIds.add(command.id()))
                        return deny(command.id(), "invalid_request", "Task ID or connection task limit exceeded");
                    next = new Task(this, command);
                    active = next;
                } finally {
                    lock.unlock();
                }
                return next.start();
            });
        }

        @Override
        public CompletionStage<Void> binary(byte[] message) {
            return execute(() -> {
                var task = active;
                if (task == null) return deny("", "invalid_request", "Expected run-task before audio");
                return task.audio(message);
            });
        }

        private CompletionStage<Void> execute(Command command) {
            try {
                return CompletableFuture.<CompletionStage<Void>>supplyAsync(
                                () -> {
                                    if (ended || failing.get()) return closed();
                                    try {
                                        return command.run();
                                    } catch (LlmProtocolGuardrails.FrameRefusal refusal) {
                                        return denyActive(refusal.code, refusal.getMessage(), CLIENT_CLOSED);
                                    } catch (AuthenticationStoreUnavailableException unavailable) {
                                        return denyActive(
                                                "auth_unavailable",
                                                "Fun-ASR authorization unavailable",
                                                UPSTREAM_ERROR);
                                    } catch (AuthenticationException
                                            | LlmCallerAccess.Denied
                                            | LlmRegistry.Conflict denied) {
                                        return denyActive(
                                                "model_access_denied", "Fun-ASR model access denied", CLIENT_CLOSED);
                                    } catch (LlmQuotaStore.Exceeded | LlmSpendStore.Exceeded limit) {
                                        return denyActive("quota_exceeded", "Fun-ASR quota exceeded", CLIENT_CLOSED);
                                    } catch (HttpTimeoutException timeout) {
                                        return denyActive("upstream_timeout", "Fun-ASR upstream timeout", TIMEOUT);
                                    } catch (InterruptedException interrupted) {
                                        Thread.currentThread().interrupt();
                                        end(1001, "", CLIENT_CLOSED);
                                        return closed();
                                    } catch (Exception unavailable) {
                                        return denyActive(
                                                "upstream_error", "Fun-ASR upstream unavailable", UPSTREAM_ERROR);
                                    }
                                },
                                workers)
                        .thenCompose(stage -> stage);
            } catch (RejectedExecutionException stopped) {
                return closed();
            }
        }

        private CompletionStage<Void> deny(String id, String code, String message) {
            return fail(id, code, message, CLIENT_CLOSED);
        }

        private CompletionStage<Void> denyActive(String code, String message, LlmStreamOutcome outcome) {
            var task = active;
            return fail(task == null ? "" : task.command.id(), code, message, outcome);
        }

        private CompletionStage<Void> fail(String id, String code, String message, LlmStreamOutcome outcome) {
            if (ended || !failing.compareAndSet(false, true)) return closed();
            // An inspection failure belongs to the gateway. Do not count it as provider failure.
            int status = outcome == UPSTREAM_ERROR || "guardrail_unavailable".equals(code) ? 1011 : 1008;
            return client.text(LlmFunAsrWire.failure(id, code, message))
                    .whenComplete((ignored, failure) -> end(status, "", outcome));
        }

        private void clear(Task task) {
            lock.lock();
            try {
                if (active == task) active = null;
            } finally {
                lock.unlock();
            }
        }

        @Override
        public void close(int status, String reason) {
            end(1000, "", CLIENT_CLOSED);
        }

        private void end(int status, String reason, LlmStreamOutcome outcome) {
            Task current;
            boolean closePeer;
            lock.lock();
            try {
                if (ended) return;
                ended = true;
                current = active;
                active = null;
                closePeer = connected;
            } finally {
                lock.unlock();
            }
            var timer = watchdog;
            if (timer != null) timer.cancel(false);
            if (current != null) current.finish(outcome);
            if (closePeer) client.close(status, reason);
            sessionsLock.lock();
            try {
                sessions.remove(this);
                slots.release();
            } finally {
                sessionsLock.unlock();
            }
        }

        private CompletionStage<Void> closed() {
            return CompletableFuture.failedFuture(new IOException("Fun-ASR connection closed"));
        }
    }

    private enum Phase {
        OPENING,
        STREAMING,
        FINISHING
    }

    private record Binding(LlmRegistry.Model model, URI base, String secretHash) {}

    private final class Task implements LlmRealtimeSocket.Listener {
        private final ReentrantLock lock = new ReentrantLock();

        private final Connection connection;
        private final LlmFunAsrWire.Start command;
        private final LlmRealtimeSocket socket = new LlmRealtimeSocket(this);
        private final CompletableFuture<Void> cancelled = new CompletableFuture<>();
        private final RequestAbortSignal taskAbort = new RequestAbortSignal() {
            @Override
            public boolean isAborted() {
                return cancelled.isDone();
            }

            @Override
            public CompletionStage<Void> whenAborted() {
                return cancelled;
            }
        };
        private LlmCallerAccess.Caller caller;
        private LlmRegistry.Route route;
        private LlmProtocolGuardrails checks;
        private LlmUsageAttempt attempt;
        private Binding binding;
        private volatile Phase phase = Phase.OPENING;
        private volatile LlmStreamOutcome outcome;
        private Long durationMillis;
        private volatile long finishSent;
        private volatile long lastCheck;

        private Task(Connection connection, LlmFunAsrWire.Start command) {
            this.connection = connection;
            this.command = command;
        }

        private CompletionStage<Void> start() throws Exception {
            caller = callers.verify(connection.request, connection.httpPolicy);
            route = callers.candidates(caller, command.alias()).stream()
                    .filter(candidate -> candidate.priority() == 0
                            && candidate.capability() == LlmRegistry.Capability.FUN_ASR
                            && LlmFunAsrWire.supports(candidate.adapter()))
                    .findFirst()
                    .orElseThrow(LlmCallerAccess.Denied::new);
            if (route.health() != null && route.health().phase().blocked()) throw OpenAiApi.Failure.provider();

            checks = LlmProtocolGuardrails.webSocket(guardrails, LlmGuardrailBindings.Surface.FUN_ASR, caller, route);
            long deadline = System.nanoTime() + connectTimeout.toNanos();
            String payload = callers.dispatch(caller, route, (credential, model, wire, base, secret) -> {
                if (!LlmRealtimeWire.validSecret(secret)) throw OpenAiApi.Failure.provider();
                String startFrame = command.forward(model.providerModel());
                if (startFrame.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES)
                    throw OpenAiApi.Failure.provider();
                checks.funAsr(INPUT, command.event());
                var target = LlmFunAsrWire.target(base, targets);
                binding = new Binding(model, base, StableKeyHash.sha256(secret));
                ensureOpen();
                long lease = Math.addExact(lifetime.toMillis(), connectTimeout.toMillis() + 5_000);
                var admission =
                        callers.routingAttempt(caller, route, LlmRoutingSignal.Kind.FUN_ASR, lease, false, null);
                var started = LlmUsageAttempt.withRoute(
                        admission,
                        TelemetryTracer.disabled(),
                        wire,
                        () -> LlmUsageAttempt.begin(
                                usage,
                                new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                                credential,
                                model,
                                true,
                                lease,
                                metrics));
                lock.lock();
                try {
                    if (outcome != null) {
                        started.finishAudio(outcome, null);
                        throw new InterruptedException();
                    }
                    attempt = started;
                } finally {
                    lock.unlock();
                }
                // The provider snapshot and authorization are checked again after DNS and quota admission.
                callers.dispatch(caller, route, (fresh, current, adapter, endpoint, currentSecret) -> {
                    verifyBinding(current, adapter, endpoint, currentSecret);
                    ensureOpen();
                    long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                    if (remaining <= 0) throw new HttpTimeoutException("Fun-ASR upstream upgrade timed out");
                    lock.lock();
                    try {
                        ensureOpen();
                        started.dispatched();
                    } finally {
                        lock.unlock();
                    }
                    socket.connect(
                            loops,
                            tls,
                            target,
                            Map.of("Authorization", "Bearer " + secret),
                            Math.min(Integer.MAX_VALUE, remaining),
                            taskAbort);
                    return null;
                });
                return startFrame;
            });
            ensureOpen();
            lastCheck = System.nanoTime();
            socket.start();
            return write(socket.text(payload));
        }

        private void ensureOpen() throws InterruptedException {
            if (outcome != null
                    || connection.ended
                    || connection.request.requestAborted().isAborted()
                    || !connection.client.isOpen()) throw new InterruptedException();
        }

        private void recheck(boolean force) throws Exception {
            long now = System.nanoTime();
            if (!force && now - lastCheck < grantAge.toNanos()) return;
            callers.dispatch(caller, route, (credential, model, adapter, base, secret) -> {
                verifyBinding(model, adapter, base, secret);
                return null;
            });
            lastCheck = now;
        }

        private void verifyBinding(LlmRegistry.Model model, String adapter, URI base, String secret) {
            if (!route.adapter().equals(adapter)
                    || !binding.model().equals(model)
                    || !binding.base().equals(base)
                    || secret == null
                    || !binding.secretHash().equals(StableKeyHash.sha256(secret))) throw new LlmCallerAccess.Denied();
        }

        private CompletionStage<Void> audio(byte[] data) throws Exception {
            if (data.length == 0 || data.length > MAX_MESSAGE_BYTES || phase != Phase.STREAMING)
                return connection.deny(
                        command.id(), "invalid_request", "Audio must follow task-started and precede finish-task");
            recheck(false);
            ensureOpen();
            return write(socket.binary(data));
        }

        private CompletionStage<Void> finishCommand(String message) throws Exception {
            var event = LlmFunAsrWire.finish(message, command.id());
            if (phase != Phase.STREAMING || event == null)
                return connection.deny(
                        command.id(), "invalid_request", "Expected finish-task for the active Fun-ASR task");
            checks.funAsr(INPUT, event);
            recheck(true);
            ensureOpen();
            phase = Phase.FINISHING;
            finishSent = System.nanoTime();
            return write(socket.text(message));
        }

        private CompletionStage<Void> write(CompletionStage<Void> stage) {
            connection.lastActivity = System.nanoTime();
            return stage.exceptionallyCompose(failure ->
                    connection.denyActive("upstream_error", "Fun-ASR upstream write failed", UPSTREAM_ERROR));
        }

        @Override
        public CompletionStage<Void> textFromUpstream(String message) {
            // The socket waits for completion before delivering the next message. Keep local
            // inspection and the grant lookup off its event loop.
            return connection.execute(() -> relay(message));
        }

        private CompletionStage<Void> relay(String message) throws Exception {
            if (outcome != null || connection.ended) return connection.closed();
            var event = LlmFunAsrWire.received(message, command.id());
            if (event == null) return upstreamInvalid();
            Phase current = phase;
            return switch (event.kind()) {
                case "task-started" -> {
                    if (current != Phase.OPENING) yield upstreamInvalid();
                    inspect(event, null);
                    phase = Phase.STREAMING;
                    yield connection.client.text(message);
                }
                case "result-generated" -> {
                    if (current == Phase.OPENING) yield upstreamInvalid();
                    inspect(event, event.durationMillis());
                    yield connection.client.text(message);
                }
                case "task-finished" -> {
                    if (current != Phase.FINISHING) yield upstreamInvalid();
                    inspect(event, event.durationMillis());
                    finish(SUCCESS);
                    connection.clear(this);
                    yield connection.client.text(message).whenComplete((ignored, failure) -> {
                        if (failure != null) connection.end(1000, "", CLIENT_CLOSED);
                    });
                }
                case "task-failed" -> {
                    touch(event.durationMillis());
                    yield connection.fail(
                            command.id(), "upstream_error", "Fun-ASR upstream task failed", UPSTREAM_ERROR);
                }
                default -> upstreamInvalid();
            };
        }

        private void inspect(LlmFunAsrWire.Event event, Long observed) throws Exception {
            touch(observed);
            if (!checks.applies(OUTPUT)) return;
            checks.funAsr(OUTPUT, event.body());
            recheck(true);
            ensureOpen();
        }

        private void touch(Long observed) {
            lock.lock();
            try {
                if (outcome != null) return;
                if (observed != null)
                    durationMillis = durationMillis == null ? observed : Math.max(durationMillis, observed);
                if (attempt != null) attempt.content();
                connection.lastActivity = System.nanoTime();
            } finally {
                lock.unlock();
            }
        }

        private CompletionStage<Void> upstreamInvalid() {
            return connection.fail(command.id(), "upstream_error", "Invalid upstream Fun-ASR event", UPSTREAM_ERROR);
        }

        @Override
        public void closed(int status) {
            if (outcome == null)
                connection.fail(
                        command.id(),
                        "upstream_error",
                        "Fun-ASR upstream closed before task completion",
                        UPSTREAM_ERROR);
        }

        private void finish(LlmStreamOutcome result) {
            lock.lock();
            try {
                if (outcome != null) return;
                outcome = result;
                var started = attempt;
                if (started != null) {
                    Long observed = durationMillis;
                    workers.execute(() -> started.finishAudio(result, observed));
                }
            } finally {
                lock.unlock();
            }
            if (result != SUCCESS) cancelled.complete(null);
            socket.close(result == SUCCESS ? 1000 : 1001);
        }
    }
}
