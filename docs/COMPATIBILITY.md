# IBM ContextForge compatibility scope

Clever aims to replace common gateway operations of IBM MCP ContextForge with a Java/Netty/JDBC architecture. The former `ContextForge v1.0.8 replacement baseline` was an engineering comparison checkpoint, **not a release certification**. This page records design boundaries without claiming full wire-compatibility for every upstream release.

## Intentional architectural differences

- Downstream MCP supports **`2026-07-28` only**, not all historical negotiation/session variants.
- JDBC owns the durable control plane, supported OAuth coordination, Tasks and AppBridge state; PostgreSQL is the packaged default and MySQL is an optional JVM backend. Token-exchange caching is replica-local; Redis is not required.
- A shared catalog, scope and authorization boundary feeds MCP, REST/OpenAPI Tools, gRPC and A2A.
- Native Image must satisfy explicit reachability and exact binary acceptance; source-level parity is insufficient.

## Checked-in capability map

| Area | State in cited source | Qualification |
| --- | --- | --- |
| Federation, local Tools/Resources/Prompts, Virtual Servers, export/import | Implemented foundation | ContextForge JSON shapes do not imply complete version parity |
| `/v1/search`, `/v1/catalog`, Plugin API / execution hooks | Implemented foundation | Test individual authorization, filtering and hook semantics |
| MCP Apps/AppBridge and `ui://` resource policy | Implemented foundation | Bridge session security differs from legacy MCP transport sessions |
| A2A and gRPC providers | Implemented foundation | gRPC MCP Tool projection is unary-only |
| Sandboxed jq filters | Implemented foundation | Native/JVM worker behavior still needs artifact-level validation |
| Vault/secret integration | Provider and secret rotation code present | Do not claim complete ContextForge Vault-plugin parity without explicit tests |
| Centralized visibility across all entity families | Not established as complete | Validate each management and data-plane route; avoid blanket parity label |
| Full GUI coverage of backend API | Not established | Current console is an incremental UI over a broader API |

Compatibility must be assessed by **externally observed behavior**: allowed/denied access, protocol outputs, storage migrations, retry and recovery, execution safety, and exact candidate runtime. See [CURRENT_STATE.md](CURRENT_STATE.md) for cited source evidence and [the release gates](README.md#release-and-validation).

## Resource MIME/extension policy

`FileTypeAllowlistPlugin` by default allows absent extension/MIME evidence while rejecting an explicitly disallowed value; malformed or conflicting aliases are rejected. Strict positive evidence can be required with `CLEVER_RESOURCE_FILETYPE_STRICT=true`. Compound extensions such as `.tar.gz` match whole suffixes. This is a compatibility choice, not permission to bypass URI and outbound-target checks.

## Functional alignment

Use Context Forge only as a functional reference. Verify each claimed workflow using a version-pinned test matrix and the supported release scope. The [published Java benchmark comparison](benchmarks/README.md#java-comparison-500k) records historical measurements. An open parity PR is not implemented `main` behavior. Record observed gaps in an Issue/PR rather than append speculative version matrices here.
