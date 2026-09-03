# Dual user and Agent authorization

Clever supports an optional second data-plane credential for requests where both the end user and the calling AI Agent/application must be authorized.

The model is deliberately conjunctive:

```text
allowed = human visibility/ownership
       AND human permission/team scope
       AND Agent permission/team scope
```

The Agent never replaces the human principal. PRIVATE ownership and user identity remain attached to the authenticated human.

## Credentials

The human continues to authenticate with the normal Clever credential:

```http
Authorization: Bearer <human session, OIDC, or user API token>
```

An Agent adds a second credential:

```http
X-Clever-Agent-Authorization: Bearer <Agent API token>
```

The second header is accepted on the MCP data plane. It is consumed by Clever and never forwarded as a raw credential to an upstream server.

## Issuing an Agent credential

Agent credentials reuse the normal revocable API-token catalog. Create one from an interactive management session by setting `purpose` to `agent`:

```http
POST /tokens
Authorization: Bearer <interactive-management-session>
Content-Type: application/json

{
  "name": "finance-agent",
  "purpose": "agent",
  "permissions": ["servers.use", "tools.read", "tools.execute"],
  "teams": ["finance"],
  "expires_in_days": 30
}
```

The response contains the Agent `access_token`. Store it as an application secret and present it only in `X-Clever-Agent-Authorization`.

Existing API-token creation requests that omit `purpose` continue to create `purpose=user` tokens.

## Credential separation

The two token purposes are not interchangeable:

- an Agent token in the normal `Authorization` header is rejected;
- a user API token in `X-Clever-Agent-Authorization` is rejected;
- bootstrap management credentials cannot be combined with an Agent credential;
- Agent credentials never receive administrator bypass, even when an administrator issued them.

This prevents an application credential from silently becoming a user credential or a management credential.

## Authorization examples

If a user can execute `finance.payroll.read` in teams `finance` and `hr`, while the Agent credential allows the same action only in `finance`, the effective request scope is `finance`.

If the user can execute a tool but the Agent lacks `tools.execute`, the call is denied.

If the Agent allows `tools.execute` but the user lacks it, the call is denied.

For PRIVATE entities, the human still must own the entity unless the human has an applicable visibility bypass. An Agent credential never becomes the owner.

A human administrator combined with a globally scoped Agent retains administrator visibility, but action permissions are still reduced to the Agent/human intersection. A team-scoped Agent also limits the administrator's effective team visibility to that Agent scope.

## Virtual Servers

`/servers/{id}/mcp` checks the effective dual identity before exposing the Virtual Server. `servers.use` and the Server's team scope must pass the human/Agent intersection, then the same constrained request is used for the entities behind that Server.

## Durable Tasks

When `tools/call` creates an MCP Task while an Agent credential is present, Clever stores the Agent token JTI with the local opaque Task binding.

Later `tasks/get`, `tasks/update`, and `tasks/cancel` operations must:

1. authenticate the same human subject that created the local Task binding;
2. authenticate the same Agent token JTI when the Task was Agent-bound;
3. re-check the current human/Agent permissions and team scope;
4. re-check the current Tool and Virtual Server authorization boundaries.

Therefore a user cannot create a Task through a restricted Agent and later continue it without that Agent, with another Agent, or with a revoked/expired Agent credential.

Tasks created without an Agent remain unbound to an Agent. Supplying a later Agent is allowed only if the current dual authorization still passes; it cannot expand the human's permissions.

## Long-lived subscriptions

`subscriptions/listen` re-authenticates both credentials during the stream, not only at stream establishment.

The stream terminates if the human identity changes or expires, if the Agent disappears, changes JTI, expires, or is revoked, or if the current dual authorization no longer permits the Virtual Server, Task, or notification scope.

This prevents a long-lived SSE connection from retaining permissions after either identity has been narrowed or revoked.

## Upstream identity

When upstream identity propagation is enabled for a trusted MCP host:

- user-only requests use the existing `clever-identity-v1` signed envelope;
- dual-identity requests use `clever-identity-v2` and include signed `X-Forwarded-Agent-*` claims;
- `Authorization` and `X-Clever-Agent-Authorization` are never forwarded as Clever credentials.

See `docs/IDENTITY_PROPAGATION.md` for the exact canonical HMAC format.

## Operational model

Treat an Agent token like an application/service credential:

- issue the narrowest permissions and team scope the Agent requires;
- use short expirations where practical;
- revoke and rotate it independently of human sessions;
- do not embed it in browser code or prompts;
- use distinct Agent token names for independently deployed applications so audit and revocation remain attributable.
