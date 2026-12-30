package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/** Receipts owned by one ordinary inference loop. No cross-request lookup by ID. */
final class LlmRequestQuota {
    private final Thread owner = Thread.currentThread();
    private final String requestId;
    private final Set<Receipt> paid = new HashSet<>();
    private int admitted;
    private LlmUsageStore.Key activeRoot;
    private Ticket latest;

    private LlmRequestQuota(String requestId) {
        this.requestId = requestId;
    }

    static LlmRequestQuota forRequest(JdbcLlmQuotaSnapshot snapshot, String team, String requestId) {
        if (snapshot != null) {
            for (var policy : snapshot.policies().getOrDefault(team, List.of())) {
                var limits = policy.definition().limits();
                if (limits != null && limits.sharesRequests()) return new LlmRequestQuota(requestId);
            }
        }
        return null;
    }

    Ticket issue(LlmUsageStore.Key key) {
        return issue(key, key);
    }

    Ticket forDispatch(LlmUsageStore.Key root, LlmUsageStore.Key key, boolean retrieval) {
        if (root == key) return issue(key);
        // Split embeddings also dispatch multiple keys. They never share a retrieval charge.
        return retrieval ? redrive(root, key) : null;
    }

    Ticket redrive(LlmUsageStore.Key root, LlmUsageStore.Key key) {
        // Only the dispatch closure that owns the admitted root may hand off its next round.
        if (activeRoot == null || root != activeRoot || key.attempt() != admitted + 1) return null;
        return issue(root, key);
    }

    private Ticket issue(LlmUsageStore.Key root, LlmUsageStore.Key key) {
        // A pre-dispatch rejection can try another target with the same ordinal and a new key.
        if (Thread.currentThread() != owner || !requestId.equals(key.requestId()) || key.attempt() <= admitted)
            return null;
        latest = new Ticket(root, key);
        return latest;
    }

    final class Ticket {
        private final ReentrantLock lock = new ReentrantLock();

        private final LlmUsageStore.Key root;
        private final LlmUsageStore.Key key;
        private boolean consumed;

        private Ticket(LlmUsageStore.Key root, LlmUsageStore.Key key) {
            this.root = root;
            this.key = key;
        }

        Claim claim(LlmUsageStore.Key actual) {
            lock.lock();
            try {
                if (consumed) return null;
                consumed = true;
                // Consume even a mismatched handoff. Unrecognized attempts pay normally.
                if (Thread.currentThread() != owner || key != actual || latest != this) return null;
                return new Claim(root, key.attempt());
            } finally {
                lock.unlock();
            }
        }

        void discard() {
            lock.lock();
            try {
                consumed = true;
            } finally {
                lock.unlock();
            }
        }
    }

    private record Receipt(
            String policy,
            long revision,
            String group,
            String team,
            String caller,
            String model,
            long modelVersion,
            String member,
            Turn turn) {}

    // Model includes the selected provider, upstream model, credential account and trusted tags.
    private record Turn(int firstAttempt, LlmRegistry.Model target) {}

    /** Lives only until the enclosing admission returns. A refusal discards all proposed receipts. */
    final class Claim {
        private final LlmUsageStore.Key root;
        private final int ordinal;
        private final List<Receipt> pending = new ArrayList<>();

        private Claim(LlmUsageStore.Key root, int ordinal) {
            this.root = root;
            this.ordinal = ordinal;
        }

        boolean alreadyPaid(LlmQuotaPolicy policy, String group, String credential, LlmRegistry.Model model) {
            boolean turn = policy.definition().limits().ccrTurn();
            boolean redrive = ordinal != root.attempt();
            // Ordinary retry policies never cover a continuation, even beside a turn policy.
            if (redrive && !turn) return false;
            var receipt = new Receipt(
                    policy.id(),
                    policy.version(),
                    group,
                    model.teamId(),
                    credential,
                    model.id(),
                    model.version(),
                    model.selectedMemberId(),
                    turn ? new Turn(root.attempt(), model) : null);
            if (paid.contains(receipt)) return true;
            // A new policy revision or a changed target must pay. Only the root can prepay.
            if (!redrive) pending.add(receipt);
            return false;
        }

        void confirm() {
            paid.addAll(pending);
            activeRoot = root;
            admitted = ordinal;
        }
    }
}
