from pathlib import Path

path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java')
text = path.read_text()
text = text.replace('import java.util.concurrent.ConcurrentHashMap;\n',
                    'import java.util.concurrent.ConcurrentHashMap;\nimport java.util.concurrent.Semaphore;\n')
text = text.replace('    static final int MAX_RESULT_JSON_BYTES = 16 * 1024 * 1024;\n',
                    '    static final int MAX_RESULT_JSON_BYTES = 16 * 1024 * 1024;\n    static final int MAX_ACTIVE_STREAMS = 128;\n')
text = text.replace(
'''    private final GrpcServerStreamingInvoker invoker;
    private final ConcurrentHashMap<String, GrpcServerStreamingInvoker.StreamCall> activeCalls = new ConcurrentHashMap<>();

    public GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                                 ServerStore servers, GrpcServerStreamingInvoker invoker) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.states = Objects.requireNonNull(states, "states");
        this.services = Objects.requireNonNull(services, "services");
        this.servers = servers;
        this.invoker = Objects.requireNonNull(invoker, "invoker");
    }
''',
'''    private final GrpcServerStreamingInvoker invoker;
    private final Semaphore streamCapacity;
    private final ConcurrentHashMap<String, ActiveStream> activeStreams = new ConcurrentHashMap<>();

    public GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                                 ServerStore servers, GrpcServerStreamingInvoker invoker) {
        this(tasks, states, services, servers, invoker, MAX_ACTIVE_STREAMS);
    }

    GrpcStreamTaskService(TaskStore tasks, GrpcStreamTaskStateStore states, GrpcServiceStore services,
                          ServerStore servers, GrpcServerStreamingInvoker invoker, int maxActiveStreams) {
        this.tasks = Objects.requireNonNull(tasks, "tasks");
        this.states = Objects.requireNonNull(states, "states");
        this.services = Objects.requireNonNull(services, "services");
        this.servers = servers;
        this.invoker = Objects.requireNonNull(invoker, "invoker");
        if (maxActiveStreams <= 0) throw new IllegalArgumentException("maxActiveStreams must be positive");
        this.streamCapacity = new Semaphore(maxActiveStreams);
    }
''')
authorize_anchor = '        requireServerAssociation(request.principal(), serverId, current.id());\n\n        long now = System.currentTimeMillis();\n'
if authorize_anchor not in text: raise SystemExit('start authorization anchor missing')
text = text.replace(authorize_anchor,
'''        requireServerAssociation(request.principal(), serverId, current.id());
        if (!streamCapacity.tryAcquire()) {
            throw new McpServiceException(-32603, "gRPC stream task capacity exceeded");
        }
        StreamPermit permit = new StreamPermit(streamCapacity);

        long now = System.currentTimeMillis();
''', 1)
# Add release to pre-transport persistence failures.
text = text.replace(
'''        try {
            states.createWorking(taskId, now);
        } catch (Exception failure) {
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!states.acquireWorker(taskId, workerOwner, leaseUntil, now)) {
            tasks.delete(taskId);
            throw new McpServiceException(-32603, "Failed to acquire gRPC stream task worker");
        }

        AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef = new AtomicReference<>();
        AtomicBoolean cancelRequested = new AtomicBoolean();
        StreamCollector collector = new StreamCollector(taskId, workerOwner, leaseUntil, callRef, cancelRequested);
''',
'''        try {
            states.createWorking(taskId, now);
        } catch (Exception failure) {
            permit.release();
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!states.acquireWorker(taskId, workerOwner, leaseUntil, now)) {
            permit.release();
            tasks.delete(taskId);
            throw new McpServiceException(-32603, "Failed to acquire gRPC stream task worker");
        }

        AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef = new AtomicReference<>();
        AtomicBoolean cancelRequested = new AtomicBoolean();
        StreamCollector collector = new StreamCollector(taskId, workerOwner, leaseUntil, callRef, cancelRequested, permit);
''', 1)
old_invoke = '''        try {
            GrpcServerStreamingInvoker.StreamCall call = invoker.invokeServerStream(
                    current, tool.snapshot(), tool.method(), arguments, collector);
            callRef.set(call);
            activeCalls.put(taskId, call);
            if (cancelRequested.get() || states.get(taskId).map(state -> state.status() != GrpcStreamTaskState.Status.WORKING)
                    .orElse(true)) {
                activeCalls.remove(taskId, call);
                call.cancel();
            }
        } catch (IllegalArgumentException badArguments) {
            states.cancel(taskId, System.currentTimeMillis());
            tasks.delete(taskId);
            throw new McpServiceException(-32602, "Invalid gRPC stream arguments");
        } catch (GrpcInvocationException transportFailure) {
            states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
        } catch (Exception transportFailure) {
            states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
        }
'''
new_invoke = '''        try {
            GrpcServerStreamingInvoker.StreamCall call = invoker.invokeServerStream(
                    current, tool.snapshot(), tool.method(), arguments, collector);
            callRef.set(call);
            if (cancelRequested.get() || states.get(taskId).map(state -> state.status() != GrpcStreamTaskState.Status.WORKING)
                    .orElse(true)) {
                call.cancel();
                permit.release();
            } else {
                activeStreams.put(taskId, new ActiveStream(call, permit));
            }
        } catch (IllegalArgumentException badArguments) {
            permit.release();
            states.cancel(taskId, System.currentTimeMillis());
            tasks.delete(taskId);
            throw new McpServiceException(-32602, "Invalid gRPC stream arguments");
        } catch (GrpcInvocationException transportFailure) {
            permit.release();
            states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
        } catch (Exception transportFailure) {
            permit.release();
            states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
        }
'''
if old_invoke not in text: raise SystemExit('stream invocation block missing')
text = text.replace(old_invoke, new_invoke, 1)
old_cancel = '''        states.cancel(authorized.binding().id(), System.currentTimeMillis());
        GrpcServerStreamingInvoker.StreamCall call = activeCalls.remove(authorized.binding().id());
        if (call != null) call.cancel();
'''
new_cancel = '''        states.cancel(authorized.binding().id(), System.currentTimeMillis());
        ActiveStream active = activeStreams.remove(authorized.binding().id());
        if (active != null) {
            try { active.call().cancel(); } finally { active.permit().release(); }
        }
'''
if old_cancel not in text: raise SystemExit('cancel block missing')
text = text.replace(old_cancel, new_cancel, 1)
# Collector fields and constructor.
text = text.replace(
'''        private final AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef;
        private final AtomicBoolean cancelRequested;
        private final ArrayNode messages = JSON.createArrayNode();
''',
'''        private final AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef;
        private final AtomicBoolean cancelRequested;
        private final StreamPermit permit;
        private final ArrayNode messages = JSON.createArrayNode();
''', 1)
text = text.replace(
'''        private StreamCollector(String taskId, String owner, long leaseUntil,
                                AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef,
                                AtomicBoolean cancelRequested) {
            this.taskId = taskId;
            this.owner = owner;
            this.leaseUntil = leaseUntil;
            this.callRef = callRef;
            this.cancelRequested = cancelRequested;
        }
''',
'''        private StreamCollector(String taskId, String owner, long leaseUntil,
                                AtomicReference<GrpcServerStreamingInvoker.StreamCall> callRef,
                                AtomicBoolean cancelRequested, StreamPermit permit) {
            this.taskId = taskId;
            this.owner = owner;
            this.leaseUntil = leaseUntil;
            this.callRef = callRef;
            this.cancelRequested = cancelRequested;
            this.permit = permit;
        }
''', 1)
text = text.replace('                activeCalls.remove(taskId);\n', '                releaseActive(taskId, permit);\n', 1)
text = text.replace('            finally { activeCalls.remove(taskId); }\n', '            finally { releaseActive(taskId, permit); }\n', 1)
text = text.replace('                activeCalls.remove(taskId);\n                if (cancel) requestCancel();\n',
                    '                releaseActive(taskId, permit);\n                if (cancel) requestCancel();\n', 1)
# Add helpers before notFound.
helper_anchor = '    private static McpServiceException notFound() { return new McpServiceException(-32602, "Task not found"); }\n'
if helper_anchor not in text: raise SystemExit('helper anchor missing')
helpers = '''    private void releaseActive(String taskId, StreamPermit permit) {
        ActiveStream active = activeStreams.remove(taskId);
        if (active != null) active.permit().release();
        permit.release();
    }

    private record ActiveStream(GrpcServerStreamingInvoker.StreamCall call, StreamPermit permit) {}

    private static final class StreamPermit {
        private final Semaphore capacity;
        private final AtomicBoolean released = new AtomicBoolean();
        private StreamPermit(Semaphore capacity) { this.capacity = capacity; }
        private void release() {
            if (released.compareAndSet(false, true)) capacity.release();
        }
    }

'''
text = text.replace(helper_anchor, helpers + helper_anchor, 1)
path.write_text(text)

# Extend existing service test with capacity reclamation.
test = Path('core/src/test/java/icu/funkye/clever/grpc/GrpcStreamTaskServiceTest.java')
t = test.read_text()
anchor = '''    @Test
    void cancelIsIdempotentAndTaskHandleCannotCrossCreatorBoundary() throws Exception {
'''
if anchor not in t: raise SystemExit('test insertion anchor missing')
capacity_test = r'''    @Test
    void activeStreamCapacityRejectsExcessAndIsReclaimedAfterCompletion() throws Exception {
        GrpcStreamTaskService bounded = new GrpcStreamTaskService(tasks, states, services, null, invoker, 1);
        JsonNode first = bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        assertThat(first.path("status").asText()).isEqualTo("working");

        assertThatThrownBy(() -> bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null))
                .isInstanceOf(McpServiceException.class)
                .hasMessage("gRPC stream task capacity exceeded");

        invoker.complete();
        JsonNode next = bounded.start(binding, JSON.createObjectNode(), taskParams(), request("user-1"), null);
        assertThat(next.path("status").asText()).isEqualTo("working");
        bounded.cancel(taskParams(next.path("taskId").asText()), request("user-1"), null);
    }

'''
t = t.replace(anchor, capacity_test + anchor, 1)
test.write_text(t)
