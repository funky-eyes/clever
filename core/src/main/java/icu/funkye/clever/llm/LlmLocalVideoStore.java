package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;

import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** Local overlay for video bindings, reconciled against a background database snapshot. */
public final class LlmLocalVideoStore implements LlmJobStore {
    private final ReentrantLock lock = new ReentrantLock();

    private record Overlay(Entry entry, boolean persisted, boolean bindingConfirmed) {}

    private final LlmJobStore durable;
    private final LlmResourceWriteQueue queue;
    private final Supplier<Map<String, Entry>> videos;
    private final Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization;
    private final Map<String, Overlay> overlay = new HashMap<>();

    public LlmLocalVideoStore(
            LlmJobStore durable,
            LlmResourceWriteQueue queue,
            Supplier<Map<String, Entry>> videos,
            Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization) {
        this.durable = durable;
        this.queue = queue;
        this.videos = videos;
        this.authorization = authorization;
    }

    LlmResourceWriteQueue.Reservation reserve() {
        lock.lock();
        try {
            reconcile(videos.get());
            return queue.reserve();
        } finally {
            lock.unlock();
        }
    }

    void insert(Entry entry, LlmResourceWriteQueue.Reservation reservation) {
        lock.lock();
        try {
            Map<String, Entry> snapshot;
            try {
                snapshot = videos.get();
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException expiredAfterDispatch) {
                // A successful mutation already passed the pre-dispatch fence. Preserve its reserved
                // write; uncorrelated provider handles remain hidden until durable confirmation.
                snapshot = Map.of();
            }
            boolean duplicate = snapshot.values().stream().anyMatch(saved -> sameUpstream(saved, entry))
                    || overlay.values().stream().anyMatch(saved -> sameUpstream(saved.entry(), entry));
            if (!"video".equals(entry.kind())
                    || snapshot.containsKey(entry.id())
                    || overlay.containsKey(entry.id())
                    || duplicate)
                throw new IllegalStateException("Video binding already exists or has an invalid kind");
            var pending = new Overlay(entry, false, false);
            overlay.put(entry.id(), pending);
            try {
                reservation.submit(() -> {
                    try {
                        durable.insert(entry);
                    } catch (SQLException failure) {
                        if (durable.findBound(entry.teamId(), "video", entry.id())
                                .filter(entry::equals)
                                .isEmpty()) {
                            if (!durable.hasVideoBinding(entry.providerId(), entry.upstreamId())
                                    && !LlmResourceWriteQueue.rejectedBinding(failure)) throw failure;
                            LlmResourceWriteQueue.reportRejectedBinding();
                            reject(entry);
                            return;
                        }
                    }
                    committed(entry.id(), pending, entry, true);
                });
            } catch (RuntimeException failure) {
                overlay.remove(entry.id(), pending);
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    private static boolean sameUpstream(Entry left, Entry right) {
        return left.providerId().equals(right.providerId()) && left.upstreamId().equals(right.upstreamId());
    }

    Entry update(Entry observed, Snapshot value, LlmResourceWriteQueue.Reservation reservation) {
        lock.lock();
        try {
            var pendingCurrent = overlay.get(observed.id());
            Entry current = pendingCurrent == null ? observed : pendingCurrent.entry();
            if (!current.teamId().equals(observed.teamId())) throw new IllegalStateException("Video ownership changed");
            if (current.snapshot().terminal() || (!value.terminal() && current.revision() != observed.revision()))
                return current;
            Entry next = new Entry(
                    current.id(),
                    current.kind(),
                    current.teamId(),
                    current.callerId(),
                    current.alias(),
                    current.modelId(),
                    current.providerId(),
                    current.providerVersion(),
                    current.providerModel(),
                    current.upstreamId(),
                    current.inputs(),
                    current.createdAt(),
                    current.revision() + 1,
                    value);
            var pending = new Overlay(next, false, pendingCurrent == null || pendingCurrent.bindingConfirmed());
            var previous = overlay.put(next.id(), pending);
            try {
                reservation.submit(() -> {
                    if (stillPresent(current)) {
                        try {
                            committed(next.id(), pending, durable.update(current, value), false);
                        } catch (java.util.NoSuchElementException removed) {
                            LlmResourceWriteQueue.reportRejectedBinding();
                            reject(current);
                        }
                    }
                });
            } catch (RuntimeException failure) {
                if (previous == null) overlay.remove(next.id(), pending);
                else overlay.replace(next.id(), pending, previous);
                throw failure;
            }
            return next;
        } finally {
            lock.unlock();
        }
    }

    private void reject(Entry entry) {
        lock.lock();
        try {
            var current = overlay.get(entry.id());
            if (current != null
                    && current.entry().teamId().equals(entry.teamId())
                    && sameUpstream(current.entry(), entry)) overlay.remove(entry.id());
        } finally {
            lock.unlock();
        }
    }

    private boolean stillPresent(Entry entry) {
        lock.lock();
        try {
            var current = overlay.get(entry.id());
            return current != null
                    && current.entry().teamId().equals(entry.teamId())
                    && sameUpstream(current.entry(), entry);
        } finally {
            lock.unlock();
        }
    }

    private void committed(String id, Overlay expected, Entry winner, boolean binding) {
        lock.lock();
        try {
            var current = overlay.get(id);
            if (current == null) return;
            if (current.entry().equals(expected.entry())) {
                overlay.put(id, new Overlay(winner, true, true));
            } else if (binding && sameUpstream(current.entry(), winner)) {
                overlay.put(id, new Overlay(current.entry(), current.persisted(), true));
            }
        } finally {
            lock.unlock();
        }
    }

    boolean bindingConfirmed(Entry entry) {
        lock.lock();
        try {
            var pending = overlay.get(entry.id());
            if (pending != null)
                return pending.entry().teamId().equals(entry.teamId())
                        && sameUpstream(pending.entry(), entry)
                        && pending.bindingConfirmed();
            var saved = videos.get().get(entry.id());
            return saved != null && saved.teamId().equals(entry.teamId()) && sameUpstream(saved, entry);
        } finally {
            lock.unlock();
        }
    }

    private Optional<Entry> lookup(String team, String id) {
        var snapshot = videos.get();
        reconcile(snapshot);
        var saved = snapshot.get(id);
        var pending = overlay.get(id);
        var result = pending == null ? saved : pending.entry();
        return result != null && team.equals(result.teamId()) ? Optional.of(result) : Optional.empty();
    }

    private void reconcile(Map<String, Entry> snapshot) {
        overlay.entrySet().removeIf(item -> {
            var pending = item.getValue();
            var saved = snapshot.get(item.getKey());
            var entry = pending.entry();
            return pending.persisted()
                    && saved != null
                    && saved.teamId().equals(entry.teamId())
                    && saved.kind().equals(entry.kind())
                    && saved.modelId().equals(entry.modelId())
                    && saved.providerId().equals(entry.providerId())
                    && saved.providerVersion() == entry.providerVersion()
                    && saved.upstreamId().equals(entry.upstreamId())
                    && saved.revision() >= entry.revision();
        });
    }

    @Override
    public Optional<Entry> findBound(String team, String kind, String id) {
        lock.lock();
        try {
            return "video".equals(kind) ? lookup(team, id) : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Optional<Entry> find(String team, String caller, String kind, String id) {
        lock.lock();
        try {
            if (!"video".equals(kind)) return Optional.empty();
            var entry = lookup(team, id);
            if (entry.isEmpty()) return entry;
            var value = entry.orElseThrow();
            var generation = authorization.get();
            try {
                // The request boundary also verifies the signed bearer and bootstrap trust anchor.
                generation
                        .authentication()
                        .resourceCaller(caller, team, java.time.Instant.now().getEpochSecond(), true);
            } catch (icu.funkye.clever.auth.AuthenticationException denied) {
                return Optional.empty();
            }
            boolean visible = generation.routes().resolve(caller, team, value.alias()).stream()
                    .anyMatch(route -> route.modelId().equals(value.modelId())
                            && route.providerId().equals(value.providerId())
                            && route.providerVersion() == value.providerVersion()
                            && value.alias().equals(route.registrationAlias())
                            && route.providerModel().equals(value.providerModel())
                            && route.capability() == LlmRegistry.Capability.VIDEO
                            && LlmRegistry.supportsModel(route.adapter(), route.capability(), route.providerModel()));
            return visible ? entry : Optional.empty();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void insert(Entry entry, List<LlmFileStore.Entry> outputs) {
        throw new UnsupportedOperationException("A video write reservation is required");
    }

    @Override
    public Entry update(Entry observed, Snapshot value, List<LlmFileStore.Entry> outputs) {
        throw new UnsupportedOperationException("A video write reservation is required");
    }

    @Override
    public Page list(String team, String caller, String kind, String after, int limit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean knowsOutput(String team, String job, String id, String upstream) {
        throw new UnsupportedOperationException();
    }

    @Override
    public void rememberEvents(String team, String job, Map<String, String> cursors) {
        throw new UnsupportedOperationException();
    }

    @Override
    public Optional<String> eventCursor(String team, String job, String id) {
        throw new UnsupportedOperationException();
    }
}
