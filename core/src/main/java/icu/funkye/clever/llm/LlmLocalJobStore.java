package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmCompositeSnapshotLoader;
import icu.funkye.clever.persistence.jdbc.JdbcLlmResourceSnapshotLoader;

import java.sql.SQLException;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

/** Local job state backed by an ordered asynchronous writer and immutable database snapshots. */
public final class LlmLocalJobStore implements LlmJobStore {
    private record Overlay(Entry entry, boolean persisted, boolean confirmed, List<LlmFileStore.Entry> outputs) {}

    private final LlmJobStore durable;
    private final LlmFileStore durableFiles;
    private final LlmResourceWriteQueue queue;
    private final Supplier<JdbcLlmResourceSnapshotLoader.Snapshot> resources;
    private final Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization;
    private final Map<String, Overlay> overlay = new HashMap<>();
    private final Map<String, Map<String, String>> events = new HashMap<>();

    public LlmLocalJobStore(
            LlmJobStore durable,
            LlmFileStore durableFiles,
            LlmResourceWriteQueue queue,
            Supplier<JdbcLlmResourceSnapshotLoader.Snapshot> resources,
            Supplier<JdbcLlmCompositeSnapshotLoader.Snapshot> authorization) {
        this.durable = durable;
        this.durableFiles = durableFiles;
        this.queue = queue;
        this.resources = resources;
        this.authorization = authorization;
    }

    synchronized LlmResourceWriteQueue.Reservation reserve() {
        reconcile(resources.get());
        return queue.reserve();
    }

    synchronized void insert(Entry entry, List<LlmFileStore.Entry> outputs, LlmResourceWriteQueue.Reservation ticket) {
        JdbcLlmResourceSnapshotLoader.Snapshot snapshot;
        try {
            snapshot = resources.get();
        } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException expiredAfterDispatch) {
            // The request reserved capacity and passed its fence before dispatch; the durable
            // uniqueness check protects the unconfirmed handle while its write is queued.
            snapshot = null;
        }
        if ((snapshot != null && snapshot.jobs().containsKey(entry.id()))
                || overlay.containsKey(entry.id())
                || (snapshot != null && snapshot.jobs().values().stream().anyMatch(value -> sameUpstream(value, entry)))
                || overlay.values().stream().anyMatch(value -> sameUpstream(value.entry(), entry)))
            throw new IllegalStateException("Job binding already exists");
        var pending = new Overlay(entry, false, false, List.copyOf(outputs));
        overlay.put(entry.id(), pending);
        try {
            ticket.submit(() -> {
                try {
                    durable.insert(entry, outputs);
                } catch (SQLException failure) {
                    if (durable.findBound(entry.teamId(), entry.kind(), entry.id())
                            .filter(entry::equals)
                            .isEmpty()) {
                        if (!durable.hasJobBinding(entry.kind(), entry.providerId(), entry.upstreamId())
                                && !conflictingOutput(entry, outputs)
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
    }

    synchronized Entry update(
            Entry observed,
            Snapshot value,
            List<LlmFileStore.Entry> outputs,
            LlmResourceWriteQueue.Reservation ticket) {
        var previous = overlay.get(observed.id());
        Entry current = previous == null ? observed : previous.entry();
        // A different poll may have committed a terminal state after this request selected its job.
        // Prefer that already-loaded state without borrowing JDBC; an in-flight upstream result can
        // still be queued if the snapshot expires after dispatch.
        try {
            var snapshot = resources.get();
            var saved = snapshot.jobs().get(observed.id());
            if (saved != null
                    && saved.teamId().equals(observed.teamId())
                    && sameUpstream(saved, observed)
                    && saved.revision() > current.revision()) current = saved;
        } catch (icu.funkye.clever.snapshot.BoundedSnapshot.SnapshotUnavailableException expired) {
            // The database writer will resolve concurrent terminal outcomes after recovery.
        }
        if (!current.teamId().equals(observed.teamId())) throw new IllegalStateException("Job ownership changed");
        if (current.snapshot().terminal() || (!value.terminal() && current.revision() != observed.revision()))
            return current;
        var next = new Entry(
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
        var pending = new Overlay(next, false, previous == null || previous.confirmed(), List.copyOf(outputs));
        var selected = current;
        overlay.put(next.id(), pending);
        try {
            ticket.submit(() -> {
                if (!present(selected)) return;
                try {
                    committed(next.id(), pending, durable.update(selected, value, outputs), false);
                } catch (SQLException failure) {
                    if (!conflictingOutput(selected, outputs) && !LlmResourceWriteQueue.rejectedBinding(failure))
                        throw failure;
                    LlmResourceWriteQueue.reportRejectedBinding();
                    reject(selected);
                } catch (NoSuchElementException removed) {
                    LlmResourceWriteQueue.reportRejectedBinding();
                    reject(selected);
                }
            });
        } catch (RuntimeException failure) {
            if (previous == null) overlay.remove(next.id(), pending);
            else overlay.replace(next.id(), pending, previous);
            throw failure;
        }
        return next;
    }

    private boolean conflictingOutput(Entry entry, List<LlmFileStore.Entry> outputs) throws SQLException {
        for (var file : outputs)
            if (durableFiles.hasFileBinding(file.providerId(), file.upstreamId())
                    && !durable.knowsOutput(entry.teamId(), entry.id(), file.id(), file.upstreamId())) return true;
        return false;
    }

    private static boolean sameUpstream(Entry a, Entry b) {
        return a.kind().equals(b.kind())
                && a.providerId().equals(b.providerId())
                && a.upstreamId().equals(b.upstreamId());
    }

    private synchronized boolean present(Entry entry) {
        var current = overlay.get(entry.id());
        return current != null
                && current.entry().teamId().equals(entry.teamId())
                && sameUpstream(current.entry(), entry);
    }

    private synchronized void reject(Entry entry) {
        var current = overlay.get(entry.id());
        if (current != null && current.entry().teamId().equals(entry.teamId()) && sameUpstream(current.entry(), entry))
            overlay.remove(entry.id());
    }

    private synchronized void committed(String id, Overlay expected, Entry winner, boolean binding) {
        var current = overlay.get(id);
        if (current == null) return;
        if (current.entry().equals(expected.entry()))
            overlay.put(id, new Overlay(winner, true, true, expected.outputs()));
        else if (binding && sameUpstream(current.entry(), winner))
            overlay.put(id, new Overlay(current.entry(), current.persisted(), true, current.outputs()));
    }

    private void reconcile(JdbcLlmResourceSnapshotLoader.Snapshot snapshot) {
        overlay.entrySet().removeIf(item -> {
            var local = item.getValue();
            var saved = snapshot.jobs().get(item.getKey());
            return local.persisted()
                    && saved != null
                    && saved.teamId().equals(local.entry().teamId())
                    && sameUpstream(saved, local.entry())
                    && saved.revision() >= local.entry().revision();
        });
        events.entrySet().removeIf(item -> snapshot.events()
                .getOrDefault(item.getKey(), Map.of())
                .entrySet()
                .containsAll(item.getValue().entrySet()));
    }

    private JdbcLlmResourceSnapshotLoader.Snapshot view(JdbcLlmResourceSnapshotLoader.Snapshot snapshot) {
        var jobs = new HashMap<>(snapshot.jobs());
        overlay.forEach((id, value) -> {
            if (value.confirmed()) jobs.put(id, value.entry());
        });
        return new JdbcLlmResourceSnapshotLoader.Snapshot(
                snapshot.files(), jobs, snapshot.events(), snapshot.startedNanos());
    }

    private Optional<Entry> lookup(
            JdbcLlmResourceSnapshotLoader.Snapshot snapshot, String team, String kind, String id) {
        var pending = overlay.get(id);
        var entry = pending == null ? snapshot.jobs().get(id) : pending.confirmed() ? pending.entry() : null;
        return entry != null && entry.teamId().equals(team) && entry.kind().equals(kind)
                ? Optional.of(entry)
                : Optional.empty();
    }

    @Override
    public synchronized Optional<Entry> findBound(String team, String kind, String id) {
        var snapshot = resources.get();
        reconcile(snapshot);
        return lookup(snapshot, team, kind, id);
    }

    @Override
    public synchronized Optional<Entry> find(String team, String caller, String kind, String id) {
        var snapshot = resources.get();
        reconcile(snapshot);
        var found = lookup(snapshot, team, kind, id);
        return found.isPresent()
                        && LlmResourceVisibility.job(
                                view(snapshot),
                                authorization.get(),
                                team,
                                caller,
                                id,
                                Instant.now().getEpochSecond())
                ? found
                : Optional.empty();
    }

    @Override
    public synchronized Page list(String team, String caller, String kind, String after, int limit) {
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid job page size");
        var snapshot = resources.get();
        reconcile(snapshot);
        var view = view(snapshot);
        var auth = authorization.get();
        long now = Instant.now().getEpochSecond();
        var entries = new ArrayList<Entry>();
        for (var entry : view.jobs().values())
            if (kind.equals(entry.kind()) && LlmResourceVisibility.job(view, auth, team, caller, entry.id(), now))
                entries.add(entry);
        entries.sort(Comparator.comparingLong(Entry::createdAt)
                .thenComparing(Entry::id)
                .reversed());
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
    }

    @Override
    public synchronized boolean knowsOutput(String team, String job, String id, String upstream) {
        var snapshot = resources.get();
        reconcile(snapshot);
        var file = snapshot.files().get(id);
        if (file != null
                && team.equals(file.entry().teamId())
                && job.equals(file.sourceJobId())
                && upstream.equals(file.entry().upstreamId())) return true;
        var local = overlay.get(job);
        return local != null
                && local.persisted()
                && local.entry().teamId().equals(team)
                && local.outputs().stream()
                        .anyMatch(e -> e.id().equals(id) && e.upstreamId().equals(upstream));
    }

    synchronized void rememberEvents(
            String team, String job, Map<String, String> cursors, LlmResourceWriteQueue.Reservation ticket) {
        if (cursors.size() > 100) throw new IllegalArgumentException("Too many job events");
        var local = events.computeIfAbsent(job, ignored -> new HashMap<>());
        cursors.forEach((key, value) -> {
            if (local.containsKey(key) && !local.get(key).equals(value))
                throw new IllegalStateException("Conflicting cursor");
        });
        var previous = new HashMap<>(local);
        local.putAll(cursors);
        try {
            ticket.submit(() -> {
                try {
                    durable.rememberEvents(team, job, cursors);
                } catch (NoSuchElementException removed) {
                    LlmResourceWriteQueue.reportRejectedBinding();
                    forgetEvents(job);
                } catch (SQLException failure) {
                    if (!LlmResourceWriteQueue.rejectedBinding(failure) && !conflictingEvent(team, job, cursors))
                        throw failure;
                    LlmResourceWriteQueue.reportRejectedBinding();
                    forgetEvents(job);
                }
            });
        } catch (RuntimeException failure) {
            events.put(job, previous);
            throw failure;
        }
    }

    private boolean conflictingEvent(String team, String job, Map<String, String> cursors) throws SQLException {
        for (var item : cursors.entrySet()) {
            var existing = durable.eventCursor(team, job, item.getKey());
            if (existing.isPresent() && !existing.orElseThrow().equals(item.getValue())) return true;
        }
        return false;
    }

    private synchronized void forgetEvents(String job) {
        events.remove(job);
    }

    @Override
    public synchronized Optional<String> eventCursor(String team, String job, String id) {
        var snapshot = resources.get();
        reconcile(snapshot);
        var bound = lookup(snapshot, team, "fine_tuning", job).orElse(null);
        if (bound == null) return Optional.empty();
        return Optional.ofNullable(events.getOrDefault(job, Map.of())
                .getOrDefault(id, snapshot.events().getOrDefault(job, Map.of()).get(id)));
    }

    @Override
    public void insert(Entry entry, List<LlmFileStore.Entry> outputs) {
        throw new UnsupportedOperationException("A job write reservation is required");
    }

    @Override
    public Entry update(Entry entry, Snapshot value, List<LlmFileStore.Entry> outputs) {
        throw new UnsupportedOperationException("A job write reservation is required");
    }

    @Override
    public void rememberEvents(String team, String job, Map<String, String> cursors) {
        throw new UnsupportedOperationException("A job write reservation is required");
    }
}
