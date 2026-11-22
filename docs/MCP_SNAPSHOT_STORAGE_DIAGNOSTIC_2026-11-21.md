# MCP snapshot storage diagnostic — 2026-11-21

This is targeted JVM evidence for a working-tree build. It is not the complete
Storage Matrix, a test of every data-plane request path, an exact release
candidate, or a GA verdict. No Native Image was compiled.

## Candidate and environment

- Git HEAD when packaged: `ae9e7afc9581e1c955f45567761edc1d3423958d`, with
  uncommitted changes. The HEAD alone does not identify the tested working tree.
- Oracle GraalVM 25+37.1 ran the already-compiled test and production classes
  on the private k3s host. The runner used JUnit Platform 1.13.4 on an explicit
  classpath; it was **not a remote Maven build**. Maven compilation and local
  focused tests are separate evidence.
- PostgreSQL and MySQL ran in disposable k3s Pods using the image tags
  `postgres:16` and `mysql:8.4`; image digests were not captured. Each test
  class received a newly created database on each engine. Connections used
  host-local port forwards to those Pods. The tests used the production
  `ServiceLoader` migration discovery and the classes' normal JDBC stores.
- The classpath archive SHA-256 was
  `0c0a2000acae52ca95452497922c04401fb5f1a20e822fca8be09677a605bc0d`;
  the value was checked on both machines. The archive contained compiled
  classes, service metadata, log configuration, dependencies and a compiled
  JUnit launcher. Private `clever.properties` and environment files were excluded.
- The source SHA-256 for the new OAuth cleanup test was
  `b3e1ab7a8ad73ff3a836893fed06d4cbdebf07c16cc1d2a927fb0f768166aeaa`.
  The tested `JdbcGatewayOAuthStore.class` SHA-256 was
  `7c3259556bad5243e9cb5b16709e9cc4e53af503fb7f2fdd744e4e124e80de8c`.

The tested top-level test class hashes, recorded before the run, were:

| Test class | SHA-256 |
| --- | --- |
| `JdbcOAuthExchangeCleanupCrossDatabaseTest` | `c7ee7f38ac51219870430580668b9bed6e7da53c7644dfa40b3b92c4ee9bb8b7` |
| `JdbcCompositeSnapshotCrossDatabaseTest` | `e0e41aecde390f829d4f2572fc83cc9864c10ce7e5db23a09c67fbddb1e031ec` |
| `JdbcGovernanceSnapshotCrossDatabaseTest` | `2efd5e37c3bc6fa38070c36dd32661864086f600d076715d3112c0d98d9180ec` |
| `JdbcPluginPolicySnapshotCrossDatabaseTest` | `13d1ab92f4686ca088d0732eeee7a270c0a5ba29ad5e34cd7d4c0551074b5add` |
| `JdbcResourcePromptContractTest` | `a9c42d3ecdd120a09e51c443062b4ebc76d7e6e3237c2bffb83f34eb30282d22` |
| `JdbcToolSnapshotHashContractTest` | `49858f8c9556d94f2cee6bc9ae34aafece594d55ca50033c6dcaa403cd1fdcb1` |
| `JdbcDiscoverySnapshotCrossDatabaseTest` | `b90f6a12efb2f7e2a839701f701d964c1ca9a16aebdf2bb43ba06ccde2cc39fa` |
| `JdbcCredentialFenceCrossDatabaseTest` | `b5d91c6f8f021cf09bff33375d7fac66d89147bdafe74d7887d6eea388d90b51` |

The archive hash also covers the remaining classes and dependencies; the table
alone is not a complete artifact inventory.

## Result and scope

The corrected run passed **22 tests, with zero failures, skips or aborts**:

| Test group | PostgreSQL | MySQL | H2 | Other |
| --- | ---: | ---: | ---: | ---: |
| OAuth exchange cleanup | 1 | 1 | 1 | 0 |
| Composite snapshot | 1 | 1 | 1 | 0 |
| Governance snapshot | 1 | 1 | 0 | 0 |
| Plugin policy snapshot | 1 | 1 | 0 | 0 |
| Resource/Prompt contract | 1 | 1 | 1 | 1 |
| Tool snapshot hash | 1 | 1 | 1 | 0 |
| Discovery snapshot | 1 | 1 | 1 | 0 |
| Credential fence | 1 | 1 | 0 | 0 |
| **Total** | **8** | **8** | **5** | **1** |

The OAuth test checks the expiration boundary, retention of an active lease,
and separate-store races between cleanup and expired-lease acquisition or
token saving. Each backend performed ten race iterations of each kind. This
does not prove all OAuth request paths are memory-only: token-exchange cache
misses, leases, saves and exact-token 401 invalidation still use JDBC.

## First run and isolation correction

The first run found 22 tests, of which 20 passed and two failed. Both failures
were the initial `globallyEmpty()` assertion in the governance snapshot test,
one per real database. The first runner reused a single database per engine.
The earlier composite snapshot test inserts a gateway header policy and does
not remove that fixture; the governance test explicitly requires an otherwise
empty database. Source inspection therefore identifies a fixture-isolation
violation as the cause of the failed precondition. The first temporary
namespace was automatically removed before its table contents could be
inspected, so the exact residual row count was not independently measured.

The corrected runner created a fresh PostgreSQL database and a fresh MySQL
database for **each** test class, stopped on a failure, and retained its
temporary namespace and sanitized Pod diagnostics if one occurred. Both
previously failing tests passed in the corrected run. No product assertion was
changed to obtain this result.

Both disposable namespaces were deleted; independent `kubectl get namespace`
checks returned no object. The corrected run's remote staging files were also
removed. Local test logs remain at (a check found no `password=` or `Bearer`
markers; this is not a comprehensive redaction audit):

- First run: `/private/tmp/clever-k3s-storage-plan/results.log`
- Corrected run: `/private/tmp/clever-k3s-storage-plan/results-isolated.log`

These temporary paths are local diagnostic evidence, not durable release
artifacts. A release decision still requires verification of the final exact
commit and candidate, the remaining storage and data-plane paths, and the
separate performance and distribution gates.
