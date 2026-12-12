# Export team LLM usage by verified identity

The [operator client](../scripts/export_llm_attribution.py) groups one team's recorded LLM attempts by verified user, OIDC issuer or selected mapping. It performs one read and writes newline-delimited JSON (NDJSON) to stdout. It runs only when invoked with `--enabled`. It starts no background process and sends nothing to a reporting service. [Issue #366](https://github.com/funky-eyes/clever/issues/366) covers this attribution. Authorization, caller quotas and billing continue to use their existing identities and policies.

## Plan the schema upgrade

LLM migration 46 adds three nullable key columns and an index on `(team_id, started_ms)` to `clever_llm_usage`, even when attribution is disabled. Check the time, free disk space and locking impact of building the index on a representative copy of the table. Plan a maintenance window for large installations and verify a backup and restore before upgrading. Older releases that do not recognize migration 46 refuse startup on the upgraded database. Removing the key stops new collection and leaves recorded keys queryable for the lifetime of their usage rows.

## Prepare the gateway and operator

- To record pseudonyms, supply the gateway with `CLEVER_LLM_USAGE_ATTRIBUTION_KEY`, a dedicated random 32-byte key encoded in standard Base64. Use the same key across replicas and keep it in the server's secret store. The exporter never needs this key. An absent key disables attribution for new attempts. Enabling it does not backfill historical rows.
- Use a management bearer with both `llm.read` and `llm.manage` on the exact team. The [management endpoint](../core/src/main/java/icu/funkye/clever/llm/LlmManagementApi.java) denies workload credentials. There is no platform-wide export. Store only the bearer value, without its `Bearer` prefix, in an owner-only regular file outside the checkout. The client checks the owner and permissions and refuses a symlink.
- Run on a POSIX host with Python 3.12 and a trusted CA for the approved gateway. Choose a private directory for the output and a fresh filename. Keep the report only after a zero exit status.

```sh
umask 077
python3.12 scripts/export_llm_attribution.py --enabled \
  --gateway https://gateway.example.org \
  --team bd87e96a-c61b-44ce-8b99-14d33283fca4 \
  --token-file /run/secrets/clever-operator \
  --from-ms 1767225600000 --to-ms 1767312000000 \
  --group-by identity > /private/reports/team-usage.ndjson
```

The client sends `GET /teams/{team}/llm/usage/attribution?from_ms=…&to_ms=…&group_by=…`. It verifies the HTTPS host and certificate, ignores proxies and refuses redirects. It accepts only HTTP 200 JSON with `Cache-Control: no-store`. The read and validation share a 15-second deadline. There are no automatic retries or additional destinations. For one request, operators can instead use `GET /teams/{team}/llm/usage/attribution?request_id={uuid}` with the same permissions. This lookup accepts no other filters, groups by identity and returns an empty list if the team has no such record. The CLI only exports time windows.

## Interpret a batch

Use unsigned decimal epoch milliseconds without leading zeros. The [usage query](../core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java) selects attempt starts in `[from_ms, to_ms)`. Choose a positive interval of at most 86,400,000 ms ending at or before `253402300799999`. These are query bounds. Retention follows the underlying accounting rows. Delayed settlement can change a later read of the same interval.

Each line contains `schema` set to `clever.llm.attribution.v1`, `from_ms`, `to_ms`, `group_by`, three nullable keys and eight integer counts. It excludes team and request IDs, bearer tokens, raw claims, names, issuer URLs, model identifiers, prompts and replies.

| Group | Keys present when attributed |
| --- | --- |
| `identity` (default) | `user_key` for a verified local token owner. An OIDC identity also has `issuer_key`. A matched rule adds `mapping_key`. |
| `user` | `user_key` across that user's selected mappings. |
| `issuer` | `issuer_key` across that issuer's users and rules. |
| `mapping` | `issuer_key` and `mapping_key`. Direct OIDC subject bindings have a null mapping key. |

All three keys can be null. This group includes older or unattributed attempts and callers without a value for the chosen dimension, such as local members in the issuer report. Local attribution follows the verified owner of a single-team API token, including an authorized platform administrator outside the team. It does not imply team membership or change member budgets. Bootstrap and unscoped callers receive no user key.

- `requests` counts distinct request IDs within the group and window. `attempts` counts recorded attempts, including retries. A request can span windows, so adding request counts across windows can double-count it.
- `reported_attempts`, `input_tokens`, `output_tokens` and `total_tokens` include `provider_reported` rows and `incomplete` rows with a recorded provider total, including zero. If the provider sends 90 input and 10 output tokens before a stream disconnects, the report includes one reported attempt and 100 tokens. A disconnect without counts contributes an attempt only. The stored outcome remains interrupted.
- `output_tokens` counts separate reasoning once when the provider total confirms it. For example, 100 input, 20 completion and 30 separate reasoning tokens with a total of 150 give 50 metered output tokens. Preserve the provider total independently of input and output sums. Historical rows use the counts originally stored.
- `estimated_attempts` and `estimated_total_tokens` cover estimates, including incomplete estimates. Other attempts can lack usage. A zero token sum alone cannot distinguish missing data from reported zero.

The management lookup and CLI use the same committed rows. The general Usage view also includes estimates in its overall token sums, so compare like categories. A locally journaled attempt appears here only after JDBC delivery. If settlement or [journal replay](llm-registry.md#billing-delivery-and-local-replay) was delayed, rerun the same window after delivery and replace the provisional report. Appending both exports would duplicate counts. A lost event cannot be reconstructed from this report. The export carries no price version, currency or amount. Use the [spend report](llm-registry.md#spend-estimates-and-team-budgets) for recorded costs.

The gateway rejects more than 1,000 groups with HTTP 400. Try a shorter interval or a coarser grouping. The client additionally limits each response to 1 MiB and 1,000 rows. Before writing anything it validates the echoed team, window, grouping, exact fields, pseudonym shapes, unique groups and counts. An empty batch succeeds with zero lines. Stderr reports only `result`, `exported` and `overflow`. A non-200 response yields `rejected` without reading its error details. A local byte or row overflow yields `overflow` with zero exported rows. Discard any output after a write failure. Protect reports as sensitive, linkable data and expire them under the team's retention policy.

## Match a known identity in a trusted environment

An approved operator with separate access to the relevant key can recompute a candidate pseudonym using [the gateway algorithm](../core/src/main/java/icu/funkye/clever/auth/LlmUsageIdentity.java) and compare it to a report. Keep this calculation inside the trusted environment. The export has no reverse mapping. Do not pass the key or raw identities to the CLI, log them or attach them to reports.

For each string, use its exact UTF-8 bytes with no normalization or case folding. Prefix those bytes with their byte length encoded as a four-byte big-endian integer. Concatenate the framed strings in order, starting with the **framed** version string `clever.llm.usage.v1`, followed by the framed values in the table. Use the decoded 32-byte key for HMAC-SHA256 over the concatenation and encode the full result as 64 lowercase hexadecimal characters.

| Key | Values following the version string, in order |
| --- | --- |
| Local `user_key` | Literal `member`, team ID, signed local API token owner's subject (user ID) |
| OIDC `user_key` | Literal `oidc-user`, team ID, verified issuer, verified subject |
| OIDC `issuer_key` | Literal `issuer`, team ID, verified issuer |
| OIDC `mapping_key` | Literal `mapping`, team ID, verified issuer, selected claim mapping name |

Token reissue preserves pseudonyms for unchanged inputs. Changing team or rotating the key changes the pseudonyms for future attempts. Rotation leaves older rows under their original keys. Renaming a rule changes its mapping key while preserving the user and issuer keys. Reusing a name under the same issuer and team can combine different revisions of that rule. The [Java test vectors](../core/src/test/java/icu/funkye/clever/auth/LlmUsageIdentityTest.java) provide synthetic inputs for checking independent implementations.

Run `python3.12 -B -m unittest scripts.tests.test_export_llm_attribution` for the local HTTPS and validation tests.
