# IBM ContextForge compatibility scope

Clever implements common IBM MCP ContextForge workflows using Java, Netty and JDBC. Compatibility depends on the workflow and the versions under test.

## Intentional architectural differences

- Downstream MCP supports **`2026-07-28` only**, not all historical negotiation/session variants.
- JDBC owns the durable control plane, supported OAuth coordination, Tasks and AppBridge state; PostgreSQL is the packaged default and MySQL is an optional JVM backend. Token-exchange caching is replica-local; Redis is not required.
- A shared catalog, scope and authorization boundary feeds MCP, REST/OpenAPI Tools, gRPC and A2A.
- Native Image must satisfy explicit reachability and exact binary acceptance; source-level parity is insufficient.

## Checked-in capability map

| Area | Support | Qualification |
| --- | --- | --- |
| Federation, local Tools/Resources/Prompts, Virtual Servers, export/import | Implemented foundation | ContextForge JSON shapes do not imply complete version parity |
| `/v1/search`, `/v1/catalog`, Plugin API / execution hooks | Implemented foundation | Test individual authorization, filtering and hook semantics |
| MCP Apps/AppBridge and `ui://` resource policy | Implemented foundation | Bridge session security differs from legacy MCP transport sessions |
| A2A and gRPC providers | Implemented foundation | gRPC MCP Tool projection is unary-only |
| Sandboxed jq filters | Implemented foundation | Native/JVM worker behavior still needs artifact-level validation |
| Vault/secret integration | Provider and secret rotation code present | Do not claim complete ContextForge Vault-plugin parity without explicit tests |
| Centralized visibility across all entity families | Not established as complete | Validate each management and data-plane route; avoid blanket parity label |
| Full GUI coverage of backend API | Not established | Current console is an incremental UI over a broader API |

Verify access decisions, protocol outputs, storage migrations, retries and recovery on the exact candidate runtime. The [JVM release guide](jvm-ga.md) and [Native release guide](release-candidate.md) describe the checks for each distribution.

## Resource MIME/extension policy

`FileTypeAllowlistPlugin` by default allows absent extension/MIME evidence while rejecting an explicitly disallowed value; malformed or conflicting aliases are rejected. Strict positive evidence can be required with `CLEVER_RESOURCE_FILETYPE_STRICT=true`. Compound extensions such as `.tar.gz` match whole suffixes. This is a compatibility choice, not permission to bypass URI and outbound-target checks.

## Functional alignment

Use Context Forge as a functional reference. Record the exact versions, inputs and expected results for each workflow. Report differences with a reproducible example.
