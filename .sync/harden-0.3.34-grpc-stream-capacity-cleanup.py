from pathlib import Path

path = Path('core/src/main/java/icu/funkye/clever/grpc/GrpcStreamTaskService.java')
text = path.read_text()

old_create = '''        tasks.create(binding);
        try {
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
'''
new_create = '''        try {
            tasks.create(binding);
        } catch (Exception | Error failure) {
            permit.release();
            throw failure;
        }
        try {
            states.createWorking(taskId, now);
        } catch (Exception | Error failure) {
            permit.release();
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        final boolean workerAcquired;
        try {
            workerAcquired = states.acquireWorker(taskId, workerOwner, leaseUntil, now);
        } catch (Exception | Error failure) {
            permit.release();
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
        if (!workerAcquired) {
            permit.release();
            tasks.delete(taskId);
            throw new McpServiceException(-32603, "Failed to acquire gRPC stream task worker");
        }
'''
if old_create not in text:
    raise SystemExit('capacity persistence setup block not found')
text = text.replace(old_create, new_create, 1)

old_transport_fail = '''        } catch (GrpcInvocationException transportFailure) {
            permit.release();
            states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
        } catch (Exception transportFailure) {
            permit.release();
            states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
        }
        TaskBinding persisted = tasks.get(taskId)
                .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task persistence failed"));
        GrpcStreamTaskState state = states.get(taskId)
                .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task state persistence failed"));
        return taskJson(persisted, state, true);
'''
new_transport_fail = '''        } catch (GrpcInvocationException transportFailure) {
            permit.release();
            try {
                states.fail(taskId, workerOwner, 0, transportFailure.statusCode(), System.currentTimeMillis());
            } catch (Exception | Error persistenceFailure) {
                try { tasks.delete(taskId); } catch (Exception cleanup) { persistenceFailure.addSuppressed(cleanup); }
                throw persistenceFailure;
            }
        } catch (Exception transportFailure) {
            permit.release();
            try {
                states.fail(taskId, workerOwner, 0, "INTERNAL", System.currentTimeMillis());
            } catch (Exception | Error persistenceFailure) {
                try { tasks.delete(taskId); } catch (Exception cleanup) { persistenceFailure.addSuppressed(cleanup); }
                throw persistenceFailure;
            }
        }
        try {
            TaskBinding persisted = tasks.get(taskId)
                    .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task persistence failed"));
            GrpcStreamTaskState state = states.get(taskId)
                    .orElseThrow(() -> new McpServiceException(-32603, "gRPC stream task state persistence failed"));
            return taskJson(persisted, state, true);
        } catch (Exception | Error failure) {
            ActiveStream active = activeStreams.remove(taskId);
            if (active != null) {
                try { active.call().cancel(); } catch (RuntimeException ignored) { }
                finally { active.permit().release(); }
            } else {
                permit.release();
            }
            try { tasks.delete(taskId); } catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
'''
if old_transport_fail not in text:
    raise SystemExit('capacity transport/final-read block not found')
text = text.replace(old_transport_fail, new_transport_fail, 1)

path.write_text(text)
