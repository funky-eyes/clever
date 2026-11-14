# Clever 0.3.20-dev checkpoint - 2026-08-28

## Scope

This checkpoint extends the RFC 8693 Token Exchange runtime from the process-local cache delivered in 0.3.19-dev to an optional storage-neutral, multi-replica cache/lease capability with a JDBC implementation.

## Multi-replica token exchange

`GatewayOAuthStore` now exposes an optional token-exchange cache capability. Backends that do not implement it keep the 0.3.19 bounded local behavior; OAuth business/runtime code remains independent from `DataSource` and JDBC.

When the JDBC OAuth module is available:

- a process-local L1 cache remains the fast path;
- an encrypted JDBC L2 cache shares exchanged tokens across replicas;
- a distributed lease provides cross-replica single-flight on misses;
- writes are fenced by lease ID and lease expiry;
- peer replicas wait briefly for the lease owner to publish instead of independently hitting the IdP;
- expired exchange rows and expired leases are cleaned opportunistically;
- a downstream 401 clears the local scope and deletes durable leases before durable tokens, fencing a slow in-flight owner before retry.

## Persistence/security model

Migration `oauth:5` adds:

- `clever_oauth_exchange_token`
- `clever_oauth_exchange_lease`
- `clever_oauth_exchange_expiry_idx`

The durable cache key contains only:

- Gateway ID;
- Clever user ID;
- SHA-256 audience hash;
- SHA-256 exchange trust-context hash.

The trust-context hash is derived from already-hashed subject-token and OAuth configuration fingerprints. Raw subject JWTs and client secrets are not persisted as cache lookup material. Exchanged access tokens are stored only through the existing AES-256-GCM `SecretCipher` envelope.

`saveExchangeTokenIfLease` locks and verifies the lease owner and requires the lease to remain unexpired at the token write timestamp. Invalidation deletes matching lease rows before token rows, so an already-running stale replica cannot later publish under the deleted lease.

## Tests/source validation added

`GatewayOAuthTokenProviderTest` now contains a shared-store, two-provider scenario verifying that independent provider instances converge on one token-endpoint request, a third provider reads the durable result, and scope invalidation forces a new exchange.

`JdbcGatewayOAuthStoreTest` now covers migration v5, encrypted exchange-token persistence, lease contention/takeover, stale-owner fencing, scope invalidation/fencing, expired-token cleanup and the v1-v5 OAuth migration count.

## Verification performed here

The environment still has JDK 21 but no Maven executable/wrapper dependency cache, so the complete reactor and H2/JUnit suite cannot be claimed as executed.

Performed successfully:

- OAuth provider/cache/store interface direct JDK 21 compilation with temporary Jackson type stubs: 0 errors.
- `JdbcGatewayOAuthStore` direct JDK 21 compilation with temporary Jackson type stubs: 0 errors.
- OAuth JDBC migration module and its persistence SPI dependencies direct JDK 21 compilation: 0 errors.
- all Maven POM XML files parse successfully.
- 0.3.19 process-local cache executable harness remains applicable to the unchanged L1 path.

Temporary stubs/harnesses are under `/tmp` only and are excluded from the checkpoint.

## Remaining work

- full Maven reactor and H2 test execution;
- real MySQL migration/concurrency integration tests;
- real RFC 8693 IdP interoperability;
- cross-replica negative-cache/circuit-breaker behavior is still local-only;
- audit/metrics for token-exchange attempts/cache outcomes;
- broader ContextForge plugin/CPEX, telemetry and Console parity;
- native-image and HTTP/2/HTTP/3 release gates.
