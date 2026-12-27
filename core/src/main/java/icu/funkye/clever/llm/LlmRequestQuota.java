package icu.funkye.clever.llm;

import icu.funkye.clever.persistence.jdbc.JdbcLlmQuotaSnapshot;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Receipts owned by one ordinary inference loop. No cross-request lookup by ID. */
final class LlmRequestQuota {
    private final Thread owner = Thread.currentThread();
    private final String requestId;
    private final Set<Receipt> paid = new HashSet<>();
    private int admitted;
    private Ticket latest;

    private LlmRequestQuota(String requestId) {
        this.requestId = requestId;
    }

    static LlmRequestQuota forRequest(JdbcLlmQuotaSnapshot snapshot, String team, String requestId) {
        if (snapshot != null) {
            for (var policy : snapshot.policies().getOrDefault(team, List.of())) {
                var limits = policy.definition().limits();
                if (limits != null && limits.perRequest()) return new LlmRequestQuota(requestId);
            }
        }
        return null;
    }

    Ticket issue(LlmUsageStore.Key key) {
        // A pre-dispatch rejection can try another target with the same ordinal and a new key.
        if (Thread.currentThread() != owner || !requestId.equals(key.requestId()) || key.attempt() <= admitted)
            return null;
        latest = new Ticket(key);
        return latest;
    }

    final class Ticket {
        private final LlmUsageStore.Key key;
        private boolean consumed;

        private Ticket(LlmUsageStore.Key key) {
            this.key = key;
        }

        synchronized Claim claim(LlmUsageStore.Key actual) {
            if (consumed) return null;
            consumed = true;
            // Consume even a mismatched handoff. Unrecognized attempts pay normally.
            if (Thread.currentThread() != owner || key != actual || latest != this) return null;
            return new Claim(key.attempt());
        }

        synchronized void discard() {
            consumed = true;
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
            String member) {}

    /** Lives only until the enclosing admission returns. A refusal discards all proposed receipts. */
    final class Claim {
        private final int ordinal;
        private final List<Receipt> pending = new ArrayList<>();

        private Claim(int ordinal) {
            this.ordinal = ordinal;
        }

        boolean alreadyPaid(LlmQuotaPolicy policy, String group, String credential, LlmRegistry.Model model) {
            var receipt = new Receipt(
                    policy.id(),
                    policy.version(),
                    group,
                    model.teamId(),
                    credential,
                    model.id(),
                    model.version(),
                    model.selectedMemberId());
            if (paid.contains(receipt)) return true;
            pending.add(receipt);
            return false;
        }

        void confirm() {
            paid.addAll(pending);
            admitted = ordinal;
        }
    }
}
