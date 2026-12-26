# Pinned AISIX OSS inventory

Every tracked path is in [aisix-files.tsv](aisix-files.tsv). The census covers repository support files and non-LLM surfaces as well as product code. A test file counts once regardless of its number of cases. Inclusion records source provenance only. See [the matrix](README.md) for scoped conclusions.

| Family | Paths |
| --- | ---: |
| Build, docs or repository support | 70 |
| E2E case | 492 |
| Gateway configuration | 3 |
| Other tests and fixtures | 47 |
| Resource and configuration schemas | 55 |
| aisix-a2a | 6 |
| aisix-admin | 23 |
| aisix-cache | 10 |
| aisix-core | 56 |
| aisix-etcd | 18 |
| aisix-gateway | 38 |
| aisix-guardrails | 23 |
| aisix-mcp | 25 |
| aisix-obs | 30 |
| aisix-provider-anthropic | 5 |
| aisix-provider-azure-openai | 7 |
| aisix-provider-bedrock | 11 |
| aisix-provider-openai | 8 |
| aisix-provider-vertex | 9 |
| aisix-proxy | 93 |
| aisix-ratelimit | 10 |
| aisix-redis | 4 |
| aisix-server | 17 |
| **Total** | **1060** |

## Fixture discovery

- [AISIX tests and fixtures](aisix-tests.tsv) lists all 539 tracked paths under `tests/`. Rust inline tests remain in their source files.
- [Clever tests and harnesses](clever-tests.tsv) lists 212 paths from the Java LLM test package, LLM smoke scripts and other Java tests referenced by this review.
- [Clever cited files](clever-evidence.tsv) maps implementation, configuration and test paths back to review rows.
- Referenced paths may cover only one side or an adjacent fallback. An inventory-only entry has no manually assigned check. Neither label records test execution.
- [End-to-end case selection](cases.md) identifies adjacent files that can guide further comparisons, including the separate live-provider fixture.
- [Configuration](schemas.md) compares the schema census with adjacent behavior and integration checks.
