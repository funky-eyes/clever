# AISIX reference runs for the Clever LLM review

This [#443](https://github.com/funky-eyes/clever/issues/443) sample exercised the unmodified [AISIX OSS revision 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3) against controlled services. The [per-file results](llm-aisix-runs.tsv) map each selected fixture to the [case index](llm-aisix-matrix/case-index.tsv) and its [review rows](llm-aisix-matrix/checks.md). See the [Clever revision log](llm-aisix-matrix/evidence.md) for separate gateway evidence.

| First run by relation | Files | Passed | Failed | Skipped |
| --- | ---: | ---: | ---: | ---: |
| Direct | 222 | 1,828 | 3 | 15 |
| Related | 73 | 688 | 0 | 0 |
| Total | 295 | 2,516 | 3 | 15 |

We selected a subset of the upstream case directory for isolated runs with loopback dependencies. The table counts each file once. It excludes supplemental fixtures, retries and live-account tests. A file can cover several review rows, so totals by issue can overlap. These results describe the reference implementation only. They cannot establish a parity verdict or qualify a Clever distribution.

## Exceptions and repeats

- [Fun-ASR](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/fun-asr-e2e.test.ts) passed 20 of 21 assertions. The final-delivery disconnect assertion also failed on two unchanged reruns. A separate diagnostic observed status 200 after six seconds with no error category. The fixture expected 499 and `client_disconnected`. The intended behavior needs independent review before treating either outcome as the contract.
- [OTLP settings](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/otlp-knobs-e2e.test.ts) passed one of three assertions on the first run. Startup timed out or refused connections. A fresh run of this file passed all three. The initial failures do not establish an exporter difference.
- [Cache hit usage](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-hit-reported-usage-e2e.test.ts), [Redis outage](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-redis-outage-e2e.test.ts) and [semantic Redis caching](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/cache-semantic-redis-e2e.test.ts) accounted for all 15 skips. We repeated these files with Redis 8.12.2 and its search module. All 15 previously skipped assertions passed. The unsupported-vector case passed in the first environment and was skipped in the second. Both Redis version and module availability changed.

Across the original files and these repeats, 2,533 of 2,534 assertions passed at least once. No single configuration passed all 2,534.

## Reproduction notes

- Build the pinned `aisix-server` binary with Rust 1.93.1 and the upstream Cargo lock. We used the debug profile with debug info disabled. The measured binary had SHA-256 `60dd0141dc408d1a85114a480826e40abc3300b9854ae0d12c8a9a5e6dfdb8cc`.
- Install the pinned end-to-end dependencies with Node 22.24.0 and pnpm 11.29.1. The lockfile SHA-256 was `e61198243c816ad452b6d59aa6e0cfb513aa2498ce6a403b75930da92e5a2cfa`.
- Run in disposable environments with no outbound access or account credentials. Start fresh loopback etcd 3.5.16 and Redis 8.0.2 services for each group. Select files by the repository-relative paths in the table. Verify both the Git blob and SHA-256 before comparing a file.
- In `tests/e2e`, set `AISIX_BIN` to the absolute executable path. Set `AISIX_E2E_MAX_FORKS=1`, `E2E_THREAD_PER_CORE=false`, `AISIX_E2E_ETCD_ENDPOINTS=http://127.0.0.1:2379`, `AISIX_E2E_ETCD=http://127.0.0.1:2379` and `AISIX_E2E_REDIS=redis://127.0.0.1:6379`. Use Vitest 4.1.12 with `node node_modules/vitest/vitest.mjs run --reporter=json --outputFile=results.json src/cases/<file>`. Retain the first outcome even if an environment change enables more cases. Keep diagnostic logs private.
