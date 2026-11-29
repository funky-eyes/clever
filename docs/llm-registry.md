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

Discovery and invocation both require a currently authorized caller and an explicit grant to an enabled, routable alias. They use the authoritative primary shared by the replicas. At each dispatch the gateway checks the caller's current token and owner delegation after destination validation, then rechecks the token's activity, the grant and both resource versions in the final routing read. A revocation committed before that read blocks the attempt. An attempt already past the read may finish. Only the stable caller credential ID reaches the transport alongside the provider credential. The public OpenAI-compatible HTTP routes are tracked in [#161](https://github.com/funky-eyes/clever/issues/161).

This uses the AISIX explicit model-ID grant design. [AISIX caller key](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-core/src/models/apikey.rs)
