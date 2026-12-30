package icu.funkye.clever.llm;

import icu.funkye.clever.auth.AuthenticationException;
import icu.funkye.clever.auth.AuthenticationStoreUnavailableException;
import icu.funkye.clever.observability.PlatformRuntimeMetrics;
import icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome;
import icu.funkye.clever.observability.TelemetryTracer;
import icu.funkye.clever.persistence.StableKeyHash;
import icu.funkye.clever.routing.GatewayRequest;
import icu.funkye.clever.routing.RequestAbortSignal;
import icu.funkye.clever.routing.WebSocketEndpoint;
import icu.funkye.clever.upstream.ApacheLlmTransport;
import icu.funkye.clever.upstream.UpstreamTargetPolicy;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.INPUT;
import static icu.funkye.clever.llm.LlmChatGuardrails.Direction.OUTPUT;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.CLIENT_CLOSED;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SHUTDOWN;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.SUCCESS;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.TIMEOUT;
import static icu.funkye.clever.observability.PlatformRuntimeMetrics.LlmStreamOutcome.UPSTREAM_ERROR;

/** Authenticated, single-target OpenAI Realtime sessions. Application callbacks never block a socket event loop. */
public final class LlmRealtime implements WebSocketEndpoint, AutoCloseable {
    private final ReentrantLock sessionsLock = new ReentrantLock();

    private static final Duration SESSION_LIMIT = Duration.ofHours(1);
    private static final Duration IDLE_LIMIT = Duration.ofMinutes(5);
    private static final Duration GRANT_AGE = Duration.ofSeconds(5);
    private static final Duration GRANT_CHECK_ALLOWANCE = Duration.ofSeconds(5);
    private static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(5);
    private static final int MAX_SESSIONS = 32;
    private static final long MAX_CONNECT_MILLIS = Integer.MAX_VALUE;

    private final LlmCallerAccess callers;
    private final UpstreamTargetPolicy targets;
    private final AzureOpenAi azure;
    private final LlmRealtimeBinaryPolicy binaryPolicy;
    private final LlmChatGuardrails guardrails;
    private final LlmUsageStore usageStore;
    private final PlatformRuntimeMetrics metrics;
    private final Duration connectTimeout;
    private final Duration sessionLimit;
    private final Duration idleLimit;
    private final Duration grantAge;
    private final MultiThreadIoEventLoopGroup eventLoops;
    private final LlmFunAsr funAsr;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore slots;
    private final SslContext tls;
    private final Set<RealtimeSession> sessions = new HashSet<>();
    private boolean stopping;
    private int admitting;

    public LlmRealtime(
            LlmCallerAccess callers,
            UpstreamTargetPolicy targets,
            LlmUsageStore usageStore,
            PlatformRuntimeMetrics metrics,
            Duration connectTimeout,
            ApacheLlmTransport http) {
        this(
                callers,
                targets,
                usageStore,
                metrics,
                connectTimeout,
                SESSION_LIMIT,
                IDLE_LIMIT,
                GRANT_AGE,
                MAX_SESSIONS,
                LlmRealtimeBinaryPolicy.fromSystem(),
                new AzureOpenAi(http));
    }

    LlmRealtime(
            LlmCallerAccess callers,
            UpstreamTargetPolicy targets,
            LlmUsageStore usageStore,
            PlatformRuntimeMetrics metrics,
            Duration connectTimeout,
            Duration sessionLimit,
            Duration idleLimit,
            Duration grantAge,
            int maxSessions,
            LlmRealtimeBinaryPolicy binaryPolicy,
            AzureOpenAi azure) {
        this(
                callers,
                targets,
                usageStore,
                metrics,
                connectTimeout,
                sessionLimit,
                idleLimit,
                grantAge,
                maxSessions,
                binaryPolicy,
                azure,
                new LlmChatGuardrails(null, LlmGuardrailBindings.fromSystem()));
    }

    LlmRealtime(
            LlmCallerAccess callers,
            UpstreamTargetPolicy targets,
            LlmUsageStore usageStore,
            PlatformRuntimeMetrics metrics,
            Duration connectTimeout,
            Duration sessionLimit,
            Duration idleLimit,
            Duration grantAge,
            int maxSessions,
            LlmRealtimeBinaryPolicy binaryPolicy,
            AzureOpenAi azure,
            LlmChatGuardrails guardrails) {
        this.guardrails = guardrails;
        this.callers = callers;
        this.targets = targets;
        this.azure = azure;
        this.binaryPolicy = binaryPolicy;
        this.usageStore = usageStore;
        this.metrics = metrics;
        this.connectTimeout = connectTimeout;
        this.sessionLimit = sessionLimit;
        this.idleLimit = idleLimit;
        this.grantAge = grantAge;
        slots = new Semaphore(maxSessions);
        try {
            tls = SslContextBuilder.forClient()
                    .sslProvider(SslProvider.JDK)
                    .protocols("TLSv1.3", "TLSv1.2")
                    .endpointIdentificationAlgorithm("HTTPS")
                    .build();
        } catch (SSLException failure) {
            throw new IllegalStateException("Unable to initialize Realtime upstream TLS", failure);
        }
        eventLoops = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        funAsr = new LlmFunAsr(
                callers,
                targets,
                usageStore,
                metrics,
                eventLoops,
                tls,
                connectTimeout,
                sessionLimit,
                idleLimit,
                grantAge,
                slots,
                guardrails);
    }

    @Override
    public OpenResult open(GatewayRequest request, Peer client) {
        if (LlmFunAsrWire.PATH.equals(request.path())) return funAsr.open(request, client);
        sessionsLock.lock();
        try {
            if (stopping) return reject(503, "realtime_unavailable", "Realtime gateway unavailable", 0);
            if (!slots.tryAcquire()) return reject(429, "realtime_capacity", "Realtime session capacity exhausted", 1);
            admitting++;
        } finally {
            sessionsLock.unlock();
        }
        var admission = new Admission();
        long deadline = System.nanoTime() + connectTimeout.toNanos();
        try {
            var caller = callers.verify(request);
            String alias = LlmRealtimeWire.alias(request.query());
            var route = callers.candidates(caller, alias).stream()
                    .filter(candidate -> candidate.priority() == 0
                            && LlmRegistry.openAiChatWire(candidate.adapter())
                            && LlmRegistry.Capability.REALTIME == candidate.capability())
                    .findFirst()
                    .orElseThrow(LlmCallerAccess.Denied::new);
            if (route.health() != null && route.health().phase().blocked())
                return reject(503, "realtime_unavailable", "Realtime provider unavailable", 0);
            RealtimeSession session = callers.dispatch(
                    caller,
                    route,
                    (credential, model, wire, base, secret) -> start(
                            request, client, caller, route, credential, model, base, secret, deadline, admission));
            return OpenResult.accept(session);
        } catch (AuthenticationException failure) {
            return reject(401, "invalid_api_key", "A valid LLM caller token is required", 0);
        } catch (LlmCallerAccess.Denied | LlmRegistry.Conflict denied) {
            return reject(403, "model_access_denied", "Realtime model access denied", 0);
        } catch (LlmQuotaStore.Exceeded limit) {
            var refusal = reject(429, "quota_exceeded", "LLM quota exceeded", 0);
            return OpenResult.reject(LlmRateLimitHeaders.rejected(refusal.rejection(), limit));
        } catch (LlmBillingHealth.Unverified unavailable) {
            return reject(503, "budget_unverified", unavailable.getMessage(), 0);
        } catch (LlmSpendStore.Exceeded limit) {
            var refusal = reject(429, "spend_exceeded", "LLM spend budget exceeded", 0);
            return OpenResult.reject(OpenAiApi.spendLimitHeaders(refusal.rejection(), limit));
        } catch (AuthenticationStoreUnavailableException
                | SQLException
                | LlmSpendStore.PriceRequired
                | LlmSpendStore.PriceChanged unavailable) {
            return reject(503, "realtime_unavailable", "Realtime authorization or admission unavailable", 0);
        } catch (OpenAiApi.Failure failure) {
            return reject(
                    failure.status,
                    failure.code,
                    failure.status == 400
                            ? "Exactly one Realtime model alias is required"
                            : "Realtime provider unavailable",
                    0);
        } catch (HttpTimeoutException failure) {
            return reject(504, "upstream_timeout", "Realtime upstream upgrade timed out", 0);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return reject(503, "realtime_cancelled", "Realtime upgrade cancelled", 0);
        } catch (Exception failure) {
            return reject(502, "upstream_error", "Realtime upstream upgrade failed", 0);
        } finally {
            if (!admission.transferred) slots.release();
            sessionsLock.lock();
            try {
                admitting--;
                stopWorkersIfIdle();
            } finally {
                sessionsLock.unlock();
            }
        }
    }

    private RealtimeSession start(
            GatewayRequest request,
            Peer client,
            LlmCallerAccess.Caller caller,
            LlmRegistry.Route route,
            String credential,
            LlmRegistry.Model model,
            URI base,
            String secret,
            long deadline,
            Admission admission)
            throws Exception {
        boolean azureTarget = AzureOpenAi.ADAPTER.equals(route.adapter());
        if (!azureTarget && !LlmRealtimeWire.validSecret(secret)) throw OpenAiApi.Failure.provider();
        var target = azureTarget
                ? LlmRealtimeWire.azureTarget(base, model.providerModel(), targets)
                : LlmRealtimeWire.target(base, model.providerModel(), targets);
        if (request.requestAborted().isAborted() || !client.isOpen()) throw new InterruptedException();
        long lease = Math.addExact(sessionLimit.toMillis(), connectTimeout.toMillis() + 5_000);
        var observation = callers.routingAttempt(caller, route, LlmRoutingSignal.Kind.REALTIME, lease, false, null);
        var attempt = LlmUsageAttempt.withRoute(
                observation,
                TelemetryTracer.disabled(),
                route.adapter(),
                () -> LlmUsageAttempt.begin(
                        usageStore,
                        new LlmUsageStore.Key(UUID.randomUUID().toString(), 1),
                        credential,
                        model,
                        true,
                        lease,
                        metrics));
        var session = new RealtimeSession(
                caller, route, model, base, StableKeyHash.sha256(secret), client, attempt, request.requestAborted());
        boolean registered = false;
        try {
            sessionsLock.lock();
            try {
                if (stopping) throw new InterruptedException();
                admission.transferred = true;
                sessions.add(session);
                registered = true;
            } finally {
                sessionsLock.unlock();
            }
            long authBudget = deadline - System.nanoTime();
            if (authBudget <= 0) throw new HttpTimeoutException("Realtime upgrade timed out");
            Map<String, String> headers = azureTarget
                    ? azure.authorize(base, secret, Duration.ofNanos(authBudget), request.requestAborted())
                            .headers()
                    : "realtime=v1".equals(request.header("openai-beta"))
                            ? Map.of("Authorization", "Bearer " + secret, "OpenAI-Beta", "realtime=v1")
                            : Map.of("Authorization", "Bearer " + secret);
            callers.dispatch(caller, route, (fresh, current, wire, endpoint, providerSecret) -> {
                session.verifyBinding(current, wire, endpoint, providerSecret);
                long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
                if (remaining <= 0) throw new HttpTimeoutException("Realtime upgrade timed out");
                if (session.ended() || request.requestAborted().isAborted() || !client.isOpen())
                    throw new InterruptedException();
                attempt.dispatched();
                session.socket.connect(
                        eventLoops,
                        tls,
                        target,
                        headers,
                        Math.min(MAX_CONNECT_MILLIS, remaining),
                        request.requestAborted());
                if (!session.socket.isOpen() || session.ended()) throw new IOException("Realtime upstream closed");
                return null;
            });
            session.recheck(false);
            return session;
        } catch (Exception failure) {
            LlmStreamOutcome outcome = failure instanceof HttpTimeoutException
                    ? TIMEOUT
                    : request.requestAborted().isAborted() || failure instanceof InterruptedException
                            ? CLIENT_CLOSED
                            : UPSTREAM_ERROR;
            if (registered) session.rejectUpgrade(outcome);
            else attempt.finish(outcome, null, null);
            throw failure;
        }
    }

    private static OpenResult reject(int status, String code, String message, long retryAfter) {
        var body = OpenAiChatJson.JSON.createObjectNode();
        body.putObject("error")
                .put("code", code)
                .put("message", message)
                .put(
                        "type",
                        status >= 500 ? "server_error" : status == 429 ? "rate_limit_error" : "invalid_request_error");
        var response = OpenAiApi.json(status, body).withNoStore();
        var headers = new HashMap<>(response.headers());
        if (status == 401) headers.put("www-authenticate", "Bearer");
        if (retryAfter > 0) headers.put("retry-after", Long.toString(retryAfter));
        return OpenResult.reject(response.withHeaders(headers));
    }

    @Override
    public void close() {
        List<RealtimeSession> active;
        sessionsLock.lock();
        try {
            if (stopping) return;
            stopping = true;
            active = List.copyOf(sessions);
        } finally {
            sessionsLock.unlock();
        }
        for (var session : active) session.end(1001, "Gateway shutdown", SHUTDOWN);
        funAsr.close();
        var closed = eventLoops.shutdownGracefully(0, 2, TimeUnit.SECONDS);
        sessionsLock.lock();
        try {
            stopWorkersIfIdle();
        } finally {
            sessionsLock.unlock();
        }
        long deadline = System.nanoTime() + SHUTDOWN_LIMIT.toNanos();
        try {
            workers.awaitTermination(SHUTDOWN_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
            closed.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }

    // Called under the sessions lock. An admission may be settling before it transfers its slot.
    private void stopWorkersIfIdle() {
        if (stopping && sessions.isEmpty() && admitting == 0) workers.shutdown();
    }

    private static final class Admission {
        boolean transferred;
    }

    private final class RealtimeSession implements Session, LlmRealtimeSocket.Listener {
        private final ReentrantLock lock = new ReentrantLock();

        private final LlmCallerAccess.Caller caller;
        private final LlmRegistry.Route route;
        private final LlmRegistry.Model model;
        private final URI base;
        private final String secretHash;
        private final Peer client;
        private final LlmUsageAttempt attempt;
        private final RequestAbortSignal requestAborted;
        private final long started = System.nanoTime();
        private final AtomicInteger endStatus = new AtomicInteger();
        private final AtomicBoolean writing = new AtomicBoolean();
        private final boolean allowBinary;
        private final LlmProtocolGuardrails checks;
        private final LlmRealtimeSocket socket;
        private final LlmRealtimeWire.Usage usage = new LlmRealtimeWire.Usage();
        private volatile long lastActivity = started;
        private volatile long lastGrantCheck = started;
        private volatile boolean connected;
        private volatile Thread monitor;
        private volatile ScheduledFuture<?> watchdog;

        RealtimeSession(
                LlmCallerAccess.Caller caller,
                LlmRegistry.Route route,
                LlmRegistry.Model model,
                URI base,
                String secretHash,
                Peer client,
                LlmUsageAttempt attempt,
                RequestAbortSignal requestAborted) {
            this.caller = caller;
            this.route = route;
            this.model = model;
            this.base = base;
            this.secretHash = secretHash;
            this.client = client;
            this.attempt = attempt;
            this.requestAborted = requestAborted;
            allowBinary = binaryPolicy.allows(route);
            checks = LlmProtocolGuardrails.webSocket(guardrails, LlmGuardrailBindings.Surface.REALTIME, caller, route);
            socket = new LlmRealtimeSocket(this, allowBinary ? this::binaryFromUpstream : null);
        }

        @Override
        public void connected() {
            connected = true;
            int status = endStatus.get();
            if (status != 0) {
                client.close(status, "Realtime session ended");
                return;
            }
            socket.start();
            monitor = Thread.ofVirtual().name("clever-realtime-monitor").start(this::monitorGrant);
            checkDeadline();
        }

        @Override
        public CompletionStage<Void> text(String message) {
            return sendToUpstream(message, null);
        }

        @Override
        public CompletionStage<Void> binary(byte[] message) {
            if (!allowBinary) {
                end(1003, "Realtime audio uses JSON events", CLIENT_CLOSED);
                return CompletableFuture.failedFuture(new IOException("Binary Realtime message is unsupported"));
            }
            return sendToUpstream(null, message);
        }

        private CompletionStage<Void> sendToUpstream(String text, byte[] binary) {
            if (ended()) return CompletableFuture.failedFuture(new IOException("Realtime session closed"));
            if (!writing.compareAndSet(false, true)) {
                end(1013, "Realtime message backlog exceeded", CLIENT_CLOSED);
                return CompletableFuture.failedFuture(new IOException("Realtime message backlog exceeded"));
            }
            return submit(() -> forward(text, binary)).whenComplete((unused, failure) -> writing.set(false));
        }

        private CompletionStage<Void> forward(String text, byte[] binary) throws Exception {
            String forwarded = null;
            boolean force = true;
            if (binary == null) {
                var event = LlmRealtimeWire.event(text);
                if (event != null)
                    forwarded = LlmRealtimeWire.callerEvent(text, event, route.alias(), model.providerModel());
                if (forwarded == null) {
                    end(1008, "Invalid Realtime event", CLIENT_CLOSED);
                    return CompletableFuture.failedFuture(new IOException("Invalid Realtime event"));
                }
                var type = event.path("type").stringValue(null);
                boolean inspect = checks.applies(INPUT);
                if (inspect) checks.realtime(INPUT, text);
                force = inspect
                        || "response.create".equals(type)
                        || "session.update".equals(type)
                        || "input_audio_buffer.commit".equals(type);
            }
            if (!usage.hasCapacity()) {
                end(1008, "Realtime response limit reached", CLIENT_CLOSED);
                return CompletableFuture.failedFuture(new IOException("Realtime response limit reached"));
            }
            beforeWrite(force);
            return (binary == null ? socket.text(forwarded) : socket.binary(binary)).whenComplete((result, failure) -> {
                if (failure != null) end(1011, "Realtime upstream write failed", UPSTREAM_ERROR);
            });
        }

        private CompletionStage<Void> binaryFromUpstream(byte[] message) {
            return submit(() -> {
                beforeWrite(true);
                attempt.content();
                return client.binary(message);
            });
        }

        private void beforeWrite(boolean force) throws Exception {
            recheck(force);
            if (ended()) throw new IOException("Realtime session closed");
            lastActivity = System.nanoTime();
        }

        // Both transports wait for the write. A queued binary message must be authorized at delivery time,
        // off the Netty event loop, even if the other direction just checked the grant.
        private CompletionStage<Void> submit(Callable<CompletionStage<Void>> write) {
            var sent = new CompletableFuture<Void>();
            try {
                workers.execute(() -> {
                    try {
                        CompletionStage<Void> delivery;
                        try {
                            delivery = write.call();
                        } catch (LlmProtocolGuardrails.FrameRefusal refusal) {
                            delivery = refuse(refusal);
                        }
                        delivery.whenComplete((result, failure) -> {
                            if (failure == null) sent.complete(null);
                            else sent.completeExceptionally(failure);
                        });
                    } catch (AuthenticationException | LlmCallerAccess.Denied | LlmRegistry.Conflict denied) {
                        end(1008, "Realtime grant no longer valid", CLIENT_CLOSED);
                        sent.completeExceptionally(new IOException("Realtime grant no longer valid"));
                    } catch (Exception failure) {
                        end(1011, "Realtime session unavailable", UPSTREAM_ERROR);
                        sent.completeExceptionally(new IOException("Realtime session unavailable"));
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                sent.completeExceptionally(new IOException("Realtime gateway stopping"));
            }
            return sent;
        }

        @Override
        public void close(int status, String reason) {
            end(1000, "", status == 1000 ? SUCCESS : CLIENT_CLOSED);
        }

        @Override
        public CompletionStage<Void> textFromUpstream(String message) {
            if (ended()) return CompletableFuture.failedFuture(new IOException("Realtime session closed"));
            var event = LlmRealtimeWire.event(message);
            if (event == null || !usage.observe(event)) {
                end(1008, "Invalid Realtime upstream event", UPSTREAM_ERROR);
                return CompletableFuture.failedFuture(new IOException("Invalid Realtime upstream event"));
            }
            String projected = LlmRealtimeWire.supplierEvent(message, event, route.alias());
            if (projected == null) {
                end(1009, "Realtime upstream message exceeds limit", UPSTREAM_ERROR);
                return CompletableFuture.failedFuture(new IOException("Realtime upstream message exceeds limit"));
            }
            if (checks.applies(OUTPUT)) {
                return submit(() -> {
                    checks.realtime(OUTPUT, message);
                    beforeWrite(true);
                    attempt.content();
                    return client.text(projected);
                });
            }
            lastActivity = System.nanoTime();
            attempt.content();
            return client.text(projected);
        }

        @Override
        public void closed(int status) {
            // A client abort can close the supplier socket before the downstream close callback runs.
            if (requestAborted.isAborted()) {
                close(1006, "");
                return;
            }
            end(status, "Realtime upstream closed", status == 1000 ? SUCCESS : UPSTREAM_ERROR);
        }

        private void verifyBinding(LlmRegistry.Model current, String adapter, URI endpoint, String secret) {
            if (!route.adapter().equals(adapter)
                    || !model.equals(current)
                    || !base.equals(endpoint)
                    || secret == null
                    || !secretHash.equals(StableKeyHash.sha256(secret))) throw new LlmCallerAccess.Denied();
        }

        private void recheck(boolean force) throws Exception {
            lock.lock();
            try {
                long now = System.nanoTime();
                if (ended() || !force && now - lastGrantCheck < grantAge.toNanos()) return;
                callers.dispatch(caller, route, (credential, current, wire, endpoint, secret) -> {
                    verifyBinding(current, wire, endpoint, secret);
                    return null;
                });
                lastGrantCheck = now;
            } finally {
                lock.unlock();
            }
        }

        private void checkDeadline() {
            if (ended()) return;
            long now = System.nanoTime();
            long lifetime = sessionLimit.toNanos() - (now - started);
            long idle = idleLimit.toNanos() - (now - lastActivity);
            long freshness = grantAge.plus(GRANT_CHECK_ALLOWANCE).toNanos() - (now - lastGrantCheck);
            long next = Math.min(Math.min(lifetime, idle), freshness);
            if (next > 0) {
                // This event loop never performs DNS or JDBC work, even when a grant check stalls.
                watchdog = eventLoops.next().schedule(this::checkDeadline, next, TimeUnit.NANOSECONDS);
                if (ended()) watchdog.cancel(false);
            } else if (lifetime <= 0 || idle <= 0) {
                end(1001, "Realtime session expired", TIMEOUT);
            } else {
                end(1011, "Realtime authorization unavailable", UPSTREAM_ERROR);
            }
        }

        private void monitorGrant() {
            try {
                while (!ended()) {
                    TimeUnit.NANOSECONDS.sleep(grantAge.toNanos());
                    recheck(false);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (AuthenticationException | LlmCallerAccess.Denied | LlmRegistry.Conflict denied) {
                end(1008, "Realtime grant no longer valid", CLIENT_CLOSED);
            } catch (Exception failure) {
                end(1011, "Realtime session unavailable", UPSTREAM_ERROR);
            }
        }

        private boolean ended() {
            return endStatus.get() != 0;
        }

        private void rejectUpgrade(LlmStreamOutcome outcome) {
            end(1001, "Realtime upgrade rejected", outcome);
        }

        private CompletionStage<Void> refuse(LlmProtocolGuardrails.FrameRefusal refusal) {
            var event = OpenAiChatJson.JSON.createObjectNode().put("type", "error");
            event.putObject("error")
                    .put("type", "content_filtered".equals(refusal.code) ? "invalid_request_error" : "server_error")
                    .put("code", refusal.code)
                    .put("message", refusal.getMessage());
            return end(1011, "content policy", CLIENT_CLOSED, OpenAiChatJson.JSON.writeValueAsString(event));
        }

        private void end(int status, String reason, LlmStreamOutcome outcome) {
            end(status, reason, outcome, null);
        }

        private CompletionStage<Void> end(int status, String reason, LlmStreamOutcome outcome, String error) {
            if (!endStatus.compareAndSet(0, status)) return CompletableFuture.completedFuture(null);
            socket.close(status);
            var timer = watchdog;
            if (timer != null) timer.cancel(false);
            var thread = monitor;
            if (thread != null && thread != Thread.currentThread()) thread.interrupt();
            workers.execute(() -> {
                try {
                    attempt.finish(outcome, usage.counts(), null);
                } finally {
                    slots.release();
                    sessionsLock.lock();
                    try {
                        sessions.remove(this);
                        stopWorkersIfIdle();
                    } finally {
                        sessionsLock.unlock();
                    }
                }
            });
            // Claim termination before writing the refusal. A provider hangup or a failed error
            // write must not cause a second settlement or allow the rejected message through.
            if (connected) {
                if (error != null)
                    return client.text(error).whenComplete((ignored, failure) -> client.close(status, reason));
                client.close(status, reason);
            }
            return CompletableFuture.completedFuture(null);
        }
    }
}
