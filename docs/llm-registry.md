# LLM provider credentials and model aliases

Each team owns its provider credentials and model aliases. Multiple aliases can share one provider ID. Each alias has its own stable ID, public name and provider-native model ID. Rotating the provider secret updates all attached aliases. This follows the AISIX ProviderKey and Model relationship. [ProviderKey](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-core/src/models/provider_key.rs) · [Model](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-core/src/models/model.rs)

## Set up a provider and alias

Use a management bearer credential with `llm.manage` for the target team. Team administrators receive this permission. Reads require `llm.read` on the same team. Configure the same `CLEVER_ENCRYPTION_KEY` on every replica before saving secrets.

1. Send `POST /teams/{team}/llm/providers` with `Content-Type: application/json` and the following fields. Supply the secret through your secret manager. The configured URL must pass Clever's outbound target policy.

   ```json
   {"name":"primary","base_url":"https://api.openai.com/v1","adapter":"openai","secret":"<provider-key>"}
   ```

2. Take the provider ID from the HTTP 201 response and send `POST /teams/{team}/llm/models`.

   ```json
   {"name":"chat","provider_id":"<provider-id>","provider_model":"gpt-4o"}
   ```

3. Read either resource with `GET` on its collection or `/{id}`. Collection responses contain up to 100 records in `items`, ordered by ID. When a response contains `next`, pass its value in `?after=` for the next page. Provider metadata exposes `has_secret`. Each resource starts at version 0.

## Change or remove a registration

Use `PUT /teams/{team}/llm/providers/{id}` or `PUT /teams/{team}/llm/models/{id}` with the current integer `version` and the fields to change. A successful update returns the incremented version. On HTTP 409, reload the resource before retrying.

| Operation | Example update |
| --- | --- |
| Rotate a shared provider key | `{"version":0,"secret":"<replacement>"}` |
| Retain a key while disabling the provider | `{"version":1,"enabled":false}` |
| Clear the stored key | `{"version":2,"secret":null}` |
| Change the provider destination | `{"version":3,"base_url":"https://provider.example/v1","secret":"<new-key>"}` |
| Repoint the same public alias | `{"version":0,"provider_id":"<same-team-provider-id>","provider_model":"new-model"}` |

Provider names and public aliases are unique within each team. An alias starts with a lowercase ASCII letter or digit and can also contain dots, hyphens and underscores, up to 128 characters. The alias name and team are fixed for its lifetime. Providers with a cleared secret and disabled registrations are ineligible for routing. A destination change on a provider with a saved key requires an explicit replacement or clear.

Delete a registration with `DELETE /teams/{team}/llm/{models|providers}/{id}?version={version}`. Move or remove a provider's aliases before deleting it.

## Replica consistency

Configure all replicas with the same authoritative primary database. Alias resolution returns a secret-free selection containing stable IDs and both row versions. The caller can authorize the selected model ID. Immediately before each outbound attempt, the registry validates the destination and reads the joined rows again, including eligibility, versions and the current encrypted key. It releases the connection before handing the credential to the transport. Committed configuration changes invalidate prior selections on both replicas. A request that has already passed the final read may finish.

Configuration changes use the JDBC row versions as the invalidation signal. Mutation audit records contain resource metadata and the HTTP outcome. Credential rotation, clearing and disablement apply to subsequent eligible dispatches.

## Issue a caller token

From an interactive session, send `POST /tokens` with a token name, one team, `llm.invoke` and the stable IDs of the model aliases the client may use. The session must be able to delegate the requested permission in that team. For example:

```json
{
  "name": "reporting-client-v1",
  "team_id": "<team-id>",
  "permissions": ["llm.invoke"],
  "allowed_model_ids": ["<model-id>"],
  "expires_in_days": 7
}
```

Use the model ID returned by the registry's create or list API. Grants accept up to 100 distinct IDs from the token's team. Omitting the list or sending an empty list grants zero models, including for existing and administrator-issued tokens. Issuance stores the token and all grants in one transaction. The response contains the bearer in `access_token` once. Keep `token.id` for revocation and usage attribution. An authorized management session can read the surviving grants via `GET /tokens/{id}`.

To rotate, issue a new token with a new name and the desired model IDs, switch the client, then revoke the old token with `DELETE /tokens/{old-id}`. The replacement has its own credential ID. Both tokens remain usable within their respective grants until the old token is revoked or expires. Removing a model also removes its grants. Recreating the alias requires granting its new model ID.

Discovery and invocation both require a currently authorized caller and an explicit grant to an enabled, routable alias. They use the authoritative primary shared by the replicas. At each dispatch the gateway checks the caller's current token and owner delegation after destination validation, then rechecks the token's activity, the grant and both resource versions in the final routing read. A revocation committed before that read blocks the attempt. An attempt already past the read may finish. Only the stable caller credential ID reaches the transport alongside the provider credential.

This uses the AISIX explicit model-ID grant design. [AISIX caller key](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-core/src/models/apikey.rs)


## Use an OpenAI client

Point the SDK at Clever's `/v1` base URL and supply the Clever-issued API token. `GET /v1/models` returns the public aliases currently accessible to that token. `POST /v1/chat/completions` returns one buffered text completion. The following example uses the OpenAI Python SDK.

```python
import os
from openai import OpenAI

with OpenAI(base_url="http://localhost:6011/v1", api_key=os.environ["CLEVER_CALLER_TOKEN"]) as client:
    print([model.id for model in client.models.list().data])
    reply = client.chat.completions.create(
        model="chat",
        messages=[{"role": "user", "content": "Hello"}],
        max_completion_tokens=128,
    )
    print(reply.model, reply.choices[0].message.content)
```

Set a provider's base URL to its API prefix, for example `https://api.openai.com/v1`. The adapter appends `/chat/completions`, sets the managed bearer and JSON headers, and sends the configured provider model ID. Caller authorization, cookies and other client headers are excluded. Redirects are disabled. Success returns the public alias, completion ID, creation time, one assistant message, finish reason, and the three standard token counts when supplied by the provider.

| Request field | Supported values |
| --- | --- |
| `model`, `messages` | Registered public alias and a nonempty array of messages. Each message has `role` (developer, system, user or assistant) and string `content`. |
| `temperature`, `top_p` | Numbers in [0, 2] and [0, 1] respectively. |
| `max_tokens`, `max_completion_tokens` | One positive 32-bit integer limit. |
| `presence_penalty`, `frequency_penalty` | Numbers in [-2, 2]. |
| `stop` | A nonempty string or an array of one to four nonempty strings. |
| `n`, `stream` | Omit them or use `1` and `false` respectively. |

Send one UTF-8 JSON object with `Content-Type: application/json`. Unknown fields, multipart content, tools and streaming requests return HTTP 400. Application-level errors have an `error` object with `message`, `type`, `param` and `code`. Invalid caller credentials return 401; a denied, missing or stale model selection returns 403. The chat body limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES` (413). The listener can reject a body over its own transport limit before handing it to the API.

A provider rate limit returns 429. A provider timeout or expiration of the full-body deadline returns 504. Other upstream failures, redirects, malformed completions and responses exceeding `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` return 502. Upstream error text and response headers stay private. Configure the connection and request deadlines with `CLEVER_UPSTREAM_CONNECT_TIMEOUT_MS` and `CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS`.

The SDK acceptance script launches the packaged JVM server with a temporary H2 database and a loopback provider. With GraalVM JDK 25 and the OpenAI Python SDK installed, run `python3 scripts/smoke_llm_openai_sdk.py core/target/clever-core-<version>.jar`.
