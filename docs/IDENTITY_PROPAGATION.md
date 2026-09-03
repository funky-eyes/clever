# Upstream identity propagation

Clever can propagate authenticated identity to explicitly trusted MCP HTTP upstreams. The feature is disabled by default and never forwards the caller's Clever `Authorization` credential or `X-Clever-Agent-Authorization` credential.

## Configuration

```text
CLEVER_IDENTITY_PROPAGATION_ENABLED=true
CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS=mcp.internal.example,*.trusted.example
CLEVER_IDENTITY_PROPAGATION_SECRET=<at least 32 UTF-8 bytes>
```

`CLEVER_IDENTITY_PROPAGATION_ALLOWED_HOSTS` is an identity-disclosure boundary independent from the normal upstream network allowlist. An exact hostname matches only itself. A wildcard such as `*.trusted.example` matches subdomains but does not match the bare `trusted.example` domain.

When propagation is enabled, Clever refuses to start unless the host allowlist is non-empty and the HMAC secret contains at least 32 UTF-8 bytes.

## User headers

For an allowed target and a session, OIDC, or user API-token principal, Clever derives identity from its authoritative local user catalog and emits:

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

`X-Forwarded-User-Teams` contains the effective Clever team scope after token/session and optional Agent narrowing; it is sorted lexicographically before signing. A global administrator does not cause Clever to invent or enumerate team membership: the teams header is omitted and `X-Forwarded-User-Scope: global` is emitted instead.

Anonymous and bootstrap identities are never propagated.

## Agent headers

When the MCP request also carries a valid Agent credential, Clever additionally emits:

```text
X-Forwarded-Agent-Id
X-Forwarded-Agent-Name
X-Forwarded-Agent-Teams         # omitted for empty or global scope
X-Forwarded-Agent-Scope         # scoped | global
```

`X-Forwarded-Agent-Id` is the JTI of the authoritative Agent API token. `X-Forwarded-Agent-Name` is the name assigned when the Agent credential was issued. The Agent token's issuer/owner subject is retained internally for audit and revocation but is not disclosed in the forwarding envelope.

The complete user and Agent assertion is signed as one v2 payload so a downstream caller cannot substitute either identity independently.

## Reserved namespaces

The complete `X-Forwarded-User-*` and `X-Forwarded-Agent-*` namespaces are reserved by Clever. Values supplied by the inbound MCP client or static Gateway `add_headers` configuration are discarded and cannot override generated claims.

`X-Clever-Agent-Authorization` is also a protected header and is consumed only at Clever's inbound authentication boundary. It is never forwarded to the MCP upstream.

## Signature v1: user only

A user-only request retains the 0.3.34 wire contract. `X-Forwarded-User-Signature` is:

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
<sorted-comma-separated-effective-user-team-ids-or-empty>
<credential-type>
<user-scope>
```

## Signature v2: user + Agent

When an Agent credential is present, `X-Forwarded-User-Signature` becomes:

```text
v2=<base64url-without-padding(HMAC-SHA256(secret, canonical-payload))>
```

The UTF-8 canonical payload is exactly fourteen newline-separated fields with no trailing newline:

```text
clever-identity-v2
POST
<target-binding>
<epoch-seconds>
<user-id>
<username>
<email-or-empty>
<sorted-comma-separated-effective-user-team-ids-or-empty>
<credential-type>
<user-scope>
<agent-id>
<agent-name>
<sorted-comma-separated-agent-team-ids-or-empty>
<agent-scope>
```

`target-binding` is the lowercase scheme and hostname, an explicit effective port, and the raw request path. For example:

```text
https://mcp.internal.example:443/mcp
```

A downstream verifier should select the canonical format from the signature prefix, reconstruct the payload from the request target and received identity headers, compare the HMAC in constant time, and reject timestamps outside a small deployment-specific clock-skew/replay window (for example 60 seconds). Unknown signature versions must be rejected.

The HMAC authenticates what Clever asserted; it does not replace downstream authorization policy. In a dual-identity deployment, the downstream can use the signed user and Agent claims for auditing or for additional service-specific policy after Clever has already applied the human/Agent permission intersection.

## Bounds and failure behavior

Clever fails closed for an allowlisted target if the authoritative user has disappeared, is disabled, or contains an unsafe propagated value. Individual scalar values are bounded to 1024 UTF-8 bytes. Each team scope is bounded to 128 entries and 4096 serialized UTF-8 bytes. CR/LF and comma injection in scalar identity fields is rejected.

For targets not present in the identity-propagation allowlist, no identity headers are emitted and the existing MCP upstream behavior is unchanged.
