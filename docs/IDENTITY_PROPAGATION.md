# Upstream identity propagation

Clever can propagate the authenticated end-user identity to explicitly trusted MCP HTTP upstreams. The feature is disabled by default and does not forward the caller's Clever `Authorization` credential.

## Configuration

```text
CLEVER_IDENTITY_PROPAGATION_ENABLED=true
CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS=mcp.internal.example,*.trusted.example
CLEVER_IDENTITY_PROPAGATION_SECRET=<at least 32 UTF-8 bytes>
```

`CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS` is an identity-disclosure boundary independent from the normal upstream network allowlist. An exact hostname matches only itself. A wildcard such as `*.trusted.example` matches subdomains but does not match the bare `trusted.example` domain.

When propagation is enabled, Clever refuses to start unless the host allowlist is non-empty and the HMAC secret contains at least 32 UTF-8 bytes.

## Headers

For an allowed target and a session, OIDC, or API-token principal, Clever derives identity from its authoritative local user catalog and emits:

```text
X-Forwarded-User-Id
X-Forwarded-User-Name
X-Forwarded-User-Email          # omitted when no verified/stored email exists
X-Forwarded-User-Teams          # omitted for empty or global scope
X-Forwarded-User-Scope          # scoped | global
X-Forwarded-User-Credential-Type
X-Forwarded-User-Timestamp
X-Forwarded-User-Signature
```

`X-Forwarded-User-Teams` contains the effective Clever team scope after any token/session narrowing; it is sorted lexicographically before signing. A global administrator does not cause Clever to invent or enumerate team membership: the teams header is omitted and `X-Forwarded-User-Scope: global` is emitted instead.

Anonymous and bootstrap identities are never propagated.

The entire `X-Forwarded-User-*` namespace is reserved by Clever. Values from the inbound MCP client and static Gateway `add_headers` configuration are discarded and cannot override the generated envelope.

## Signature v1

`X-Forwarded-User-Signature` is:

```text
v1=<base64url-without-padding(HMAC-SHA256(secret, canonical-payload))>
```

The UTF-8 canonical payload is exactly ten newline-separated fields with no trailing newline:

```text
clever-identity-v1
POST
<target-binding>
<epoch-seconds>
<user-id>
<username>
<email-or-empty>
<sorted-comma-separated-team-ids-or-empty>
<credential-type>
<scope>
```

`target-binding` is the lowercase scheme and hostname, an explicit effective port, and the raw request path. For example:

```text
https://mcp.internal.example:443/mcp
```

A downstream verifier should reconstruct the payload from the request target and received identity headers, compare the HMAC in constant time, and reject timestamps outside a small deployment-specific clock-skew/replay window (for example 60 seconds). The HMAC authenticates what Clever asserted; it does not replace downstream authorization policy.

## Bounds and failure behavior

Clever fails closed for an allowlisted target if the authoritative user has disappeared, is disabled, or contains an unsafe propagated value. Individual values are bounded to 1024 UTF-8 bytes. Team scope is bounded to 128 entries and 4096 serialized UTF-8 bytes. CR/LF and comma injection in scalar identity fields is rejected.

For targets not present in the identity-propagation allowlist, no identity headers are emitted and the existing MCP upstream behavior is unchanged.
