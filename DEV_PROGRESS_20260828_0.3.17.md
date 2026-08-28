# Clever 0.3.17-dev checkpoint

Date: 2026-08-28

This checkpoint is intentionally created before the next development batch.
It restores the complete 0.3.16-dev source tree and freezes it as a new rollback point before implementing RFC 9728 Protected Resource Metadata and OAuth token issuer binding.

No RFC 9728 implementation is claimed in this checkpoint.

Next development targets:
- RFC 9728 Protected Resource Metadata discovery.
- `WWW-Authenticate: Bearer resource_metadata=...` handling.
- authorization-server selection bound to the protected resource.
- per-user OAuth token issuer binding so tokens from one AS cannot be reused with another AS.
- JDBC migration and tests for issuer-bound tokens.
