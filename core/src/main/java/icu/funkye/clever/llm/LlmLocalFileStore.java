package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader.FileBinding;

import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/** File ownership overlay. Unconfirmed provider IDs are never usable as file inputs or downloads. */
public final class LlmLocalFileStore implements LlmFileStore {
    private final ReentrantLock lock = new ReentrantLock();

    private record Overlay(FileBinding binding, boolean persisted, boolean removed, long committedNanos) {}

    private final LlmFileStore durable;
    private final LlmResourceWriteQueue queue;
    private final Supplier<JdbcLlmResourceSnapshotLoader.Snapshot> resources;
    private final Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization;
    private final Map<String, Overlay> overlay = new HashMap<>();

    public LlmLocalFileStore(
            LlmFileStore durable,
            LlmResourceWriteQueue queue,
            Supplier<JdbcLlmResourceSnapshotLoader.Snapshot> resources,
            Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization) {
        this.durable = durable;
        this.queue = queue;
        this.resources = resources;
        this.authorization = authorization;
    }

    LlmResourceWriteQueue.Reservation reserve() {
        lock.lock();
        try {
            reconcile(resources.get());
            return queue.reserve();
        } finally {
            lock.unlock();
        }
    }

    void insert(Entry entry, LlmResourceWriteQueue.Reservation reservation) {
        lock.lock();
        try {
            JdbcLlmResourceSnapshotLoader.Snapshot snapshot;
            try {
                snapshot = resources.get();
            } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException expiredAfterDispatch) {
                // The reserved write still has to be recorded after a successful upstream mutation.
                // Pending handles stay hidden until the durable uniqueness check succeeds.
                snapshot = null;
            }
            boolean duplicate = (snapshot != null
                            && snapshot.files().values().stream().anyMatch(value -> sameUpstream(value.entry(), entry)))
                    || overlay.values().stream()
                            .anyMatch(value -> sameUpstream(value.binding().entry(), entry));
            if ((snapshot != null && snapshot.files().containsKey(entry.id()))
                    || overlay.containsKey(entry.id())
                    || duplicate) throw new IllegalStateException("File binding already exists");
            var pending = new Overlay(new FileBinding(entry, null, false), false, false, 0);
            overlay.put(entry.id(), pending);
            try {
                reservation.submit(() -> {
                    try {
                        durable.insert(entry);
                    } catch (SQLException failure) {
                        if (durable.find(entry.teamId(), entry.id())
                                .filter(entry::equals)
                                .isEmpty()) {
                            if (!durable.hasFileBinding(entry.providerId(), entry.upstreamId())
                                    && !LlmResourceWriteQueue.rejectedBinding(failure)) throw failure;
                            LlmResourceWriteQueue.reportRejectedBinding();
                            reject(entry);
                            return;
                        }
                    }
                    committed(entry.id(), pending);
                });
            } catch (RuntimeException failure) {
                overlay.remove(entry.id(), pending);
                throw failure;
            }
        } finally {
            lock.unlock();
        }
    }

    record DeleteReservation(FileBinding binding, LlmResourceWriteQueue.Reservation ticket) implements AutoCloseable {
        @Override
        public void close() {
            ticket.close();
        }
    }

    DeleteReservation reserveDelete(String team, String id) {
        lock.lock();
        try {
            var snapshot = resources.get();
            reconcile(snapshot);
            var binding = binding(snapshot, id);
            if (binding == null
                    || binding.deleted()
                    || !team.equals(binding.entry().teamId())
                    || !confirmed(id)) return null;
            var ticket = queue.reserve();
            return ticket == null ? null : new DeleteReservation(binding, ticket);
        } finally {
            lock.unlock();
        }
    }

    boolean remove(DeleteReservation reservation) {
        lock.lock();
        try {
            var binding = reservation.binding();
            var entry = binding.entry();
            var previous = overlay.get(entry.id());
            if (previous != null && previous.removed()) return false;
            var pending = new Overlay(new FileBinding(entry, binding.sourceJobId(), true), false, true, 0);
            overlay.put(entry.id(), pending);
            try {
                reservation.ticket().submit(() -> {
                    durable.remove(entry.teamId(), entry.id());
                    committed(entry.id(), pending);
                });
            } catch (RuntimeException failure) {
                if (previous == null) overlay.remove(entry.id(), pending);
                else overlay.replace(entry.id(), pending, previous);
                throw failure;
            }
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void committed(String id, Overlay expected) {
        lock.lock();
        try {
            overlay.replace(id, expected, new Overlay(expected.binding(), true, expected.removed(), System.nanoTime()));
        } finally {
            lock.unlock();
        }
    }

    private void reject(Entry entry) {
        lock.lock();
        try {
            var current = overlay.get(entry.id());
            if (current != null && current.binding().entry().equals(entry)) overlay.remove(entry.id());
        } finally {
            lock.unlock();
        }
    }

    private static boolean sameUpstream(Entry left, Entry right) {
        return left.providerId().equals(right.providerId()) && left.upstreamId().equals(right.upstreamId());
    }

    private void reconcile(JdbcLlmResourceSnapshotLoader.Snapshot snapshot) {
        overlay.entrySet().removeIf(item -> {
            var value = item.getValue();
            if (!value.persisted()) return false;
            var saved = snapshot.files().get(item.getKey());
            if (value.removed())
                return saved != null
                                && saved.deleted()
                                && saved.entry().equals(value.binding().entry())
                                && java.util.Objects.equals(
                                        saved.sourceJobId(), value.binding().sourceJobId())
                        || saved == null && snapshot.startedNanos() - value.committedNanos() > 0;
            return saved != null && saved.equals(value.binding());
        });
    }

    private FileBinding binding(JdbcLlmResourceSnapshotLoader.Snapshot snapshot, String id) {
        var local = overlay.get(id);
        return local == null ? snapshot.files().get(id) : local.binding();
    }

    private boolean confirmed(String id) {
        var local = overlay.get(id);
        return local == null || local.persisted();
    }

    private JdbcLlmResourceSnapshotLoader.Snapshot view(JdbcLlmResourceSnapshotLoader.Snapshot snapshot) {
        var files = new HashMap<>(snapshot.files());
        overlay.forEach((id, value) -> files.put(id, value.binding()));
        return new JdbcLlmResourceSnapshotLoader.Snapshot(files, snapshot.jobs(), Map.of(), snapshot.startedNanos());
    }

    @Override
    public Optional<Entry> find(String team, String id) {
        lock.lock();
        try {
            var snapshot = resources.get();
            reconcile(snapshot);
            var binding = binding(snapshot, id);
            return binding == null
                            || binding.deleted()
                            || !team.equals(binding.entry().teamId())
                            || !confirmed(id)
                    ? Optional.empty()
                    : Optional.of(binding.entry());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Map<String, Entry> findVisible(String team, String caller, Set<String> ids) {
        lock.lock();
        try {
            if (ids.size() > MAX_LOOKUP_IDS) throw new IllegalArgumentException("Too many file IDs");
            var snapshot = resources.get();
            reconcile(snapshot);
            var view = view(snapshot);
            var auth = authorization.get();
            long now = Instant.now().getEpochSecond();
            var result = new HashMap<String, Entry>();
            for (String id : ids) {
                if (confirmed(id) && LlmResourceVisibility.file(view, auth, team, caller, id, now))
                    result.put(id, view.files().get(id).entry());
            }
            return Map.copyOf(result);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean originVisible(String team, String caller, String id) {
        lock.lock();
        try {
            var snapshot = resources.get();
            reconcile(snapshot);
            var binding = binding(snapshot, id);
            if (binding == null
                    || binding.deleted()
                    || !team.equals(binding.entry().teamId())
                    || !confirmed(id)) return false;
            return binding.sourceJobId() == null
                    || LlmResourceVisibility.job(
                            view(snapshot),
                            authorization.get(),
                            team,
                            caller,
                            binding.sourceJobId(),
                            Instant.now().getEpochSecond());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public Page list(String team, String caller, String purpose, String after, boolean ascending, int limit) {
        lock.lock();
        try {
            if (limit < 1 || limit > 10_000) throw new IllegalArgumentException("Invalid file page size");
            var snapshot = resources.get();
            reconcile(snapshot);
            var view = view(snapshot);
            var auth = authorization.get();
            long now = Instant.now().getEpochSecond();
            var entries = new ArrayList<Entry>();
            for (var binding : view.files().values()) {
                var entry = binding.entry();
                if ((purpose == null || purpose.equals(entry.purpose()))
                        && confirmed(entry.id())
                        && LlmResourceVisibility.file(view, auth, team, caller, entry.id(), now)) entries.add(entry);
            }
            Comparator<Entry> order = Comparator.comparingLong(Entry::createdAt).thenComparing(Entry::id);
            entries.sort(ascending ? order : order.reversed());
            int start = 0;
            if (after != null) {
                int index = -1;
                for (int i = 0; i < entries.size(); i++)
                    if (after.equals(entries.get(i).id())) {
                        index = i;
                        break;
                    }
                if (index < 0) throw new NoSuchElementException();
                start = index + 1;
            }
            int end = Math.min(entries.size(), start + limit);
            return new Page(entries.subList(start, end), end < entries.size());
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void insert(Entry file) {
        throw new UnsupportedOperationException("A file write reservation is required");
    }

    @Override
    public boolean remove(String team, String id) {
        throw new UnsupportedOperationException("A file write reservation is required");
    }
}
