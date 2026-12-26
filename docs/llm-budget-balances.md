# Database budget balances

[Database billing](llm-replica-contract.md#database-accounting) uses the spend ledger as its accounting record. LLM migration 51 adds a rebuildable balance for each team, caller, provider, member or conditional policy enforcing a limit. Warning thresholds, reports and local-mode snapshot refresh continue to read the ledger.

## What a reservation changes

The primary key in `clever_llm_budget_balance` consists of the team, scope and SHA-256 digest of the subject. The subject is the team ID for `TEAM`, the actual caller, provider or member ID for that scope, and the policy ID for `CONDITIONAL`. The team-wide member policy has a separate balance for every charged member.

The writer requires the exact policy version, currency, start and end of the window. The start is inclusive and the end is exclusive. The clock comes from the database. A changed timezone or calendar period can include old quotes from an overlapping window. Missing or mismatched balances are rebuilt from those quotes under the [budget locks](llm-replica-contract.md#separate-caller-budgets-and-model-quotas). A refusal leaves the previous state intact, so a full but cold window may still require a scan on every refusal.

The conditional update checks the limit before adding the new hold. Every affected balance, usage row, token reservation and pending quote commits together. Regardless of expiry, a pending quote keeps its full hold until settlement. A terminal estimate consumes the pinned price, a refund consumes zero and a terminal uncertain result consumes the original hold. Actual cost can exceed the reservation. Settlement uses the recorded identities and tags and the request ID plus attempt number. An out-of-window settlement makes an overlapping subject's balance cold for the next request. Rows with `policy_version=0` are invalid and must be rebuilt before use.

## Upgrade or change writers

1. Stop accepting new inference. Follow the [mode switch procedure](llm-replica-contract.md#switching-modes) to drain requests, settlement retries and journal replay. Isolate every older writer, including failover jobs and recovery processes, before migration. A still-running binary can write after a successful startup preflight.
2. Back up the database. Budget time for the new indexes on `clever_llm_spend` and for marking existing pending rows. The migration adopts existing terminal and pending rows without creating balances. The first successful matching admission builds them. Existing team subtotal flags remain in use.
3. Run one upgraded gateway against the writable primary. Verify a controlled reservation, settlement and the corresponding ledger reports. For large teams allow time for the first scans, which run under the accounting locks. Before reopening traffic verify that every writer runs the same schema-aware version in the intended billing mode.
4. If changing modes later, drain and isolate the previous writers again. Deferred quotes from the current local-mode journal invalidate the team's database balances under the exclusive team lock. The next database admission rebuilds them. This does not turn mixed-mode deployments into a supported topology.

Migration 51 sets `balance_phase=1` on pending quotes and `2` on terminal quotes. An insert omitting the column receives `0`. A legacy settlement can leave a terminal quote at `1`. Either committed discrepancy forces ledger reads for that team until a policy write discards its balances and repairs the markers. A writer still in flight can race the check. This safeguard cannot fence concurrent legacy binaries, detect arbitrary SQL edits or recover an unflushed journal.

## Verify and rebuild

Pause admissions and settlement workers before comparing snapshots. Check the primary for marker discrepancies, unknown states and missing estimates. Replace `?` with a bound team ID when using JDBC.

```sql
SELECT balance_phase, quote_state, COUNT(*) AS affected
FROM clever_llm_spend
WHERE team_id = ? AND (
    balance_phase NOT IN (1, 2)
    OR (balance_phase = 1 AND quote_state <> 'pending')
    OR (balance_phase = 2 AND quote_state = 'pending')
    OR quote_state NOT IN ('estimated', 'pending', 'uncertain', 'refunded')
    OR (quote_state = 'estimated' AND estimated_amount IS NULL)
)
GROUP BY balance_phase, quote_state
```

Investigate unexpected states and missing amounts against the usage ledger and provider records. Keep traffic paused while the authoritative data is in doubt. Never infer zero usage from an expired lease or an absent response.

For each current policy and subject, match the exact version, currency and window. Compare `settled_amount + pending_amount` with the ledger's estimated, held and uncertain total for that same selection. An expired hold is reported as uncertain while it remains pending in the balance. The following query checks the two components for a team. Bind the team, currency, window start and window end in that order.

```sql
SELECT
    COALESCE(SUM(CASE WHEN quote_state = 'estimated' THEN estimated_amount
                      WHEN quote_state = 'uncertain' THEN hold_amount ELSE 0 END), 0) AS settled,
    COALESCE(SUM(CASE WHEN quote_state = 'pending' THEN hold_amount ELSE 0 END), 0) AS pending
FROM clever_llm_spend
WHERE team_id = ? AND currency = ? AND admitted_ms >= ? AND admitted_ms < ?
```

For caller, provider or conditional budgets use that policy's ledger report. For an individual member join `clever_llm_usage` on both `request_id` and `attempt_no` and filter the stored member ID, preserving exact case. The team member report combines all charged members. A comparison of a single member with that combined amount can falsely suggest drift.

When the ledger is sound, save each affected budget using its current settings and version. A normal save invalidates the corresponding balance, including all individual balances for a member policy. With legacy writer markers, the first such policy save discards every balance for the team before adopting the quotes. Save the team budget as well if its migration 50 subtotal is in doubt. Do not edit posting flags or clear ledger rows. Retry a failed rebuild from the authoritative data, confirm that a controlled successful admission and settlement reconcile, then reopen traffic. A duplicate completion for an already settled attempt makes no further charge. Never repeat inference to repair an ambiguous commit.

Migration history prevents an older distribution from starting against an unknown schema. Downgrade recovery needs an independently verified backup and restore procedure.
