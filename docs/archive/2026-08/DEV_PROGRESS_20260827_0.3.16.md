# Clever 0.3.16-dev checkpoint - 2026-08-27

## Purpose

Safety checkpoint before continuing protocol development.

## Functional delta from 0.3.15-dev

None. This checkpoint intentionally freezes the exact 0.3.15-dev implementation before the next protocol-conformance change.

## Preserved capabilities

- Authorization Code OAuth with PKCE S256 and durable single-use state.
- Per-user encrypted access/refresh token storage.
- Distributed refresh lease and refresh-token rotation protection.
- Authorization-server discovery with issuer validation and OIDC fallback ordering.
- RFC 7591 Dynamic Client Registration with encrypted durable client credentials and distributed registration lease.
- MCP Client ID Metadata Documents (CIMD), including self-hosted metadata.
- RFC 9207 authorization-response issuer validation bound into OAuth state.
- DCR management API using non-secret metadata projections.

## Next protocol block

Implement RFC 9728 OAuth 2.0 Protected Resource Metadata for MCP 2026-07-28 authorization-server discovery, including:

1. Parse `WWW-Authenticate: Bearer` challenges and their `resource_metadata` parameter.
2. Support protected-resource well-known fallback discovery when the challenge omits metadata URL.
3. Validate protected resource metadata URLs and returned `resource` identity without weakening existing SSRF policy.
4. Resolve `authorization_servers` from protected resource metadata and feed the selected issuer into the existing AS metadata / CIMD / DCR pipeline.
5. Keep explicit Gateway `issuer` as a compatible override while making protocol discovery available for MCP-conformant upstreams.
6. Add cache bounds and tests for malformed challenges, cross-origin metadata URLs, multiple authorization servers and issuer mismatch cases.

## Verification boundary

Full Maven reactor and external interoperability remain unavailable in this runtime; new work after this checkpoint must retain the existing targeted compilation/static validation discipline.
