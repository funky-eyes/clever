# LLM provider credentials and model aliases

The platform catalog holds upstream credentials, model aliases, and fallback targets. A platform administrator can register providers and models before creating any teams. Multiple aliases can share one provider credential. Rotating that credential applies to every granted model that references it. [AISIX resource model](https://docs.api7.ai/ai-gateway/models/resource-model)

## Set up the platform catalog

1. Sign in as a platform administrator. Open **LLM gateway → Platform catalog → Providers** and add the upstream endpoint and credential.
2. In **Model aliases**, create an alias, choose its provider and upstream model ID, and configure fallback targets if needed.
3. In **Caller tokens**, issue a token and select its allowed model aliases. The platform catalog also provides quota and usage views. To restrict a model to a team, use **Manage team access** and issue a separate team-scoped token under **Team access**.

The same workflow is available through `POST /llm/providers`, `POST /llm/models`, and `POST /tokens` with `teams: []`, `llm.invoke` and the chosen platform model IDs. Platform catalog reads and writes require global `llm.manage`. Token issuance requires an authorized management session and global `llm.manage` for platform model grants. Registry payloads and version handling match the team API below.

`GET /llm/models/{model-id}/teams` lists the team IDs with access. `DELETE /llm/models/{model-id}/teams/{team-id}` revokes the team's model grant. Each team receives its own stable model ID for caller grants and quota accounting. Revoking the team grant also removes the caller grants for that ID. Granting the model to the team again creates a fresh ID. A platform model can be deleted after its team grants are removed.

The JDBC migration preserves existing team-owned registrations and caller IDs. They continue to use the original team management routes alongside the platform catalog.

## Manage a secondary provider API key

In the **Platform catalog → Providers** list, open **API key accounts** for an OpenAI-compatible or native Anthropic provider. Clever uses the existing provider credential as the primary account. Enter a secondary key and explicitly enable it to allow alternate-account inference on the same provider endpoint. Use the existing Provider editor to rotate the primary key, and the accounts dialog to rotate or disable the secondary. A stored secondary key is encrypted and bound to the adapter and base URL in effect when the key was saved. Changing the adapter or address requires entering the secondary key again.

Operators with global `llm.manage` can use `GET /llm/providers/{id}/accounts`, `PUT /llm/providers/{id}/accounts/primary` for primary account tags, and `PUT /llm/providers/{id}/accounts/secondary` for secondary configuration. The primary update accepts the displayed `provider_version` and the replacement `tags` object. The secondary update accepts `version`, `provider_version`, an explicit `enabled` boolean, optional `tags`, and a write-only `secret` when configuring or replacing the key. Omit secondary tags to retain them or use an empty object to clear them. The console uses structured key and value fields for both accounts. Use secondary version `0` before it is configured. On HTTP 409, reload the provider and accounts before saving again. Disabling the secondary retains its encryption at rest.

New inference requests prefer the primary account. A confirmed upstream 429 can select the secondary if the alias's effective retry policy allows 429 and an additional fallback. Each account's cooldown is shared by replicas using the same database. With the pool enabled, `Retry-After` sets a cooldown bounded between one second and five minutes. A retry on a different account keeps the alias's delay and overall deadline without inheriting the first account's wait. A stream already returned to the caller stays on its original account. The console reports a general rate-limit reason unless a bounded OpenAI-style JSON response supplies the exact `insufficient_quota` code. [OpenAI API errors](https://developers.openai.com/api/docs/guides/error-codes)

The alias, grants, pricing and team budget remain the same for both keys. The platform accounts panel shows admitted attempts and available upstream token counts from the last 24 hours. Account identity appears in the platform diagnostics view. Stateful Responses continuation IDs bind the original serving account and its credential version as well as the registered provider. Rotating or disabling a bound account, changing the provider registration, or finding the bound account unavailable prevents dispatch. Previously issued continuation IDs are eligible only for the original primary at the bound provider version. Provider-managed Files and jobs, auxiliary embedding probes, and panel or judge calls stay on the existing primary credential.

## Qualify MiniMax M Plan quota signals

Run the offline contract suite with Python 3. It invokes the probe against a mock curl with synthetic credentials and responses.

```sh
python3 -m unittest discover -s scripts/tests -p test_probe_minimax_m_plan.py -v
```

The fixtures exercise the documented authenticated GET, the independent five-hour and seven-day windows, and the weekly-only image and video quotas. They also cover provider errors carried by HTTP 200, zero entitlement despite a reported remaining percentage, and redaction of the credential and Credit balance. The quota fields remain raw observations because the official CLI handles both consumed-count and remaining-count interpretations. [MiniMax M Plan FAQ](https://platform.minimax.io/docs/m-plan/faq#how-can-i-check-m-plan-usage) · [MiniMax usage rules](https://platform.minimax.io/docs/m-plan/usage-rules#usage-resets) · [MiniMax quota CLI source](https://github.com/MiniMax-AI/cli/blob/ae29aae57b05c2140c7ea6aba0a852763ffe7859/src/utils/quota.ts)

For an optional live sample from an authorized test account, inject its M Plan key as `CLEVER_MINIMAX_M_PLAN_TEST_KEY` through your secret manager and run the read-only probe with Python 3 and curl.

```sh
python3 scripts/probe_minimax_m_plan.py
```

The probe returns the observation time, HTTP and provider status, and allowlisted numeric quota fields. It records the presence of known top-level balance fields and omits their contents. Use `--anonymous` to capture the unauthenticated response. Exit status zero means a quota sample was observed. The offline acceptance covers that read-only contract. Team account eligibility and charging controls require separate evidence for production routing. [Clever qualification issue](https://github.com/funky-eyes/clever/issues/285)

## Manage existing team-owned providers and aliases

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

Provider names and public aliases are unique within each team. A literal alias starts with a lowercase ASCII letter or digit and can also contain dots, hyphens, underscores and slashes, up to 128 characters. The alias name and team are fixed for its lifetime. Providers with a cleared secret and disabled registrations are ineligible for routing. A destination change on a provider with a saved key requires an explicit replacement or clear.

Delete a registration with `DELETE /teams/{team}/llm/{models|providers}/{id}?version={version}`. Move or remove a provider's aliases before deleting it.

### Wildcard model aliases

Register a direct model with one `*` in its alias to serve a family from the same provider. For example, `vendor/*` with upstream model `*` forwards `vendor/gpt-4o` as `gpt-4o`. A template such as `inference-*` adds a prefix to the captured portion. A fixed upstream model sends every matching name to the same model. Matching is case-sensitive and covers the whole requested name.

An exact registration owns its name before Clever checks grants and enablement. Other matching names use the pattern with the most literal characters. Issue caller grants for the wildcard registration's model ID. Concrete names matched by that registration share its quota and policy, and usage records retain the concrete names, upstream models and common registration ID. `GET /v1/models` lists granted literal registrations.

## Configure routing and fallback targets

Use `primary_allowed_cidrs` and each fallback target's `allowed_cidrs` on the versioned routing update to restrict the source addresses that can reach each target. The gateway applies these lists together with the alias and any linked catalog model restrictions. It removes disallowed candidates before choosing a target and returns `403 ip_restricted` if none remains. Omit a list to retain it for the same target. Send an empty list to clear it.

In **LLM gateway → Model aliases**, open **Fallback targets** on the alias. By default, ordered failover starts with the primary. Add up to two different same-team providers, enter each provider’s native model ID, then order them and save. A caller continues using its existing alias and grant. To release a provider for deletion, remove every primary and fallback reference to it.

For automation, read `GET /teams/{team}/llm/models/{id}/fallbacks` and send its current version with a `PUT` to the same URL. The following replacement configures weighted round robin across the primary and one alternate target. An empty array removes all fallbacks. Alias edits and target-list changes share a version. HTTP 409 requires reloading the alias and its policy.

```json
{
  "version": 0,
  "strategy": "round_robin",
  "primary_weight": 3,
  "targets": [{"provider_id":"<standby-provider-id>","provider_model":"vendor-chat","weight":1}]
}
```

In **Model aliases → Routing policy**, choose ordered failover, weighted round robin, session affinity, lowest cost, lowest latency or lowest load. Use an integer from 1 to 100 for each target weight. The primary and up to two alternate targets share the public alias. Team grants inherit the platform model's routing policy.

- Eligible targets are grouped by priority. The gateway tries higher tiers first and applies the configured strategy within each tier. Equal priority defaults to zero for existing configurations.
- Ordered failover follows the configured target order within each tier, with the primary first if it belongs to that tier.
- Weighted round robin distributes first attempts smoothly in proportion to eligible target weights within a tier. Each replica starts its own rotation per model version and eligible target set. The default `fallback_order` is `registered`. With A, B and C in one tier and B selected, a retryable refusal goes to A before C. Set `"fallback_order":"cyclic"` to try C before A. Both options honor target retries, eligibility, priority and `max_fallbacks`. Each new request still starts at the weighted pick.
- Session affinity uses weighted rendezvous hashing across eligible targets. By default, send exactly one `X-Clever-Session-ID` header containing 1–128 ASCII letters, digits, or characters from `._~-`. The gateway scopes the hash to the caller token and stable model ID and keeps the header at the gateway. Missing headers use weighted round robin. Invalid or duplicate headers return HTTP 400 for this strategy. Replicas with the same eligible targets and weights choose the same order. Removing a target moves sessions previously assigned to that target. Restoring the same target and weight restores its assignments. Rotating the caller token can move its sessions.

- Lowest cost estimates the current request from each target's versioned input and output rates. The input estimate is the request's byte length divided by four and rounded up. The output estimate uses the requested token limit or 256 by default, and zero for embeddings and reranking. Targets without prices are excluded. Mixed currencies or a pool with no prices return HTTP 503 with `routing_price_unavailable`. If the selected price version changes before admission, HTTP 503 with `routing_price_changed` lets the caller resolve a fresh route. Token-counting, Speech, image generation and editing, and audio upload requests use configured order for this strategy.
- Lowest latency averages up to eight successful attempts from the past 60 seconds for the same calling team, alias, upstream target, provider version and request type. Buffered calls use attempt duration. Streams use time to first content. Targets with missing or stale samples follow measured targets.
- Lowest load compares `(1 + in-flight attempts) / weight` using shared admitted-attempt records for the same calling team, alias and current upstream target. An attempt contributes until it settles or its lease expires. Overlapping requests can choose from the same snapshot. Equal scores for all three strategies follow configured target order. Retries and failover use this request's resulting route order.

The versioned `PUT .../models/{id}/fallbacks` body accepts `strategy` with values `failover`, `round_robin`, `consistent_hash`, `least_cost`, `least_latency` and `least_busy`, plus `primary_weight` and `weight` on each target. Omitted weights retain the current value for existing providers and default to 1 for new ones. Omitting the strategy preserves its current value. A GET for the default configuration may omit these fields. Set `primary_priority` and each target's `priority` to signed 32-bit integers. Omitted priorities retain the current value for existing targets and default to zero for new targets. The routing policy and target list change atomically with the model version.

For `round_robin`, omitting `fallback_order` keeps the current order. Send `null` or `registered` to restore registration order. Switching away from `round_robin` clears the setting. A request for `cyclic` with another strategy is rejected. The read response omits the default. Upgrade all replicas and management clients before enabling cyclic fallback or customized background checks. Earlier writers can lose the optional settings when saving an alias.

Cyclic fallback, custom hash sources and per-target retry overrides are unavailable for Files, Batch, fine-tuning, video, Realtime, Fun-ASR, passthrough and semantic classifier models.

When moving an [AISIX model group](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs#L165-L197), resolve each source `model_id` first. Register the resulting provider and upstream model under the intended team. Clever stores each `provider_id` and `provider_model` on the alias, so later edits to a different alias do not update these targets. Review each credential, grant and budget before sending traffic. To use the [AISIX default key order](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/routing.rs#L141-L146), configure `consistent_hash` with `"hash_on":[{"type":"header","name":"x-aisix-routing-key"},{"type":"api_key"}]`. Recheck session placement during cutover because the two hash algorithms differ.

For `consistent_hash`, the optional `hash_on` array selects the first nonempty key in order. For example, this update replaces the target list with one fallback. Use the current version and the actual provider ID.

```json
{
  "version": 7,
  "strategy": "consistent_hash",
  "hash_on": [
    {"type": "header", "name": "x-route"},
    {"type": "cookie", "name": "sid"},
    {"type": "api_key"},
    {"type": "client_ip"}
  ],
  "primary_retries": 0,
  "targets": [{"provider_id": "backup-id", "provider_model": "backup", "retries": 3}]
}
```

- Configure up to eight distinct sources. Header names are case-insensitive and cookie names are case-sensitive. Use HTTP token names of 1–64 characters. Authorization, raw Cookie, common API key and proxy address headers are reserved. Repeated matching values, commas or selected keys outside 1–512 printable ASCII characters return HTTP 400. Empty values fall through to the next source.
- `api_key` uses the authenticated credential ID. `client_ip` uses the same resolved address as IP access control, including the configured trusted proxy policy. Choose a dedicated routing value without sensitive data. A shared key can select the same target for different callers within a team and alias. All callers still need their own authorization. Custom sources bypass Chat response caching. When no source yields a value the gateway hashes the empty key consistently.
- Omit `hash_on` to keep the current list on a consistent-hash update. Clear it with `null` or `[]` to restore session behavior. Switching strategy clears the list. The LLM schema adds nullable `routing_options` in migration 47. Upgrade all replicas before enabling these settings. Older binaries can refuse a database with newer migration history.

Use `primary_tags` and each target's `tags` to enable request tag routing. The request header `X-AISIX-Routing-Tags` accepts comma-separated tags and selects targets that match any requested tag. With no match, the gateway selects targets tagged `default`. If no target has any tags, all eligible targets remain available. When tags are configured and no default exists, an untagged request uses all eligible targets, while a tagged request with no match returns HTTP 400. Tags are case-sensitive, with up to 32 printable ASCII tags per list. The header stays at the gateway. Tag filtering runs before priority and strategy selection. A stored Responses continuation retains its original provider binding.

Before selection, Clever filters for enabled, credentialed targets that support the requested protocol. An exhausted target quota skips that provider before dispatch. An exhausted caller or model quota stops the request. By default a refused connection, connection-establishment timeout or explicit upstream HTTP 429 permits the next target. [AISIX routing](https://docs.api7.ai/ai-gateway/routing/routing-and-failover) · [AISIX retry behavior](https://docs.api7.ai/ai-gateway/routing/proxy-errors-and-retries)

Set **Retry policy** in the same routing editor or send a `retry_policy` object in the versioned `PUT` request. Omitted fields keep their current values. Use `null` to restore defaults.

```json
{
  "retry_policy": {
    "max_fallbacks": 1,
    "same_target_retries": 1,
    "delay_ms": 100,
    "retryable_statuses": [429, 503],
    "max_retry_after_ms": 3000
  }
}
```

- `max_fallbacks` allows 0–2 additional targets in routing order and defaults to 2. `same_target_retries` allows 0–2 repeats before advancing and defaults to 0. Use `primary_retries` on the alias and `retries` on individual targets to override that default with 0–5 repeats. Zero disables same-target retries. Omission preserves an existing override by provider ID, and `null` restores inheritance. These settings share a ceiling of nine admitted inference attempts, including account switches. An early target can exhaust this budget before the last fallback. Semantic lookups before inference and Headroom CCR follow-up calls after a successful response count separately.
- `delay_ms` sets a minimum 0–5,000 ms wait before each retry or failover and defaults to 0. `retryable_statuses` defaults to `[429]` and accepts any distinct subset of upstream 409, 425, 429, 500, 503 and 529. Opt in only for errors the provider can safely replay. A provider may still bill the earlier attempt, particularly on HTTP 500. An empty array disables retries triggered by upstream HTTP statuses.
- `max_retry_after_ms` caps the accepted upstream `Retry-After` delay at 0–5,000 ms. Zero ignores hints. Otherwise a valid single delta-seconds or HTTP-date hint can extend the fixed delay. When applied, a hint exceeding the cap or remaining deadline ends the request with the upstream error. Invalid or repeated header values are ignored.
- `backoff` defaults to `"fixed"`. With this setting a valid hint can delay a switch to another target. Select **Exponential with jitter** under **Same-target wait** or send `"backoff": "exponential"` to use 250, 500, 1,000, 2,000 and 2,000 ms for consecutive retries of one inference target. A positive accepted hint replaces the base, even if shorter. The gateway takes the greater of the base and `delay_ms`, adds a random 0–250 ms and caps the wait at 5,000 ms. A target or account switch uses only `delay_ms` and resets the sequence. An HTTP 422 or a broken stream after output starts never triggers replay.
- Upgrade every reader and writer before enabling exponential waits. The versioned retry JSON shares the existing column. Earlier readers can reject the extra key. Send `"backoff": "fixed"` to remove the key before changing to a non-inference capability.

Each attempt rechecks current access and credentials and receives the remainder of one request deadline. Database and DNS operations have their own timeout behavior. Without a configured target timeout, an upstream read timeout, lost response or malformed response ends the request.

In the same fallback editor, set **Primary response timeout** and **Primary streaming timeout** or the corresponding values on a fallback target. The versioned PUT accepts `primary_timeout_ms` and `primary_stream_timeout_ms` at the top level, plus `timeout_ms` and `stream_timeout_ms` on target objects. Values are integers from 0 to 6,000,000 milliseconds. Omitting a field retains its value for the existing target. Zero clears that override.

The response timeout bounds an entire buffered attempt, including the response body. The streaming timeout bounds the wait for the first usable response event or binary chunk, then the idle gap between upstream reads. With no streaming override, Clever uses the response timeout if configured or its built-in streaming defaults. The gateway request deadline applies across all attempts and remains in force after streaming starts.

A configured timeout before the gateway starts returning the response can retry or fail over within the alias retry limits and the remaining request deadline. Timed-out work already sent to a provider stays in usage accounting because that provider may have processed it. Stored Responses retain their existing replay and provider-binding rules. A timeout after streaming starts ends the stream. Realtime, Fun-ASR, generic passthrough, and managed file and job endpoints use their own timeouts. [AISIX startup configuration](https://docs.api7.ai/ai-gateway/reference/configuration-files) · [AISIX streaming failover behavior](https://docs.api7.ai/ai-gateway/routing/routing-runtime-behavior)

A retry rechecks caller authorization, alias version and the chosen provider’s version and secret. A changed selection returns HTTP 403. A fresh request resolves the new configuration. With all providers disabled or cleared, discovery omits the alias and chat returns HTTP 403. After all eligible targets return HTTP 429 the client receives `upstream_rate_limit`. Disable SDK retries when measuring gateway attempts.

### Target health and cooldown

Enable **Target health checks** in **Model aliases → Routing policy** or set `health_policy` in the same versioned replacement. Health checks are disabled by default. Set `failure_threshold` to 1–10 consecutive failures and `cooldown_ms` to 250–300,000 ms. Enabling with an empty policy uses three failures and 30 seconds. Omitted fields preserve their current values. Set `health_policy` to `null` to disable it. Teams granted a platform alias inherit its configuration and share that alias's health state.

- By default, upstream HTTP 408, 429 and 5xx, provider timeouts and transport failures count toward cooldown. A successful response resets the counter. Caller authorization, quota failures and client cancellation leave target health unchanged. Pooled-account 429s follow the independent [account selection rules](#manage-a-secondary-provider-api-key).
- Cooldown excludes a target before routing and is checked again before each attempt. If no eligible target is available, the gateway returns HTTP 503 with `upstream_unavailable`. A request that already received an upstream failure preserves that error when its remaining retry choices are blocked.
- On routes without semantic selection, when the initial inference health check excludes every eligible target, the HTTP 503 response can include `Retry-After` in whole seconds rounded up. The gateway takes the earliest available estimate across eligible targets. Each estimate covers passive cooldown, recovery leases and the earlier of the next scheduled probe or health expiry. An overdue or running probe, expired wait or unknown interval suppresses the header. The hint offers no guarantee of recovery. It does not change the result of an earlier provider request or the limits on replay.
- At expiry, one authorized request can test recovery while other requests use healthy targets. JDBC-backed health coordinates that lease across replicas. Snapshot health coordinates it within one replica. Success restores eligibility and failure restarts cooldown. Passive checks use normal traffic and the existing provider credential.
- A new model or provider version starts with fresh health state. Existing streams may finish, and their results cannot clear a newer cooldown. The authorized routing response includes `target_health` with each usable registration's provider ID and one of `healthy`, `cooldown`, `recovery_due` and `recovering`. [AISIX runtime health](https://docs.api7.ai/ai-gateway/deployment/health-checks)

Upgrade all readers and writers before setting custom cooldown rules. An older process can ignore or overwrite the optional settings in the routing JSON. The custom controls require an inference target. Clear them before switching to a non-inference capability. For example, this policy cools an alias target on the first listed upstream failure, for 30 seconds by default or up to 10 minutes if the provider gives a valid hint.

```json
{
  "health_policy": {
    "failure_threshold": 1,
    "cooldown_ms": 30000,
    "trigger_statuses": [401, 408, 429, 500, 502, 503, 504],
    "trigger_on_timeout": true,
    "trigger_on_transport": true,
    "max_retry_after_ms": 600000
  }
}
```

- In **Choose cooldown status codes**, select up to 16 distinct codes from 401, 408, 409, 425, 429 and 500–599. An empty list ignores HTTP statuses. Set `trigger_statuses` to `null` or turn off custom codes to restore the defaults. Triggering cooldown never authorizes a replay. A provider authentication failure still returns 502 to the caller.
- `trigger_on_timeout` and `trigger_on_transport` default to true. They apply independently to local provider timeouts and transport failures after dispatch, including upstream interruptions on a committed stream. An actual HTTP 408 or 504 follows the status list. A committed stream never switches targets.
- `health_policy.max_retry_after_ms` defaults to zero for fixed cooldown. Set 250–600,000 to use one positive `Retry-After` value on the failure that triggers cooldown. Delta seconds and valid HTTP dates are supported. The delay is clamped to 250 ms through the configured maximum. Missing, duplicate, invalid or nonpositive hints leave `cooldown_ms` in effect. The separate `retry_policy.max_retry_after_ms` determines whether the same request can wait before another attempt.

### Background Chat checks

Set `CLEVER_LLM_BACKGROUND_HEALTH_ENABLED=true` on a replica that should run background checks. To opt in an individual model, add `"background_check":{"interval_seconds":60,"timeout_seconds":3}` to that model's versioned `health_policy` in the routing policy API. The interval must be 5–3,600 seconds. The timeout must be 1–10 seconds and cannot exceed the interval. The actual deadline also respects the gateway's upstream timeout. Set `background_check` to `null` to stop probing the model and clear its effective background health state.

Only a concrete team OpenAI-compatible Chat primary can issue background probes. Each probe uses the registered provider and its current credential. Probes can incur provider charges and are excluded from caller quotas and usage records. Gateways using the shared JDBC health store claim each probe once per target revision and interval. Snapshot deployments use replica-local health, so several gateways can probe the same model. Passive cooldowns continue independently. Clear `background_check` before switching to an incompatible capability, adapter or provider model template. A rejected change keeps the prior alias version and policy.

In **Routing policy**, enable health checks and then background checks. An equivalent `background_check` object in `health_policy` looks like this.

```json
{
  "interval_seconds": 30,
  "timeout_seconds": 5,
  "prompt": "Respond with OK",
  "max_tokens": 8,
  "ignore_statuses": [408, 429],
  "stale_after_seconds": 90
}
```

- `prompt` selects a public template. The exact choices are `Respond with OK.` (default), `Respond with OK` and `ping`. Operators who can read the routing policy can see the choice. `max_tokens` sets an output cap of 1–32 tokens, default 8.
- `ignore_statuses` replaces the complete list. Supply up to 16 distinct integer HTTP statuses from 300 through 599. The default `[408, 429]` preserves the current health on a timeout or throttling response. A probe timeout counts as 408. Use `[]` to treat every failure as unhealthy. A malformed success response always counts as failure.
- `stale_after_seconds` sets the validity of an unhealthy observation from 1 to 10,800 seconds. By default it lasts three probe intervals. An ignored status renews an unexpired unhealthy observation. A valid Chat response clears it. During an unhealthy period new Chat requests can use eligible fallbacks.
- Omitted fields retain their values. For each of these four optional fields, `null` restores the default. The routing API includes `last_check_at_ms` and, when available, `last_check_status` on the primary. The original `health_policy` column keeps failure, cooldown, interval and timeout settings. Additional probe settings share `routing_options` under the same model revision. [AISIX background checks](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/background.rs#L96-L106)

### Spend estimates and team budgets

Open **Spend & budgets** to configure prices for an owned provider and its exact upstream model ID. Prices accept USD, CNY and EUR and support input, cached input and output rates per million tokens. The cached input rate defaults to the input rate. Set the provisional amount to reserve for each attempt. The gateway uses the selected target's price version, including when it switches providers. Team grants use the platform model's provider prices and charge the calling team's budget.

For DashScope Fun-ASR at `/api-ws/v1/inference`, set **Input audio per second (Fun-ASR and metered uploads)** for the exact upstream model ID. Set the token rates to zero for a dedicated Fun-ASR model. A positive rate requires a positive per-attempt hold. A blocking budget requires a duration rate in its currency before the task can start. Each task settles against the rate captured at admission and the highest cumulative provider-reported duration, including partial reports if the task ends early. Usage keeps the duration in milliseconds and leaves token counts empty. An attempt dispatched without a duration report keeps the hold as uncertain spend.

For uploaded transcription and translation, the same rate can settle successful requests with an unambiguous duration report when `CLEVER_LLM_AUDIO_REPORTED_DURATION=true`. Upgrade all replicas and journal readers before enabling it. The default keeps the hold. [Upload billing and replay](llm-audio-upload.md#charging-for-uploaded-audio)

A team can set a day, week, month or quarter cap in one currency. Choose the IANA timezone in **Spend & budgets** or leave the default UTC. Upgrade every serving replica before enabling newly supported budget settings. In the default `memory` mode, the JDBC gateway reserves the configured amount locally before calling the upstream. It writes usage to the shared primary asynchronously. Each replica incorporates committed monetary spend through its existing snapshot refresh. Two replicas can reserve the same remaining balance before either sees the other's charge. For multi-active billing, [use `database` mode](llm-replica-contract.md#choose-a-billing-topology) to reserve token capacity and money in one transaction before dispatch. A rejected attempt receives HTTP 429 with `budget_exceeded` and `Retry-After` in seconds to the applicable reset. Budget denials also include `X-Clever-Budget-Period` and `X-Clever-Budget-Resets-At-Ms` with the absolute reset in Unix milliseconds. Positive blocking limits require a matching price. Missing or mismatched pricing returns HTTP 503 with `budget_price_unavailable`. Token-counting requests use request and concurrency quotas and leave monetary estimates unchanged.

Provider-reported usage settles a quote using the rates captured at admission. A connection-establishment failure or explicit upstream HTTP 429 releases the hold. Other outcomes with missing usage keep the provisional amount as uncertain spend, including expired pending holds already written to the database. In `memory` mode, a crash before delivery can leave no row at all. Reported spend can exceed a hold. Settlement records the full charge even when the net balance becomes negative. The team budget API reports zero `remaining` and the excess in `overrun`. Subtract `overrun` from `remaining` to get the signed balance. The budget blocks later admissions until the balance permits another hold. Budget totals group attempts by their admission timestamp. Daily budgets reset at the next local midnight, including 23- and 25-hour days across daylight-saving changes. Weekly budgets reset on Monday, monthly budgets on the first day, and quarterly budgets on January 1, April 1, July 1 and October 1. Each reset uses the configured timezone. A day and a week starting on the same Monday have different reset times. Clever uses both window boundaries when changing policies, so a cancelled reservation can release its hold in the applicable window. A zero limit blocks new admissions across resets for non-UTC days, weeks, months and quarters. UTC daily limits remain positive. Pricing changes apply to future attempts and do not reprice historical estimates. Changing a configured budget's currency requires zero existing charges and holds in the applicable windows. Reported token counts remain available in **Usage**. [AISIX calendar-quarter budgets](https://github.com/api7/aisix/pull/1483)

For token pricing, multiply uncached input (including cache writes) by the input rate, cache reads by the cached input rate and metered output by the output rate. Add the three amounts and divide by 1,000,000. For OpenAI-compatible Chat and Responses, Clever counts separately reported reasoning at the output rate when the upstream total equals input plus output plus positive reasoning. When output already includes reasoning, Clever counts that output once. With 100 input tokens, 20 answer tokens, 30 reasoning tokens and a reported total of 150, both reporting styles cost USD 0.000150 at USD 1 per million for input and output. The public Chat or Responses usage keeps the upstream counts. Recorded totals are preserved. Earlier attempts retain their original token counts and prices.

#### Billing delivery and local replay

The following delivery and journal settings apply to `memory` mode. See [database accounting](llm-replica-contract.md#database-accounting) for synchronous admission and settlement recovery.

**Default delivery.** Each process tracks up to 8,192 in-flight attempts. The shared asynchronous queue defaults to 131,072 writes in `memory` mode and 10,000 in `database` mode, including active and delayed writes. Usage and routing explanations can consume separate slots for one request. A larger queue absorbs bursts at the cost of extra heap and drain time. It does not improve sustained write throughput. Drain outstanding writes before stopping the gateway. `CLEVER_LLM_USAGE_WRITE_QUEUE_CAPACITY` adjusts queue capacity. Retryable writes get three retries by default, one second apart. `CLEVER_LLM_USAGE_WRITE_MAX_RETRIES` and `CLEVER_LLM_USAGE_WRITE_RETRY_INTERVAL_MS` control these settings. Tracking exhaustion, a full queue, permanent errors, exhausted retries or a process exit can lose an attempt even after a successful inference. Monitor `clever_llm_usage_write_failures_total` and the gateway logs per replica. The counter alone cannot prove delivery of an individual attempt.

**Batch delivery.** In `memory` mode the in-process queue preserves order per request. A single collector groups up to 128 distinct requests for parallel writers. If a usage receipt and routing explanation for the same request are next to each other and both are available, they can share a commit. Each still uses one queue slot. The default window is 1 second from publication of the oldest event in the batch. Set `CLEVER_LLM_USAGE_WRITE_BATCH_WINDOW_MS` in milliseconds (0 disables waiting). Full batches and shutdown start draining early. Queuing, retries and database work can delay visibility beyond the window. PostgreSQL can insert routing explanations and eligible usage and spend details in one transaction. With an active team budget, successful provider-reported token charges can include caller, member and provider budgets, caller/model/target quotas and persistent fixed-window request limits. Conditional budgets, scoped alert thresholds and resource or budget tags still use individual settlement. The writer inserts detail rows in bulk, groups exact charges by team and currency and atomically adds each total to the matching budget balance in the same transaction. A missing or invalid team balance is rebuilt from the ledger under the policy lock. Batches update existing scoped balances without consuming pending holds. Cold scoped projections use the ledger on first admission. Quota increments only affect the matching live windows, and fixed-window counters require the original enabled policy version. Other settlements retain per-record handling. Monitor `clever_llm_usage_write_pending` for queued, retrying and active events. Stop traffic, wait for zero, then check failures and reconcile the ledger before shutdown.

The collector never waits beyond the window for a matching event. Later events keep their own retry allowance and cannot overtake earlier writes for the same request. Unsupported events use the individual writer without forcing unrelated receipts out of their batch. In the default PostgreSQL path, final usage and spend rows retain the attempt key and the price captured at dispatch. Each team and currency gets one atomic increment for an existing database budget balance. Memory-only operation need not have a balance row. Reports continue to use the spend ledger. A mismatched time window invalidates the projection for a rebuild. Policy locks are acquired in team order before commit. Conditional budgets and active scoped alert thresholds force rollback and ordinary settlement. Duplicate keys roll back the entire transaction before individual idempotency checks. Transient SQL errors retain per-event retry limits. File journal replay, external publishers and database-mode admission and settlement keep their existing paths.

**Snapshot refresh.** A background reader builds a consistent generation in a read-only transaction. Existing requests can read the current generation without waiting for that transaction. An atomic reference publishes the completed generation after the age and policy checks. The default five seconds limits normal age from the start of the load. The refresh delay runs from the end of one attempt to the start of the next. Allow time for both loads and the intervening delay. Revocation and dispatch checks still apply.

The loader groups authorized routes in chunks of up to 256 model IDs. PostgreSQL groups caller, member and provider totals by team within each currency and budget window, in chunks of up to 256 teams. Team and subject identities remain separate. The scan still grows with the volume of the active ledger. Local reservations use counters protected by reentrant locks and database settlement still locks affected rows.

**Concurrent charges.** While a priced completion is waiting for its first database write, the gateway counts it in addition to any committed peer charges visible in the same window. Once a write starts, an acknowledgement can be lost after commit. The gateway retains the local estimate and relies on subsequent refreshes to reconcile overlapping totals. In-flight writes, retries and snapshot delay can temporarily mask some peer charges. A second gateway cannot see another gateway's reservations or journal entries.

**Handling failed delivery.** `CLEVER_LLM_BUDGET_FAIL_MODE` defaults to `sticky`. The gateway continues to enforce its local budget view if asynchronous billing delivery fails. Set it to `closed` to reject otherwise eligible new attempts subject to a blocking budget with HTTP 503 `budget_unverified` after a sustained delivery failure. `CLEVER_LLM_BUDGET_CLOSED_GRACE_SECONDS` defaults to 600 and accepts 1–86,400 seconds. This guard applies only to asynchronous billing delivery. It leaves in-flight work, warning-only policies and calls with no matching blocking budget alone. Existing exhaustion checks still return HTTP 429. Snapshot freshness and credential checks still apply independently.

Without a local journal, the next successful billing delivery clears the failure on that replica. If every request is blocked, the replica may keep returning HTTP 503 after the database recovers. Run a controlled billable probe on that replica with a dedicated test team that has no matching blocking budget. Bypass caching and verify the committed attempt by request ID. With a journal, all previously failed entries must be delivered before the guard clears. Check connectivity, disk space and write failures before resuming traffic. A successful management read, an explanation write or an external telemetry export cannot confirm billing delivery. Recovery does not recreate dropped in-memory writes.

**Optional encrypted journal.** Leave all three settings unset for default delivery. To support recovery after restart, set the directory and key together on each replica.

| Setting | Operating requirement |
| --- | --- |
| `CLEVER_LLM_USAGE_JOURNAL_DIR` | A separate persistent, absolute, normalized POSIX path for one gateway process. Use an empty directory owned by the service account with mode `0700` on first use. The last directory may be created if its parent exists. Use no symlinks. Journal files must have mode `0600` and a single hard link. |
| `CLEVER_LLM_USAGE_JOURNAL_KEY` | A dedicated random 32-byte AES-GCM key encoded in standard padded Base64. Store it separately from the volume. Keep it distinct from JWT, credential encryption and attribution keys. Preserve the original key for recovery. |
| `CLEVER_LLM_USAGE_JOURNAL_CAPACITY` | Optional, 1–100,000 entries, default 10,000. Each in-flight reservation and each undelivered completion consumes a slot. Allow up to 256 KiB per encrypted entry, plus filesystem overhead and headroom. |

The gateway reserves capacity before dispatch. The terminal accounting step waits for local encryption and disk synchronization, which adds storage latency. JDBC delivery always runs in the background. The journal covers terminal attempt events only. Request explanations, telemetry and account cooldowns keep their separate delivery paths. If the journal or in-flight tracker is full, or local writes cannot be secured, the gateway can reject new tracked attempts immediately even in `sticky` mode. This capacity protection is independent of the grace period.

Protect the volume and its backups. Encrypted entries can include internal user and caller credential IDs, tags, budget and charge data, and attribution pseudonyms. They exclude conversation content and raw credentials. Watch `clever_llm_usage_write_failures_total` and the local logs. “Usage journal delivery deferred” indicates that the worker retained entries for retry. “Cannot confirm local usage journal write” means local persistence is uncertain. A failure count does not describe how many entries remain or how many were lost.

On startup, Clever locks and validates the directory before replay. The journal is bound to its identity, absolute path, key, JDBC URL and database dialect. Keep the same database behind that URL. Never reuse the address for an unrelated or newly initialized database. Unexpected files, corruption, unsafe permissions, a mismatched binding or a second writer can prevent startup. Preserve the original volume and restore the matching configuration before retrying. Drain entries and use a fresh empty directory before changing the path, key or database binding.

After a restart, the worker retries unacknowledged entries using the original request ID and attempt ordinal. A repeated delivery can finish a pending record without charging a completed attempt twice. The retry delay grows from the configured interval up to 30 seconds. The in-memory queue retry count does not discard journal entries. Shutdown waits for a bounded time and leaves durable unacknowledged entries for replay. A crash before terminal accounting, an unconfirmed local write, an oversized event or loss of the disk or key can still leave a gap. A successful client response alone cannot establish that the charge reached the database. Follow the [handover procedure](llm-replica-contract.md#active-and-standby-handover) before moving traffic.

Automation can read or replace a pricing version with `GET /teams/{team}/llm/pricing/{provider}?model={upstream_model}` and `PUT` to the same URL. Use `/llm/pricing/{provider}` for a platform-owned provider. A replacement body contains `version` and a `price` object with `currency`, `input_per_million`, `cached_input_per_million`, `output_per_million`, `hold` and optional `audio_per_second`. Send `price: null` to clear the price. Read or replace the team budget at `/teams/{team}/llm/budget`. A replacement includes `version`, `currency`, `period` (`day`, `week`, `month` or `quarter`), `limit`, and optional `timezone` (default `UTC`). Use `limit: null` to disable enforcement. Existing UTC daily automation can keep sending `daily_limit`. Use `period`, `timezone` and `limit` to configure a local day or other calendar window. The legacy field is null for these windows, and a legacy update that would replace one returns HTTP 409. Monetary values are decimal strings with up to nine whole digits and six decimal places on write. Read estimates grouped by currency from `GET .../llm/spend` with optional `caller_id`, `model_id` or `provider_id` filters. [AISIX Cloud budgets](https://docs.api7.ai/ai-gateway/traffic-controls/budgets)


### Caller and provider spend budgets

In **Spend & budgets**, select a managed LLM caller token or an eligible provider for the current team. A provider budget counts only that team's calls, including calls made through its platform catalog grants. Each policy has its own day, week, month or quarter window. Every matching blocking policy, including the team budget, must admit an attempt. A warning policy records matching spend and can raise alerts while allowing traffic.

Use `GET /teams/{team}/llm/budgets/{scope}/{id}` where `scope` is `caller` or `provider`. A `PUT` adds `enforcement` (`block` or `warn`) and `thresholds_pct` to the team budget fields. For example, use `"period":"quarter", "timezone":"America/New_York", "limit":"10", "enforcement":"warn", "thresholds_pct":[80,100]`. The report breaks out estimates, active holds, uncertain charges, remaining balance and the next reset. Use `limit: null` with an empty threshold list to disable a scoped policy. A zero limit requires blocking enforcement and an empty threshold list.

Thresholds are optional. Configure up to 20 different whole percentages from 1 to 200. A threshold event is recorded once per scope, subject, window and percentage when settled estimates plus finalized uncertain charges reach it. Saving a policy also checks the active window's finalized amounts. The Console and `GET /teams/{team}/llm/budget-alerts` show the event's original window and delivery state.

Configure the same `CLEVER_LLM_BUDGET_WEBHOOK_URL` on every replica to deliver events to an operator-controlled HTTPS endpoint. For a loopback fixture, an explicitly allowlisted loopback host may use HTTP. Set `CLEVER_LLM_BUDGET_WEBHOOK_BEARER` if the receiver requires a bearer credential. The callback is a JSON POST with the event ID, team and scope IDs, threshold, period and monetary amounts. Treat the event ID in `Idempotency-Key` as the deduplication key at the receiver. HTTP 2xx completes delivery. Other outcomes retry five times after the initial attempt, with delays of 1, 2, 4, 8 and 16 seconds and additional poll time. An expired delivery lease allows another replica to resume. If a receiver accepts an event before the gateway can acknowledge it in the database, the receiver may see the same event again. [AISIX budget alerts](https://docs.api7.ai/ai-gateway/traffic-controls/budget-alerts)

### Per-member spend budgets

Choose **Per team member** under **Spend & budgets**, or use `GET` and `PUT /teams/{team}/llm/budgets/team_member/{team}`. The last ID must equal the managing team. Use the version returned by GET. This example gives each member a monthly USD 25 cap.

```json
{"version":0,"currency":"USD","period":"month","timezone":"Asia/Shanghai","limit":"25","enforcement":"block","thresholds_pct":[]}
```

Each enabled, verified owner of a team-bound local API token has a balance in that team. Two tokens owned by one member draw on the same limit. The same person in another team has a separate balance. Callers without a verified local membership skip only this scope. Authentication, grants and other matching budgets still apply. A conditional `member_id` rule can impose a tighter limit. Use zero to block or a versioned update with `limit: null` to disable. This scope supports blocking only and no alerts. Estimated, held and uncertain spend are totals across attributed members (`totals_scope=all_members`). Remaining and overrun are null because balances are individual.

### Budget tag assignments

Use `GET` and `PUT /teams/{team}/llm/budget-tags/{kind}/{id}` with team-scoped read and manage permissions respectively. Assign tags via the management API, then select conditions in the console. Use non-secret labels only. This body replaces all tags on one resource. Use the current version and an empty tags object to clear them. Stale edits return HTTP 409.

```json
{"version":0,"tags":{"region":"west","pool":"interactive"}}
```

| Kind | ID | Resolution |
| --- | --- | --- |
| `member` | Local member ID | First layer for `tag:<key>` |
| `team` | Same team ID | Overrides member values per key |
| `caller` | Team-bound API token ID | Overrides both preceding layers per key |
| `model` | Team model ID | Alias values for `model_tag:<key>` |
| `target` | `{modelId}:{providerId}` | Primary or fallback target values for `model_tag:<key>` |

Tag keys and values follow the provider tag rules below. Each model condition can match the alias or the selected target, even if both define the key. Missing values fail equality. Request headers cannot set budget tags. A configured OIDC issuer can [supply verified cost tags](#apply-verified-cost-tags) for its own requests. Nested model-group inheritance is unavailable. Bindings follow stable team and subject IDs. Clear them before removing a subject if a future grant to the same ID should start without those labels.

LLM migration 48 adds one assignment table, two nullable conditional selector columns and three attempt-tag tables. Upgrade all writers and readers before enabling these features. Older gateways cannot enforce these policies or replay tagged V2 journal records. The new reader also accepts V1. Local balances include published spend and local reservations, subject to refresh lag and the existing delivery health policy. Use database accounting for transactional reservations across replicas.

### Conditional spend budgets

Open **Spend & budgets** and select **Add conditional budget** to cap spend for a subset of a team's requests. The same policies are available at `/teams/{team}/llm/conditional-budgets`. List up to 32 policies with `GET` or create one with `POST`. Each policy combines the team with one or more exact selectors in `match`. Use `caller_id` for a managed LLM caller token, `model_id` for a team-visible alias, `provider_id` for a provider, `provider_account_id` for a configured platform credential account, and `member_id` for a user in the team. Use `provider_key_tag:<key>` for provider registration tags and `provider_account_tag:<key>` for credential account tags. Use `tag:<key>` and `model_tag:<key>` for [budget tag assignments](#budget-tag-assignments). All supplied selectors must match. Provider and account conditions follow the credential selected for each attempt, including fallback attempts. Member attribution follows the verified owner of a team-bound Clever API token across that member’s tokens in the team. Shared OIDC caller mappings and platform-only credentials have no member attribution.

```json
{
  "match": {"member_id": "team-member-user-id", "provider_account_tag:region": "us-east"},
  "currency": "USD",
  "period": "day",
  "timezone": "Asia/Shanghai",
  "limit": "25"
}
```

Use **Providers → Edit → Add provider tag**, or include a `tags` object in a versioned provider management request. A PUT without `tags` keeps the configured map. An explicit empty object clears it. Keys use lowercase ASCII letters, digits and underscores, start with a letter, and have at most 63 characters. Each registration accepts up to 32 tags with nonempty, case-sensitive string values of at most 128 Unicode characters. Values must have no control characters or surrounding whitespace. Provider tags are non-secret metadata and are visible to authorized teams with a grant for the provider.

Priced attempts retain effective caller tags, alias and selected target tags, and provider and credential account tags at admission. Spend uses that recorded snapshot and the member identity for the pending hold and later settlement. Tag edits affect fresh dispatches and preserve earlier attribution. Older attempts contribute only to the selectors for which attribution was recorded.

For a Chat alias with multiple targets, a blocking provider budget or a conditional budget with a provider, credential account or corresponding tag selector can exclude a single candidate. In the snapshot path, weighted round robin and consistent hashing preview the published balances and applicable local holds before ordering. A model tag supplied only by the target can exclude that candidate. A match on the alias alone is shared. If all appear excluded, normal admission determines the actual denial. The preview acquires no reservations. Each candidate still faces admission with its selected credential. New holds and refunds can change availability after the preview. Ordered failover, metric-based ordering, requests tied to uploaded files and legacy JDBC routing retain per-attempt checks. It does not switch credentials within a provider to escape a cap. If the first target is excluded, the next eligible one can serve the request even with `max_fallbacks=0`. Excluded candidates consume no attempt, fallback slot, quota or spend hold. A real upstream failure still follows the configured retry policy.

Team and caller caps and conditional budgets that match only the caller, member or alias apply across targets. If one of these blocks admission, or every target is over budget, the gateway returns HTTP 429 `budget_exceeded` with the reporting rule’s reset headers. When every target was refused by its own target budget before any upstream attempt, the reported rule is the first target’s in configured order, whichever target a weighted order started from. Missing required prices and unverifiable admission stop dispatch. A request bound to a prior response cannot switch targets. A stream that has started stays on its original upstream.

An individual policy is available at `GET /teams/{team}/llm/conditional-budgets/{id}`. Its response includes the selectors, version, current window and matched estimated, held and uncertain spend. Update the currency, period, timezone and limit with a versioned `PUT`; the selectors are immutable. Create a policy with the new selectors to change which requests it covers. Remove a policy with `DELETE .../{id}?version={version}`; deleting it preserves usage and spend history. A new policy includes matching attempt costs already recorded in its current window. Changing currency requires no charges or holds in the union of the existing and replacement windows.

Conditional policies are blocking caps. Use a zero limit to block every match before dispatch or `limit: null` to disable enforcement and keep reporting matched totals. A positive cap requires a matching price and uses the same JDBC reservation and settlement rules as team and scoped budgets. Every matching cap must admit the request. [AISIX budgets](https://docs.api7.ai/ai-gateway/traffic-controls/budgets) · [AISIX conditional policy change](https://github.com/api7/aisix/pull/1486)

## Replica consistency

Configure all replicas with the same authoritative primary database. Alias resolution returns a secret-free selection containing stable IDs and both row versions. The caller can authorize the selected model ID. Immediately before each outbound attempt, the registry validates the destination and reads the joined rows again, including eligibility, versions and the current encrypted key. It releases the connection before handing the credential to the transport. Committed configuration changes invalidate prior selections on both replicas. A request that has already passed the final read may finish.

Configuration changes use the JDBC row versions as the invalidation signal. Mutation audit records contain resource metadata and the HTTP outcome. Credential rotation, clearing and disablement apply to subsequent eligible dispatches.

## Issue a caller token

From an authorized management session, send `POST /tokens` with a token name, `llm.invoke` and the stable IDs of the model aliases the client may use. For platform models use `teams: []` and global `llm.manage`. For team models specify one team, and the session must be able to delegate the requested permission in that team. For example:

```json
{
  "name": "reporting-client-v1",
  "team_id": "<team-id>",
  "permissions": ["llm.invoke"],
  "allowed_model_ids": ["<model-id>"],
  "expires_in_days": 7
}
```

Use the model ID returned by the registry's create or list API. Grants accept up to 100 distinct IDs from the token's platform or team scope. Omitting the list or sending an empty list grants zero models, including for existing and administrator-issued tokens. Issuance stores the token and all grants in one transaction. The response contains the bearer in `access_token` once. Keep `token.id` for revocation and usage attribution. An authorized management session can read the surviving grants via `GET /tokens/{id}`.

In **Caller tokens → Granted models**, replace the model selection, suspend the token, or clear the suspension. The existing bearer, caller ID, usage history and quotas carry across these changes. Team callers manage models in the token's team. Platform edits require global `llm.manage`.

`GET /tokens/{id}` returns the current `version`, `allowed_model_ids` and `suspended` state for an eligible LLM token. Send `PATCH /tokens/{id}` from an authorized interactive session with that version and at least one change:

```json
{"version": 0, "allowed_model_ids": ["<model-id>"], "suspended": true}
```

Omit a field to keep its value. An empty `allowed_model_ids` removes every model grant. A successful update returns HTTP 204. HTTP 409 requires a fresh read before editing again. Revoked or expired tokens cannot be reactivated. Reads and mutations return `Cache-Control: no-store`. The mutation audit records the resource, actor and outcome.

To rotate, issue a new token with a new name and the desired model IDs, switch the client, then revoke the old token with `DELETE /tokens/{old-id}`. The replacement has its own credential ID. Both tokens remain usable within their respective grants until the old token is revoked or expires. Removing a model also removes its grants. Recreating the alias requires granting its new model ID.

Discovery and invocation require an authorized caller and an explicit grant to an enabled, routable alias. Each dispatch rechecks the caller and the selected route. A suspension, grant removal or revocation observed at that check blocks the attempt. An attempt already past the check may finish. Only the stable caller credential ID reaches the transport alongside the provider credential.

Use the default `memory` mode with a [single active gateway](llm-replica-contract.md#snapshot-authorization-in-memory-mode) when delayed revocation is acceptable. Local API-token JWTs and OIDC callers mapped to them use the current verified LLM snapshot for the token, account, team membership and roles. Revocation can lag until refresh or expiry, normally up to 5 seconds and during a qualifying JDBC outage up to 1 hour by default. This mode uses asynchronous billing writes and optional journal synchronization. Select `CLEVER_LLM_ACCOUNTING_MODE=database` for live JDBC delegation checks and shared reservations. Management authorization is unchanged.

This uses the AISIX explicit model-ID grant design. [AISIX caller key](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-core/src/models/apikey.rs)


## Connect Claude Code or Codex

In **LLM gateway → Team access → Model aliases**, open **Client setup** for an enabled alias granted to your team. Copy the command for your client and run it in a Bash or Zsh terminal. Supply a Clever caller token scoped to that alias at the hidden prompt. The copied command uses the current gateway origin and passes the token through an environment variable for the client process. If you can issue caller tokens, the setup dialog can open the existing one-time issuance form with this alias selected.

Claude Code uses an Anthropic Messages Chat alias with a native Anthropic primary. Its Messages and token-count calls preserve the stable version header, bounded beta list and `beta=true` query when present. The coding-tool flow supports custom tools, streamed tool results and native thinking blocks. Beta requests use native Anthropic targets, while stable Messages requests retain their existing Chat translation support.

Codex uses the Responses protocol over HTTP SSE. The guided configuration supports function tools and stateless history replay on native Responses, Responses through Chat, and a stateful-capable alias receiving `store:false`. The command sends the caller token to Clever's `/v1` base. The installed client controls which tools it declares. Disabling apps and multi-agent features does not guarantee a function-only request.

Codex CLI 0.180.0 declared the `message_user` and `goals` namespaces in the controlled goal-reader check. Use a **Responses through Chat** alias (`responses_bridge`) for that profile. A third-party native Responses endpoint rejects those declarations before dispatch. The [native Lite selection rules](llm-responses-contract.md) apply separately. Check your installed client version before enabling tools.

To verify a local bridge with a disposable gateway, run `python3 scripts/smoke_llm_codex_cli.py --jar /path/to/clever-core.jar --capability responses_bridge`. The synthetic provider requests the declared goal reader twice. For namespaced clients the bridge sends `goals__get_goal` upstream. The check requires both local results and a final streamed answer in three provider calls. It does not exercise a live model or certify the native profiles.

[Claude Code gateway protocol](https://code.claude.com/docs/en/llm-gateway-protocol) · [Codex client configuration](https://developers.openai.com/codex/config-reference/)

### Run the tool-output comparison

Use an existing GraalVM 25 JVM package and the installed Claude Code and Codex binaries.

```sh
python3 scripts/measure_llm_tool_output.py /path/to/clever-core.jar --pairs 2
```

Both measurement scripts accept `--task`. Run each task separately with `--pairs 2` to reverse the order in the second pair. Each arm starts with a fresh workspace. The baseline contains 64 copies of one line and the collapsed fixture keeps one. The loopback control removes a required line and must fail the evidence check.

| Task | Real-model grading | Evidence that must survive |
| --- | --- | --- |
| `build-log` (default) | Reproduce the error, detail and exit status in order. | Keep the unique error even when most of the log repeats. |
| `locate-code` | Identify the exact function definition by path and line. | Keep distinct hits, including calls and similar names. Deduplicating by symbol alone can hide the definition. |
| `fix-test` | Return the corrected assertion with the original boundary input. | Keep the contract, failure location, observed result and exit status. Changing the input to make the test pass fails grading. |

The fixtures contain synthetic text. The clients only read a file. The grader checks the proposed assertion as text and never executes model output. The loopback run verifies tool evidence and request accounting. It reports CLI versions, UTF-8 bytes, wall time, tool calls, matched routes and settled attempts. Loopback token counts are synthetic. A null cache count means the fixture supplied no cache usage. [Tool-output experiment](https://github.com/funky-eyes/clever/issues/295)

### Measure the same task with real models

Use a disposable test environment with the installed Claude Code and Codex binaries. Choose an approved test team and alias for each CLI. Use the same provider route, model settings and budget for both arms of each within-CLI comparison. Pin the alias to a single provider account for an account-level cost comparison. Allocate the request and spend limits in Clever before running. Use a team administrator session without platform administrator privileges to issue one fresh, dedicated Clever API token per arm. Grant each token only `llm.invoke` and that CLI's selected alias. A separate management bearer needs `llm.manage` in the test team to read attempt records.

Inject credentials through the test environment's secret manager. Issue a fresh set of caller tokens for each invocation so every arm starts with zero prior usage.

| Environment variable | Credential |
| --- | --- |
| `CLEVER_EXPERIMENT_MANAGER_TOKEN` | Management bearer for the test team |
| `CLEVER_EXPERIMENT_CLAUDE_BASELINE_TOKEN` | Claude Code baseline caller |
| `CLEVER_EXPERIMENT_CLAUDE_COLLAPSED_TOKEN` | Claude Code collapsed caller |
| `CLEVER_EXPERIMENT_CODEX_BASELINE_TOKEN` | Codex baseline caller |
| `CLEVER_EXPERIMENT_CODEX_COLLAPSED_TOKEN` | Codex collapsed caller |

This command sends inference requests to the selected Clever gateway. Use its HTTPS origin or an HTTP origin on `127.0.0.1`. Each arm caps gateway inference requests at four. Clever records upstream attempts and enforces the configured test budget.

```sh
python3 scripts/measure_llm_tool_output_gateway.py \
  --gateway https://clever-test.example.com --team 11111111-1111-4111-8111-111111111111 \
  --claude-alias test-messages --codex-alias test-responses --task locate-code --pairs 2 \
  > comparison.json
```

Claude Code uses the Read tool and Codex uses its read-only sandbox. The runner checks the complete fixture read and grades the answer for the selected task. Compare `collapsed_minus_baseline_tokens` only for successful pairs with matching routes and complete provider usage. Negative values indicate fewer tokens. Include failed tasks in the success rate even when their token delta is unavailable. The JSON report records the matched arms, outcomes, request IDs, attempt ordinals, provider model and settled usage. It reports cached input separately as the change in the dedicated caller's aggregate. Missing usage stays unavailable. Review task success and route consistency before interpreting token differences. [Real-model evaluation](https://github.com/funky-eyes/clever/issues/295)

## Authenticate an inference caller with OIDC

Set `CLEVER_LLM_OIDC_ISSUERS` or `clever.llm.oidc.issuers` in the operator properties file to a JSON array. Use a single-line JSON value in a properties file. With the setting absent or empty, inference continues to use Clever API tokens. Set the same configuration on each serving replica.

```json
[
  {
    "issuer": "https://identity.example.com",
    "audience": "clever-inference",
    "bindings": [
      {"subject":"reporting-job","team_id":"<team-id>","caller_id":"<token.id>"}
    ]
  }
]
```

Register a separate inference audience in the identity provider. Use the issuer's exact discovery identifier and the token's case-sensitive `sub` claim. The caller ID is the `token.id` of an existing API token in exactly the configured team. Give that caller `llm.invoke` and the model grants it needs. Send the issuer's signed JWT as the bearer on an LLM inference endpoint. Model discovery, model grants, quotas and usage accounting use the same caller ID as its Clever API token. The selected caller's Clever grants determine the available permissions.

Clever verifies RS256 signatures through the issuer's discovery and JWKS endpoints and checks issuer, audience and token times. The regular OIDC JWKS cache and allowed-host settings apply, and HTTPS is required by default. A new JWKS key ID triggers refresh subject to the existing one-second refresh floor. The binding authorizes LLM data-plane routes only. It grants no MCP, account provisioning or management access.

Add `"enabled":false` to disable a binding. Binding and issuer configuration changes take effect when replicas restart with the new configuration. Removing a model grant, suspending a caller or revoking the token affects both bearer types once the gateway observes the change. In `memory` mode the [snapshot window](llm-replica-contract.md#snapshot-authorization-in-memory-mode) also applies to human delegation. OIDC discovery and JWKS refresh may contact the identity provider in every mode.

### Map verified claims to a caller

An issuer profile can define `claim_mappings` instead of or alongside direct `bindings`. Each mapping selects one existing team-scoped caller token. For example, add the following property to the issuer profile.

```json
{
  "claim_mappings": [
    {
      "name": "reporting-analysts",
      "priority": 10,
      "match": [
        {"claim": "department", "op": "exact", "values": ["finance", "risk"]},
        {"claim": "realm_access.roles", "op": "contains", "values": ["analyst"]}
      ],
      "resolve": {"caller_id": "<token.id>", "team_id": "<team-id>"}
    }
  ]
}
```

An exact subject binding takes precedence, including a disabled binding or one whose target no longer authorizes the request. With no binding, the first enabled mapping whose conditions all match selects the caller. Smaller priorities run first, then names in ascending order. Priority defaults to zero. Set `enabled` to `false` to skip a mapping. A literal claim name takes precedence over a dotted path through nested objects. `exact` compares a string and `contains` searches the string members of an array. Both use case-sensitive comparison and accept any of the values listed in the condition.

An unmapped identity or an inactive or wrongly scoped caller receives HTTP 401. Requests needing an additional model grant receive HTTP 403. Identities mapped to the same caller share caller-wide quotas, budgets and aggregate usage. Tag conditions can distinguish their effective cost labels. Chat caching stays partitioned by issuer, subject and caller only under the default caller scope, while team scope shares eligible entries across the alias's authorized team callers. Request explanations are always partitioned by verified issuer, subject and bound caller, even when cache scope is team. Usage records omit JWTs, raw subjects and mapping names. When enabled, the cost tags below retain selected claim values. To break down usage by verified local token owner, OIDC identity, issuer or selected rule, see [team-scoped usage attribution](llm-attribution-export.md). Collection requires the dedicated `CLEVER_LLM_USAGE_ATTRIBUTION_KEY` on each gateway. [AISIX claim mappings](https://docs.api7.ai/ai-gateway/traffic-controls/claim-mappings)

The [claim-mapping verification matrix](llm-oidc-claim-mapping-verification.md) records the checked selection, revocation and identity-ownership contracts, source revisions and remaining attribution differences.

### Apply verified cost tags

To classify priced attempts by business unit or region, add `tag_claims` to an issuer in `CLEVER_LLM_OIDC_ISSUERS`. Omit it or set it to `{}` to keep existing behavior. Restart all serving replicas with the same settings. This example lets a reviewed issuer supply two cost labels.

```json
[
  {
    "issuer": "https://identity.example.com",
    "audience": "clever-inference",
    "bindings": [
      {"subject":"reporting-job","team_id":"<team-id>","caller_id":"<token.id>"}
    ],
    "tag_claims": {"region":"billing.region","department":"cost_unit"}
  }
]
```

After JWT verification and caller resolution, each valid value replaces the matching team or caller tag for this request. For example, a verified `billing.region` value of `east` overrides a static `region=west` and matches a conditional spend selector of `{"tag:region":"east"}`. Local API tokens keep their original member, team and caller tags. An external identity cannot inherit the bound API token owner's member tags. These labels grant no permissions. Request headers cannot set them.

- Configure at most 32 lowercase tag keys using the resource tag rules. Each claim name is 1–512 ASCII characters using letters, digits, underscores, hyphens and dot or slash separators. A literal claim, including an HTTPS namespaced claim, wins over dotted traversal. A missing or invalid value leaves the previous assignment in force. Keep a team or caller budget for requests that have no matching tag.
- Strings and finite numbers produce one label. For a nonempty array of strings and numbers, Clever removes duplicates, sorts by UTF-8 bytes and joins with commas. An invalid element invalidates the entire array. Each value and the combined result must fit the 128-code-point limit and pass resource tag validation. Objects, booleans and nulls are ignored.
- Use only classifications controlled by the issuer. Map no secrets or personal identifiers. Clever rejects reserved identity, authorization and credential names in the configuration, and ignores apparent email addresses and common bearer credential formats. These checks cannot detect arbitrary sensitive data under a custom name. Review the issuer's [standard claims](https://openid.net/specs/openid-connect-core-1_0.html#StandardClaims) and [access token privacy guidance](https://www.rfc-editor.org/rfc/rfc9068#section-6) before enabling the mapping.
- Effective values are recorded in clear text for budget reservations and priced usage, including deferred settlement. The optional usage attribution key is independent of this storage. Upstreams do not receive the selected labels. Treat the usage journal and tag tables as sensitive.

## Use an OpenAI client

Point the SDK at Clever's `/v1` base URL and supply the Clever-issued API token. `GET /v1/models` returns the public aliases currently accessible to that token. `POST /v1/chat/completions` returns one buffered text or function-tool completion. The following example uses the OpenAI Python SDK.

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

Set a provider's base URL to its API prefix, for example `https://api.openai.com/v1`. The adapter appends `/chat/completions`, sets the managed bearer and JSON headers, and sends the configured provider model ID. Caller authorization, cookies and other client headers are excluded. Redirects are disabled. Success returns the public alias, completion ID, creation time, one assistant message with text or function calls, finish reason, and the three standard token counts when supplied by the provider.

| Request field | Supported values |
| --- | --- |
| `model`, `messages` | Registered public alias and a nonempty array of messages. Use a text string or [typed content](#typed-content-and-image-input) for a message. Assistant tool-call messages and tool results use the shapes below. |
| `temperature`, `top_p` | Numbers in [0, 2] and [0, 1] respectively. |
| `max_tokens`, `max_completion_tokens` | One positive 32-bit integer limit. |
| `presence_penalty`, `frequency_penalty` | Numbers in [-2, 2]. |
| `stop` | A nonempty string or an array of one to four nonempty strings. |
| `n` | Defaults to one. Set 2–4 for multiple indexed answers on eligible OpenAI-compatible Chat targets. |
| `tools`, `tool_choice`, `parallel_tool_calls` | OpenAI function tools, selection and parallel control. |
| `response_format` | `text`, `json_object` or `json_schema` in the OpenAI object form. |
| `reasoning_effort` | Optional effort level for a reasoning-capable OpenAI-compatible target. |
| `logprobs`, `top_logprobs` | Set `logprobs: true` to return token probabilities. Optional `top_logprobs` accepts integers from 0 through 20 and requires `logprobs: true`. |
| `stream`, `stream_options` | Boolean, defaults to false. Streaming accepts the optional boolean `include_usage`. |

Send one UTF-8 JSON object with `Content-Type: application/json`. Unknown fields, multipart content and unsupported legacy `functions` / `function_call` shapes return HTTP 400. An OpenAI-compatible wire target, the dedicated Anthropic Chat adapter, eligible Vertex Gemini 2.0/2.5 targets, Vertex Claude and the Bedrock Converse Chat adapter accept the strict legacy subset under [Function tools](#function-tools). Vertex Gemini 3.x and other translated adapters do not. Explicit null top-level legacy fields and assistant-history `function_call: null` are treated as absent. Application-level errors have an `error` object with `message`, `type`, `param` and `code`. Invalid caller credentials return 401; a denied, missing or stale model selection returns 403. The chat body limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES` (413). The listener can reject a body over its own transport limit before handing it to the API.

To request two alternatives, set `n=2` on `chat.completions.create`. The gateway selects eligible `openai` Chat targets only. Audio, Azure and protocol translation are excluded. An alias with Chat guardrails, an applicable guardrail binding, caching, semantic routing, an ensemble or Headroom rejects a multi-choice request before inference. Keep the default when using those features.

A buffered result contains one answer per index in order. Stream consumers should group deltas and tool calls by `choice.index`, even if a chunk contains more than one index. Every choice needs its own finish reason before `[DONE]`. Duplicate indices in a single chunk, additional deltas for a finished choice and an incomplete final stream are upstream errors. Reported usage is one aggregate for the attempt. The gateway estimates missing usage from all observed alternatives.

Provider owners can set `request_parameters` when creating or updating an OpenAI-compatible, Azure OpenAI, or Anthropic provider. The settings apply to the selected provider's outbound Chat, Responses, or Messages generation body, including requests translated to one of those wires. All credential accounts within a provider share the settings. Each attempt uses the revision of the provider authorized for that attempt.

1. `param_renames` can rename the three equivalent token-limit field names `max_tokens`, `max_completion_tokens` and `max_output_tokens`. A present source value wins over a present destination value. A rename keeps the original numeric limit. Configure at most one source per destination, without chaining renames.
2. `param_constraints` clamps an existing `temperature` between `temperature_min` and `temperature_max` when set. Bounds use the selected provider's numeric range.
3. `default_body_fields` fills omitted sampling parameters. All three wires support `temperature` and `top_p`. Chat also accepts `presence_penalty` and `frequency_penalty`, and Messages accepts `top_k`. A configured default applies only if the outbound wire supports that field.

For example, `{"request_parameters":{"param_renames":{"max_completion_tokens":"max_tokens"},"param_constraints":{"temperature_max":0.7},"default_body_fields":{"top_p":0.9}}}` updates these settings for a versioned provider. Omit `request_parameters` to retain the policy or send `{}` to clear it. Model selection, usage and stream options, tools, state, media, and credentials are governed by the existing request contract. [AISIX request parameter handling](https://docs.api7.ai/ai-gateway/endpoints/request-parameters)

Use an OpenAI-compatible Chat target that supports token log probabilities. When requested, the provider's choice-level `logprobs` accompanies both buffered completions and SSE chunks. Requests skip provider-native translation targets and bypass response caches. An authorized alias with no compatible target, an ensemble policy, or an enforcing output guardrail returns HTTP 400 before dispatch. [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)

A provider rate limit returns 429. A provider timeout or expiration of the full-body deadline returns 504. Other upstream failures, redirects, malformed completions and responses exceeding `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` return 502. Upstream error text and response headers stay private. Configure the connection and request deadlines with `CLEVER_UPSTREAM_CONNECT_TIMEOUT_MS` and `CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS`.

The SDK acceptance script launches the packaged JVM server with a temporary H2 database and a loopback provider. With GraalVM JDK 25 and the OpenAI Python SDK installed, run `python3 scripts/smoke_llm_openai_sdk.py core/target/clever-core-<version>.jar`.

### Typed content and image input

Use a text string or a nonempty array of `{"type":"text","text":"…"}` parts for `developer`, `system`, `user`, `assistant` and `tool` messages. A tool result still requires `tool_call_id`. The existing assistant tool-call message can omit content or supply null.

Only user messages can include `image_url` parts. Parts are sent in their original order for both buffered and streaming chat. For example:

```json
[
  {"type":"text","text":"Describe this image."},
  {"type":"image_url","image_url":{"url":"https://images.example.com/photo.jpg","detail":"low"}}
]
```

Use an absolute HTTPS URL with a hostname, without user info or a fragment. Signed query strings are preserved. Inline images use `data:image/<format>;base64,<payload>` with JPEG (`jpeg`), PNG, WebP or GIF and standard Base64 with padding where needed. Optional `detail` accepts `auto`, `low` or `high`. Clever validates the field shapes and URL or Base64 syntax within the existing request-byte limit. The provider retrieves remote images and validates image bytes. Choose a model that supports vision and follow its format and size limits. The response uses the existing text and function-call formats. [OpenAI Images and Vision](https://developers.openai.com/api/docs/guides/images-vision)

Run `python3 scripts/smoke_llm_multimodal.py <jar>` against a disposable PostgreSQL database with the environment under [Console acceptance](#console-acceptance).

### Chat audio input

Set the model alias capability to **Chat Completions with audio input** (`chat_audio_input`). Use an audio-capable OpenAI-compatible or Azure OpenAI model for the primary and each fallback. Grant the alias to the caller token as usual. The alias also accepts ordinary text Chat Completions. Upgrade every serving replica before enabling the capability.

Include an `input_audio` part in a user message, optionally alongside text. The `data` value is the standard Base64 encoding of a WAV or MP3 file, with padding where required.

```python
import base64

with open("sample.wav", "rb") as audio:
    data = base64.b64encode(audio.read()).decode("ascii")

completion = client.chat.completions.create(
    model="audio-chat",
    messages=[{"role": "user", "content": [
        {"type": "text", "text": "Transcribe this clip."},
        {"type": "input_audio", "input_audio": {"format": "wav", "data": data}},
    ]}],
)
```

Use the configured client from the Chat example and set `stream=True` to receive the usual text SSE response. When supplying `modalities` with audio input, use `["text"]`. Clever validates the audio part and forwards its data and order unchanged. The entire JSON body, including the Base64 audio, must fit the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. The upstream validates the audio file and applies its own model limits. This capability covers audio input with text or function-tool output. [OpenAI audio input](https://developers.openai.com/api/docs/guides/audio-chat-completions)


### Chat audio output

Set the alias capability to **Chat Completions with audio output** (`chat_audio_output`). Select an OpenAI-compatible or Azure OpenAI model that supports audio output for every registered target. The alias accepts ordinary text Chat, and an audio request requires the caller's usual model grant. Upgrade all serving replicas before enabling the capability.

```python
completion = client.chat.completions.create(
    model="voice-chat",
    modalities=["text", "audio"],
    audio={"voice": "alloy", "format": "wav"},
    messages=[{"role": "user", "content": "Read this sentence aloud."}],
)
audio = completion.choices[0].message.audio
```

Buffered audio accepts `wav`, `aac`, `mp3`, `flac`, `opus` and `pcm16`. Read `id`, Base64 `data`, `transcript` and `expires_at` from `message.audio`. For `stream=True`, request `pcm16` and read `delta.audio` for the audio ID, byte segments, transcript and expiry. Select `["audio"]` for audio only or request both text and audio. Use the provider’s voice name or a voice object with an `id`.

Audio streams share the normal request deadline and stop when the client disconnects. Each SSE event fits the smaller of 256 KiB and the configured upstream response limit. The total projected SSE bytes fit that response limit as well. Once the gateway sends response bytes, the stream stays bound to that provider attempt. Output guardrails inspect the transcript. Enforcement buffers at most 1 MiB and 4,096 frames before releasing audio. A transcript match that calls for redaction blocks audio because the same words may be present in the encoded bytes.

Audio output calls use normal per-attempt routing, quotas and provider-reported usage. Use one choice and plain Chat messages. Audio output bypasses response caches and is unavailable in ensemble mode. Tool calls, structured outputs and continuing an earlier turn via its audio ID are outside this request shape. [OpenAI SDK audio delta](https://github.com/openai/openai-python/blob/main/src/openai/types/chat/chat_completion_chunk.py) · [AISIX Chat audio](https://docs.api7.ai/ai-gateway/endpoints/chat-audio)

### System and developer instruction order

When translating Chat history for Anthropic Messages, Bedrock Converse or Vertex Gemini, Clever uses the provider’s native system field for the opening system and developer messages. For the official Anthropic Messages endpoint and [Claude model families that support mid-conversation instructions](https://platform.claude.com/docs/en/build-with-claude/mid-conversation-system-messages), later instructions remain native system messages when they follow a user turn and precede an assistant turn or end the history. Other positions, older models, Anthropic-compatible endpoints, Bedrock and Vertex receive labeled user reminders. A provider can give those reminders the priority of user content.

When instructions appear among tool results, the full group of matching results comes first. Vertex sends the function responses together in their own content entry. Missing, duplicate or unmatched tool results fail validation before dispatch. The Anthropic behavior also applies to Responses requests bridged through Chat. [AISIX instruction placement](https://github.com/api7/aisix/pull/1488)

### Function tools

Send one to 128 unique `tools` of type `function`. Function names use 1–64 ASCII letters, digits, underscores or hyphens. Each declaration accepts `name` and optional `description`, `parameters` (a JSON Schema object) and `strict`. Use `tool_choice` values `none`, `auto`, `required` or the OpenAI named function object. Set `parallel_tool_calls=false` to limit the completion to one call.

For a tool completion, read `message.tool_calls`, which contains the call ID and function name with the argument string. The application validates that string and decides whether to execute the function. To continue the conversation, send the assistant message with its original `tool_calls` and a text `tool` message for each result using its `tool_call_id`. The gateway authorizes and meters this as a new completion.

In SSE, consume `delta.tool_calls` by index. The first delta for an index identifies the function call and later deltas carry argument fragments. Assemble fragments in the client. Wait for `finish_reason=tool_calls` and `[DONE]` before executing. Clever validates indexed tool calls against the selected function names and forwards their argument fragments. Text and tool responses use the same quotas, timeouts and usage reporting. [OpenAI function calling](https://developers.openai.com/api/docs/guides/function-calling)

If an OpenAI-compatible Chat endpoint streams whole tool calls without indices, set `CLEVER_LLM_CHAT_COMPLETE_TOOL_DELTAS=true` or `clever.llm.chat.complete.tool.deltas=true` on **every replica** and restart them. The option defaults to false. It applies to Chat SSE and the Messages, Responses and Gemini interfaces when translated through that Chat wire. Azure OpenAI, native provider protocols, legacy `function_call` and buffered replies keep their existing behavior.

With this option, every unindexed call must have a unique ID in its choice, type `function`, an allowed function name and an argument string containing exactly one strict JSON object of at most 65,536 UTF-16 units. Clever assigns consecutive indices starting at zero per choice and maps a final `stop` to `tool_calls` for these calls. Explicit null indices, incomplete arguments, mixed indexed and unindexed calls in the same choice, and excess calls fail. Indexed streams still support argument fragments. Always wait for a successful terminal event and validate each argument against the tool's schema before execution.

An OpenAI-compatible wire target, the dedicated Anthropic Chat adapter, eligible Vertex Gemini 2.0/2.5 targets, Vertex Claude and the Bedrock Converse Chat adapter also accept a strict legacy subset. Declare one to 128 unique `functions`. Omit `function_call` or set it to `auto`, `none` or `{"name":"…"}` for a declared name. History may carry an assistant `function_call` object with `name` and an `arguments` string containing one JSON object. Limit the argument string to 65,536 UTF-16 code units. Follow it by a `role: "function"` message with the matching name and text content. The dedicated Anthropic adapter links history `tool_use` and `tool_result` blocks by a generated ID. A legacy request may declare more than one `functions` entry, but more than one generated call in one choice is rejected. Do not mix legacy and modern fields. Undeclared calls and other shapes are rejected.

Read `message.function_call` in JSON. Validate the argument string before executing the function. For SSE, the gateway collects arguments separately for each choice. The gateway emits the legacy `delta.function_call` only after validating the complete JSON object and the matching `finish_reason: "function_call"`. A stream interrupted before that point can contain earlier ordinary text, but no partial legacy call. An empty text value is distinct from function data, which occupies the `function_call` object. The existing `n` limits still apply, including no active guardrails with multiple choices.

For the dedicated Anthropic adapter, omit `n` or set it to `1`. The adapter converts `functions` to `tools` and `function_call` to `tool_choice`. It converts a single declared `tool_use` back to a legacy function call. Vertex Gemini 2.0/2.5 and Vertex Claude also accept one choice. Omit `function_call` or set it to `auto`, `none` or a named declared function. Both reject `strict: true` and multiple generated calls. Vertex Claude requires an explicit `functions` declaration and rejects remote images. Use the Messages endpoint for ordinary Claude conversations or modern tools. The same limits apply to the Bedrock Converse Chat adapter, which maps buffered and binary-stream responses back to the legacy `Chat` response and SSE shapes. If no eligible route remains, Clever rejects the request before generation.

Run `python3 scripts/smoke_llm_legacy_functions.py <jar>` with the OpenAI Python SDK 2.14.0 against a disposable H2 database and a simulated Anthropic upstream.

Run `python3 scripts/smoke_llm_tools.py <jar>` against a disposable PostgreSQL database with the environment under [Console acceptance](#console-acceptance). The fixture enables the complete-call option on two replicas and checks the original indexed stream, two unindexed calls, request counts and token settlement.

### Structured output

For buffered or streaming Chat Completions, pass `response_format={"type":"text"}` for ordinary text (the default) or `response_format={"type":"json_object"}` for JSON mode. When using JSON mode, also instruct the model to return JSON. For Structured Outputs, pass a JSON Schema through the same SDK argument.

```python
reply = client.chat.completions.create(
    model="chat",
    messages=[{"role": "user", "content": "Return the city name for the capital of Japan."}],
    response_format={
        "type": "json_schema",
        "json_schema": {
            "name": "city",
            "strict": True,
            "schema": {
                "type": "object",
                "properties": {"name": {"type": "string"}},
                "required": ["name"],
                "additionalProperties": False,
            },
        },
    },
)
```

The `json_schema` definition requires a name of 1–64 ASCII letters, digits, underscores or hyphens and a schema object. It accepts an optional string `description` and boolean or null `strict`. The UTF-8 serialized format object is limited to 64 KiB within the existing request limit. Unknown format types, unexpected format fields and invalid or oversized definitions return HTTP 400 with `param: "response_format"` before provider dispatch.

OpenAI-compatible targets receive the format and schema unchanged. Choose an upstream model that supports the requested format. The upstream enforces its own schema dialect and generation constraints. For SSE, assemble `delta.content` after successful termination. Check the finish reason and any refusal before parsing the result. [AISIX request parameter handling](https://docs.api7.ai/ai-gateway/endpoints/request-parameters)

For Chat on Vertex Gemini, `json_object` sets `generationConfig.responseMimeType` to `application/json`. The `json_schema` format also sets `generationConfig.responseJsonSchema` to the supplied schema object. Native Vertex Claude targets do not support these Chat formats.

For Bedrock, use `json_schema` with one of the following model IDs or a matching inference profile. Buffered Claude calls use signed Messages `/invoke` and send an object in `output_config.format.schema`. Streaming Claude and the other models use Converse with the name, optional description and serialized schema under `outputConfig.textFormat.structure.jsonSchema`. Plain `json_object` mode is unavailable on this adapter.

- `amazon.nova-pro-v1:0`
- `qwen.qwen3-next-80b-a3b`
- `mistral.mistral-large-3-675b-instruct`
- `anthropic.claude-sonnet-4-5-20250929-v1:0`
- `anthropic.claude-3-5-sonnet-20240620-v1:0`

For the two Claude IDs, Clever sets `additionalProperties` to `false` on object schemas, preserving optional fields and existing `required` lists. The converter walks `properties`, `items`, `anyOf`, `$defs` and `definitions`. Other accepted keywords are `type`, `title`, `description`, `enum`, `const`, `required`, `additionalProperties`, `$ref` and `$schema`. An explicit open object, unsupported keyword or nesting beyond 64 levels makes this target ineligible. A compatible fallback receives the original request.

These translations work for JSON and SSE. Neither translated format sends OpenAI's `strict` flag or validates the generated text against the schema at the gateway. Validate the assembled result in the application. The supported wire formats were checked with loopback providers. Confirm model and region availability in your own account.

JSON-mode and schema requests skip native Anthropic targets, including fallback targets, before quota admission. An authorized Chat alias with only native Anthropic targets returns HTTP 400 with `param: "response_format"`. If the last compatible target returns an upstream rate limit, the request returns 429. Plain text can use either adapter.

Run `python3 scripts/smoke_llm_structured_output.py core/target/clever-core-<version>.jar` with the OpenAI Python SDK and GraalVM JDK 25 to verify both response modes and routing with loopback providers.

### Reasoning models

Choose an OpenAI-compatible Chat target that supports the requested level. Pass `reasoning_effort` as `none`, `minimal`, `low`, `medium`, `high`, `xhigh` or `max`. Clever forwards the value unchanged. Omission or null uses the provider default. Target selection skips native Anthropic adapters for requests with explicit effort or assistant reasoning history. If an authorized alias has no compatible target, it returns HTTP 400 before dispatch. [OpenAI Chat Completions](https://developers.openai.com/api/reference/resources/chat/subresources/completions/methods/create)

```python
reply = client.chat.completions.create(
    model="reasoning-chat",
    messages=[{"role": "user", "content": "Compare the two options."}],
    reasoning_effort="high",
)
message = reply.choices[0].message
reasoning = (message.model_extra or {}).get("reasoning_content")
answer = message.content
```

If the provider returns reasoning text, Clever uses the first nonempty string from `reasoning_content`, `reasoning` or `reasoning_text`. It emits that string in `message.reasoning_content` for JSON or `delta.reasoning_content` for each SSE event. Read answer text and tool arguments from their existing fields. The gateway projects only the text form of reasoning. An output that runs out of tokens can have `finish_reason: "length"` and null answer content. [AISIX provider compatibility](https://docs.api7.ai/ai-gateway/providers/compatibility)

When your provider requires reasoning replay with tools, include the returned string under `reasoning_content` on the corresponding assistant message, along with its original content and any tool calls. Send each tool result using the corresponding `tool_call_id`. [DeepSeek Thinking Mode](https://api-docs.deepseek.com/guides/thinking_mode/)

When supplied and valid, `usage.completion_tokens_details.reasoning_tokens` is returned to the caller. The reported total settles token quotas. [Metered output](#spend-estimates-and-team-budgets) includes reasoning once even when the provider reports it separately. Reasoning-only deltas do not count as first answer content, and reasoning text is excluded from default gateway logs, metrics and usage records.

Run `python3 scripts/smoke_llm_reasoning.py core/target/clever-core-<version>.jar` with the OpenAI Python SDK and GraalVM JDK 25 to verify JSON, SSE, tool replay and routing.

### Streaming chat

Use `stream=True` with the Python SDK and iterate over the response. Each text delta carries the public model alias. The finish chunk precedes `data: [DONE]`. For ordinary OpenAI-compatible Chat, Clever requests usage upstream. To receive the final reported aggregate in a separate chunk before `[DONE]`, pass `stream_options={"include_usage": True}`. A provider may omit usage. See [usage timing and exceptions](llm-stream-usage.md#openai-compatible-chat-streams). A separate [progress setting](llm-stream-usage.md#optional-upstream-progress-counts) can permit the upstream boolean `continuous_usage_stats`. It is off by default.

The gateway validates the first event before sending HTTP 200. Provider errors before that point use the ordinary JSON error response. A malformed event, premature EOF or idle timeout after the first chunk produces an SSE error and ends the stream. Expiration of the overall deadline or a failed downstream write closes the stream. Treat a stream missing `[DONE]` as incomplete.

By default the first-event deadline is 10 seconds and the idle deadline between complete events is 30 seconds. [Target overrides](#configure-routing-and-fallback-targets) can change those waits. `CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS` caps the entire request. Clever may send SSE keepalive comments while waiting. HTTP/1.1 disconnect, HTTP/2 reset and QUIC connection close cancel the provider request. An isolated HTTP/3 STOP_SENDING can leave Netty’s write pending on an otherwise live connection. The overall deadline releases that attempt and records a timeout if the transport has not reported a close. The provider event limit is the smaller of 256 KiB and `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. The relay requests one delivery of up to 64 KiB at a time and waits for the downstream write before reading the next event.

The SDK smoke covers incremental delivery and cancellation over HTTP/1.1. Run `python3 scripts/smoke_llm_stream_transports.py <jar>` with OpenSSL, h2 and aioquic for the HTTP/2 and HTTP/3 socket checks.

### Embeddings

Set an alias to **Embeddings** under **LLM gateway → Model aliases**, or include `"capability":"embeddings"` in the model management request. The migration assigns `chat` to existing aliases. New aliases default to `chat`, and an update that omits `capability` keeps the saved value. Capability changes use the alias version. Each primary and fallback provider model for the alias must support the selected endpoint. A token with an explicit alias grant receives HTTP 403 when the alias capability does not match the endpoint.

Use `POST /v1/embeddings` with the same Clever token and public alias. Set the provider URL to its API prefix. Clever appends `/embeddings` and sends the registered native model ID with the managed provider credential. The response uses the public alias. [AISIX Embeddings](https://docs.api7.ai/ai-gateway/endpoints/embeddings) · [OpenAI Embeddings API](https://developers.openai.com/api/reference/resources/embeddings/methods/create)

```python
reply = client.embeddings.create(
    model="search-embedding",
    input=["first document", "second document"],
    encoding_format="float",
)
vectors = [row.embedding for row in reply.data]
```

| Request field | Supported values |
| --- | --- |
| `model` | Granted alias with the `embeddings` capability |
| `input` | Nonblank text, an array of up to 2,048 nonblank strings, up to 8,192 nonnegative 32-bit token IDs in one array, or up to 2,048 such token arrays |
| `encoding_format` | `float` by default, or `base64` for little-endian float32 values |
| `dimensions` | Optional integer from 1 through 8,192, subject to model support |
| `user` | Optional nonblank string of up to 128 characters |
| `input_type` | Cohere text embeddings only. Use `search_document`, `search_query`, `classification` or `clustering`. The default for Cohere is `search_document`. |
| `embedding_types` | Optional on Foundry Cohere. Supply one value in the array, `["float"]` or `["base64"]`. If `encoding_format` is present, both settings must agree. |

For Google AI Studio, use adapter `google`, the base URL `https://generativelanguage.googleapis.com` and an Embeddings alias with the provider's model ID. Clever sends text input to `/v1beta/openai/embeddings` with the managed Gemini API key. It restores a missing zero index and checks the full vector batch. If Google omits usage, Clever adds a bounded prompt-token estimate to the response when one is available and marks the stored attempt as estimated. [Gemini OpenAI compatibility](https://ai.google.dev/gemini-api/docs/openai#embeddings)

For Azure Foundry Cohere, use adapter `azure-cohere`, the Foundry resource origin (for example `https://my-resource.services.ai.azure.com`), and the deployment name as the alias's upstream model. Clever calls `/providers/cohere/v2/embed` for up to 96 text inputs. Clever requests the selected encoding directly, using `float` by default. A missing or malformed vector, the wrong wire encoding or a non-finite float returns 502. For portable aliases use `encoding_format`. An explicit `embedding_types` narrows fallback to `azure-cohere` targets. Use the Foundry project API key. Deployments that accept Entra tokens also support the existing Azure service-principal credential format. [Cohere on Azure](https://docs.cohere.com/v2/docs/cohere-on-microsoft-azure)

Send one UTF-8 JSON object with `Content-Type: application/json`. The request limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. The provider enforces its model-specific text token limit. Success contains one indexed vector per input in input order, with consistent dimensions and finite numeric components. Clever bounds the full upstream response with `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` and the same request deadline as Chat Completions.

When supplied, provider usage contains nonnegative `prompt_tokens` and matching `total_tokens`; Clever records those counts with zero output tokens. Missing usage follows the existing provisional quota charge. Embeddings use the same caller, model and provider limits and fallback rules as buffered Chat Completions. For embeddings, first content is recorded once the vector response has been validated and serialized.

Run `python3 scripts/smoke_llm_embeddings.py <first-installation> <second-installation>` with two separate unpacked JVM distributions, GraalVM 25 and the OpenAI Python SDK. Set `CLEVER_TEST_POSTGRES_URL`, `CLEVER_TEST_POSTGRES_USER` and `CLEVER_TEST_POSTGRES_PASSWORD` for a fresh disposable PostgreSQL database shared by both processes. The script starts and stops both installations through `bin/clever run` and creates test registrations in that database.

### Rerank

Set an alias's **Capability** to **Rerank** under **LLM gateway → Model aliases**, or set `"capability":"rerank"` in the management API. Use the upstream model ID and grant the alias to the caller's API token with `llm.invoke`. Configure the credential required by the provider. Upgrade all serving replicas before enabling a new adapter. [AISIX Rerank API](https://docs.api7.ai/ai-gateway/endpoints/rerank)

| Provider protocol | Management API adapter | Example base URL | Upstream route |
| --- | --- | --- | --- |
| OpenAI-compatible | `openai` | `https://provider.example/v1` | `POST /v1/rerank` |
| Cohere Rerank | `cohere` | `https://api.cohere.com` | `POST /v2/rerank` |
| Azure Foundry Cohere | `azure-cohere` | `https://my-resource.services.ai.azure.com` | `POST /providers/cohere/v2/rerank` |
| Amazon Bedrock | `bedrock` | `https://bedrock-runtime.us-east-1.amazonaws.com` | `POST /model/{modelId}/invoke` |
| Jina Rerank | `jina` | `https://api.jina.ai` | `POST /v1/rerank` |

Direct Cohere and Jina accept their versioned base URLs and preserve configured reverse proxy prefixes. A rerank alias may combine eligible targets. For Foundry use the deployment name and the project API key or Entra where supported. For Bedrock use `cohere.rerank-v3-5:0` and the Bedrock SigV4 credentials. Clever sets numeric `api_version: 2` on Bedrock InvokeModel and uses the model ID in the URL. [Cohere Rerank](https://docs.cohere.com/reference/rerank) · [Jina Rerank](https://api.jina.ai/scalar)

```sh
curl https://clever.example/v1/rerank \
  -H "Authorization: Bearer $CLEVER_LLM_TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"model":"search-rerank","query":"What stores embeddings?","documents":["Image encoder","Vector database"],"top_n":1}'
```

```json
{"model":"search-rerank","results":[{"index":1,"relevance_score":0.98}],"usage":{"prompt_tokens":14,"total_tokens":14}}
```

Use a nonblank query of up to 4,096 UTF-16 code units and 1–256 nonblank text documents, each of up to 32,768 UTF-16 code units. The request limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. Clever bounds the upstream response with `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` and the shared request deadline. `top_n` is an integer between 1 and the number of documents and defaults to that number. Results contain unique zero-based document indices and finite relevance scores in descending order.

Jina accepts `{"text":"document text"}` alongside plain strings in the same document array. The text in either form has the same length limit. If any document is an object, only Jina targets are eligible. [Jina OpenAPI](https://api.jina.ai/openapi.json)

Use `max_tokens_per_doc` with a Cohere target to set the maximum tokens per document. Direct and Foundry Cohere accept integer `priority` from 0 through 999. For Cohere Rerank v5 or newer on those targets, send `"relevant_spans":{"mode":"enabled","threshold":0.1,"max_spans":3}` to return relevant spans. Threshold and maximum are optional. Each returned `results[].relevant_spans` item has a score and an exclusive-end range expressed in Unicode code points. [Cohere Rerank v2](https://docs.cohere.com/v2/reference/rerank) Use `return_documents: true` with Jina to include each ranked document's original text at `results[].document.text`. Jina requests omit document text from the result by default. Requests with a native option use only targets that support that option and return HTTP 400 if none are eligible. Existing versioned bases such as `https://api.cohere.com/v2` and `https://api.jina.ai/v1` still support the common text request with the OpenAI-compatible adapter.

The usage ledger accepts consistent `usage.prompt_tokens`, `usage.input_tokens` and `usage.total_tokens` counts, or Cohere’s `meta.billed_units.input_tokens` when the response has no top-level token counts. A provider that supplies only `search_units` leaves token usage unknown. The caller sees the public alias, ranked indices, scores and recognized token counts, plus the original document text when requested with Jina.

Clever sends the configured upstream model ID and returns the public alias. Unknown, ungranted and cross-team aliases are denied before dispatch, as are aliases with a different capability. Retries and fallback follow the alias policy, with quota admission and usage recorded per attempt. When valid input-only `usage.prompt_tokens` or `usage.total_tokens` is present, Clever settles token usage with zero generated tokens. Missing or unusable counts retain the usual provisional charge. Lowest-cost reranking estimates only input tokens. Lowest-latency and lowest-load routing use the rerank operation's observations.


Rerank aliases support local input block and redaction rules and Presidio input inspection. Configure them with `PUT /teams/{team}/llm/models/{model}/chat-policy`. Set `cache_ttl_seconds` to `0` and use the `input` direction. Clever checks the query and every document before reserving provider quota, then forwards the redacted text in the original string or text-object shape. The policy version is rechecked before each provider attempt.

### Decision models

Create an alias with capability `decisions` and grant it to the caller. Both caller formats use the same bounded JSON request, model grants, target selection, quota, budget and usage handling as other non-streaming inference operations. Upgrade all replicas before enabling additional providers.

| Adapter | Registration | Provider request |
| --- | --- | --- |
| `openai` | The compatible API prefix and its Decisions model ID | `POST /decisions` under the prefix with bearer authorization |
| `typesafe` | `https://api.typesafe.ai` and the System One model ID | `POST /v1/systemone` with bearer authorization |
| `openrouter` | `https://openrouter.ai/api/v1` and the System One model ID | `POST /api/v1/systemone` with bearer authorization |
| `azure-openai` | The Microsoft Foundry resource origin and deployment name | `POST /providers/microsoft/v1/systemone` with `api-key` or an exchanged Entra bearer token. The OpenAI API version query applies only to OpenAI operations. |

| Caller route | Input and answer format |
| --- | --- |
| `POST /v1/decisions` | Send `model`, text `input` and a `questions` array. Receive an answer for each question in request order. |
| `POST /v1/systemone` | Send `model`, text `state` and a `questions` object keyed by name. Answers use the same question names. |

For example, send this System One request to classify a support ticket. The gateway keeps the original named rubric for a System One target and translates it to ordered questions for an OpenAI Decisions target.

```json
{"model":"triage","state":"Please send the receipt for my order.","questions":{"queue":{"type":"choice","instructions":"Which queue should receive this ticket?","criteria":{"billing":"Receipts and payment records","shipping":"Delivery and tracking"}}}}
```

Send 1–400 questions per request, with 2–255 distinct choices or 2–10 ordered score levels per applicable question. Native Decisions also accepts a text-only message array. Results are checked against their question types and options. Native Decisions refusals remain explicit. The System One projection omits refused questions, so callers should check for the expected answer key before using a result. [OpenAI Decisions API](https://developers.openai.com/api/reference/resources/decisions/methods/create) · [AISIX decision formats](https://docs.api7.ai/ai-gateway/endpoints/decision-models)

On a System One target, Decisions message text is joined with a blank line between parts. Roles do not travel separately. Names must all be present and distinct to become upstream question keys. Otherwise the gateway uses zero-based position keys, then restores the caller's original names and order. Boolean choices retain their types on the return trip. A non-null `safety_identifier` or choices such as `true` and `"true"` in the same question require an `openai` target. Requests with no eligible target return 400 before provider dispatch. The gateway requires a model, usage counts and a matching answer or explicit refusal for each question. It rejects malformed results with 502. System One forwards the two token counts. Decisions includes their total.

### Speech

Set **Capability → Text to Speech** on a model alias for an OpenAI-compatible provider that serves bearer-authenticated `POST /audio/speech` under its API prefix. Upgrade all serving replicas before enabling the capability. Use `"capability":"speech"` in the management API and grant the alias to a caller token with `llm.invoke`. Configure each fallback with a model that accepts the same voice, format and options. [AISIX Speech API](https://docs.api7.ai/ai-gateway/endpoints/audio#send-a-speech-request) · [OpenAI Speech API](https://developers.openai.com/api/reference/resources/audio/subresources/speech/methods/create)

```python
with client.audio.speech.with_streaming_response.create(
    model="speaker", voice="alloy", input="Welcome.", response_format="wav"
) as response:
    response.stream_to_file("welcome.wav")
```

Send one UTF-8 JSON object with `Content-Type: application/json`. Use a nonblank `input` of at most 4,096 UTF-16 code units and one built-in voice such as `alloy`, `coral` or `marin`. Optional fields are `instructions` (at most 4,096 UTF-16 code units), `speed` (0.25–4) and `stream_format: "audio"`. Custom voice IDs, provider-specific extensions and Speech over SSE are outside this contract.

The response sends the original audio bytes incrementally with the media type for the requested format. Supported values are `mp3` (default, `audio/mpeg`), `opus` (`audio/ogg`), `aac` (`audio/aac`), `flac` (`audio/flac`), `wav` (`audio/wav`) and `pcm` (`audio/pcm`). The request uses the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. The body is limited by `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`, the shared upstream request deadline and the gateway's first-content and idle timeouts. A disconnect cancels upstream work. Once delivery starts, an upstream failure ends the download and the gateway does not replay it.

Clever records quota admission and usage per provider attempt and attributes it to the caller and alias. A raw audio response provides no authoritative token counts, so its usage remains unavailable and follows the provisional quota charge. Lowest-cost routing uses the configured provider order for Speech. Latency and in-flight load use Speech observations.

### Audio transcription and translation

Use an OpenAI-compatible alias with the Audio Transcription or Audio Translation capability. Both routes send a bounded multipart upload and return buffered results by default. For transcription, set `stream=true` with `json` or `diarized_json` to receive incremental SSE events. [Audio upload API](llm-audio-upload.md)

### Image Generation

Set **Capability → Image Generation** on a model alias using an OpenAI-compatible provider that serves bearer-authenticated `POST /images/generations` under its API prefix. Upgrade all serving replicas before enabling the capability. Use `"capability":"image_generation"` in the management API and grant the alias to a caller token with `llm.invoke`. Each fallback model must accept the same options. [AISIX Image Generation](https://docs.api7.ai/ai-gateway/endpoints/image-generation) · [OpenAI Image Generation](https://developers.openai.com/api/reference/resources/images/methods/generate)

```python
from base64 import b64decode
from pathlib import Path

reply = client.images.generate(model="illustrator", prompt="A blue bicycle", output_format="png")
Path("bicycle.png").write_bytes(b64decode(reply.data[0].b64_json, validate=True))
```

Send a single UTF-8 JSON object with `Content-Type: application/json` and a nonblank `prompt` of at most 32,000 UTF-16 code units. The request limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. Omit `n` or set it to 1. The optional `size` is `auto`, `1024x1024`, `1536x1024` or `1024x1536`. Choose `auto`, `low`, `medium`, `high`, `xhigh` or `max` for `quality` and `auto`, `opaque` or `transparent` for `background`, subject to the upstream model's capabilities. The `output_format` is `png` by default and also supports `jpeg` and `webp`. JPEG and WebP accept integer `output_compression` from 0 to 100. Transparent backgrounds require PNG or WebP.

The gateway returns one buffered image as `data[0].b64_json`. `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` limits the complete response, including base64 overhead, and the shared upstream deadline applies. Omit `stream` or set it to false. Partial images, URL output, legacy `response_format`, GIF, SVG and multipart edits are outside this route.

Clever records each admitted attempt and settles token quotas with valid upstream usage. Missing token counts remain unavailable and retain the provisional token charge. Configured team budgets still require pricing and reserve the configured hold per attempt. Image charges remain uncertain because gateway rates do not distinguish image and text token prices. Lowest-cost routing uses the configured provider order. [OpenAI Pricing](https://developers.openai.com/api/docs/pricing)

### Image Editing

Use an OpenAI-compatible alias with the Image Editing capability. The multipart API accepts ordered source images and an optional PNG mask, and returns a single buffered base64 image. [Image Editing API](llm-image-editing.md)

### Legacy text completions

Set **Capability → Text Completions** on an alias backed by an OpenAI-compatible provider that implements the legacy endpoint. Upgrade all serving replicas before enabling the capability. In the management API, set `"capability":"completions"`. Grant the alias to the caller token. Clever appends `/completions` to the configured provider API prefix, sends the registered upstream model ID with the managed credential, and returns the public alias in success responses. [AISIX Text Completions](https://docs.api7.ai/ai-gateway/endpoints/text-completions) · [OpenAI Completions API](https://developers.openai.com/api/reference/resources/completions/methods/create)

```python
reply = client.completions.create(model="text", prompt="Write a sentence about gateways.", max_tokens=40)
print(reply.choices[0].text)
```

`POST /v1/completions` accepts a single string prompt or a flat array of 1–8192 nonnegative 32-bit token IDs. `n` accepts 1–4 and defaults to one. The optional generation fields are `max_tokens`, `temperature`, `top_p`, `frequency_penalty`, `presence_penalty`, `stop`, `echo`, `suffix`, `seed`, and `user`. `stop` takes one nonempty string or an array of up to four. The request limit is the smaller of 1 MiB and `CLEVER_MAX_REQUEST_BYTES`. Batched prompts, `best_of` and log-probability requests are outside this subset. An alias grant must match the endpoint capability. Provider selection supports the OpenAI-compatible adapter.

Buffered results use object `text_completion` and return choices in index order. Set `stream=True` for an SSE sequence of `text_completion` chunks. Each choice has a stable zero-based index and its own finish reason. A successful stream ends with `[DONE]` after all choices finish. Use `stream_options={"include_usage": True}` to request provider usage in the stream. Clever records reported usage and applies its ordinary quota rules when the provider omits usage. It validates the first chunk before sending HTTP 200. Later provider errors produce an SSE error without `[DONE]` or replay on another target.

Run `python3 scripts/smoke_llm_completions.py core/target/clever-core-<version>.jar` with GraalVM JDK 25 and the OpenAI Python SDK.

### Responses API

For stateless native calls, set **Capability → Responses API** on an alias whose provider and fallback models support the OpenAI-compatible `/responses` endpoint. In the management API use `"capability":"responses"`. Use that alias with a Clever caller token that has its model grant. The adapter appends `/responses` to the provider URL and uses the managed key and native model ID. Responses delivered to the caller use the public alias. [AISIX provider compatibility](https://docs.api7.ai/ai-gateway/providers/compatibility) · [OpenAI Responses API](https://developers.openai.com/api/reference/resources/responses/methods/create)

```python
response = client.responses.create(model="respond", input="Summarize this request.")
print(response.id, response.model, response.output_text)

with client.responses.stream(model="respond", input="Summarize this request.") as stream:
    for event in stream:
        if event.type == "response.output_text.delta":
            print(event.delta, end="")
    final_response = stream.get_final_response()
```

Requests accept one UTF-8 JSON object with `model` and `input`. Input is a string or up to 128 items. Message items accept system, developer, user and assistant roles, with strings or `input_text` parts. Replayed assistant messages can include `output_text` or `refusal` parts. Replay a `function_call` and a later `function_call_output` with the same `call_id` to continue a turn. Each function result is a string. Preserve the tool's argument string and validate it in the application before executing the function.

The function tool definition is flat (`type: "function"`, `name`, optional `description`, `parameters` and `strict`). `tool_choice` supports `auto`, `none`, `required` and a named function. `parallel_tool_calls:false` permits a single call. The gateway accepts `instructions`, `temperature`, `top_p`, `max_output_tokens` and `stream`. Stateless native attempts send `store:false` to the provider. Server-side conversation references, `store:true`, `background:true` and built-in tools are outside the stateless native request shape.

In stateless native mode, response IDs and output item IDs are opaque provider identifiers. Subsequent calls carry the needed input history. JSON responses contain assistant text/refusal, function-call and supported reasoning items. SSE starts with `response.created`, supplies item and content lifecycle events with strictly increasing sequence numbers, and ends with `response.completed`, `response.incomplete`, or a sanitized `response.failed`. The same response and item IDs are used throughout the stream. A valid terminal event ends the relay. An interrupted stream emits a sanitized `error` event if the connection remains writable. The event limit is the smaller of 256 KiB and `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. Each call can carry up to 128 Ki characters of arguments, with up to 1 Mi characters across one stream.

For MiniMax M3.1 Flash, configure an **OpenAI-compatible** provider with base URL `https://api.minimax.io/v1` and a stateless **Responses API** alias. Native requests accept an explicit `reasoning.effort` other than the function-only Codex profile's `none` hint. MiniMax applies its model-specific effort rules, and M3.1 Flash reasons by default. A `reasoning` output item contains `reasoning_text` content and a `summary` array, with up to 128 Ki UTF-16 code units per item. Streaming accumulates up to 1 Mi code units of reasoning deltas. Streaming emits the documented `response.reasoning_text.delta` and `response.reasoning_text.done` events on the reasoning item's content part. Replay completed reasoning items in client-managed history alongside their tool calls and results when the provider needs them for the next turn. A token-limited response can be `incomplete` with only a reasoning item. Reasoning text stays in its own item. First-content latency uses assistant or tool output. Provider-reported `output_tokens_details.reasoning_tokens` remains available in the response as a breakdown of the output token count. [MiniMax Responses contract](https://platform.minimax.io/docs/api-reference/responses-create) · [MiniMax streaming example](https://platform.minimax.io/docs/api-reference/responses-create.md)

The endpoint uses the same alias authorization, deadline, target selection, and caller/model/provider quotas as the other inference routes. Failover is restricted to eligible pre-commit attempts, including an explicit upstream 429. Once the SSE response is committed, an interruption ends that stream. Provider token counts, including cached input when supplied, feed the existing durable usage reports. Closing the downstream response cancels the upstream body.

Run `python3 scripts/smoke_llm_responses.py <first-installation> <second-installation>` with GraalVM 25, the OpenAI Python SDK and a disposable shared PostgreSQL database configured with `CLEVER_TEST_POSTGRES_URL`, `CLEVER_TEST_POSTGRES_USER` and `CLEVER_TEST_POSTGRES_PASSWORD`. The script starts both JVM installations with `bin/clever run` and stops them at exit.

#### Stateful native Responses

Select **Stateful Responses API** in the model alias editor, or set `"capability":"responses_state"` through the versioned management API. Use an OpenAI-compatible upstream that supports storing Responses and accepting `previous_response_id`. Upgrade all serving replicas before selecting the new capability.

```python
first = client.responses.create(model="conversation", input="My preferred language is Chinese.")
next_turn = client.responses.create(
    model="conversation",
    previous_response_id=first.id,
    input="Please greet me in my preferred language.",
)
```

The alias sends `store:true` by default so the upstream can hold the response. Pass `store:false` to make an individual turn without issuing a continuation ID. The same caller and alias can use a prior ID with either storage setting. For a pending function call, send a `function_call_output` with the provider's existing `call_id`. The upstream retains the prior turn, and the client can supply new input or instructions. The gateway supports these operations through `POST /v1/responses`.

For stored responses, Clever returns a gateway-generated response ID in JSON and throughout the SSE lifecycle. It authenticates that ID against the calling token, team and alias, and routes the continuation to the provider registration and deployment that produced it. Changing target priority or weights preserves that binding. A disabled, replaced or changed provider registration invalidates previous IDs. Unknown, expired and mismatched IDs return `404 previous_response_not_found` after caller and alias authorization. An HTTP 404 or 410 from the original provider on a continuation returns the same error. An unavailable original target can reject the continuation without dispatch to an alternate target, and Clever makes one upstream attempt per continuation.

Replicas use the same `CLEVER_ENCRYPTION_KEY` and matching rotation keyrings. `CLEVER_LLM_RESPONSE_AFFINITY_TTL_SECONDS` controls the lifetime of newly issued IDs. It defaults to 86,400 seconds and accepts 1–2,592,000. The provider independently controls its own retention. JSON and SSE requests keep the existing per-attempt authorization, quota and accounting checks. An initial stored request can retry after a confirmed connection-stage failure or explicit upstream 429 when permitted by policy.

#### Responses through a Chat adapter

Set the model alias capability to **Responses API via Chat adapter** (`responses_bridge`) when the upstream is connected through a supported Chat adapter. Select **Responses API** (`responses`) for an OpenAI-compatible or Azure OpenAI upstream that serves native Responses. Both modes use `POST /v1/responses` and the same caller grant. An owned alias can switch modes with its current version. Its primary and fallback targets must support the selected mode. Upgrade every serving replica before enabling the new capability.

| Provider adapter | `responses` | `responses_state` | `responses_bridge` |
| --- | --- | --- | --- |
| OpenAI-compatible | `POST /responses` | `POST /responses` with provider storage | `POST /chat/completions` |
| Anthropic | Unavailable | Unavailable | `POST /messages` via the existing Chat adapter |
| Azure OpenAI | `POST /openai/v1/responses` | Unavailable | Azure Chat deployment |
| Bedrock | Unavailable | Unavailable | Bedrock Converse, using the selected model's supported request shape |
| Vertex Gemini | Unavailable | Unavailable | Vertex GenerateContent, using the selected model's supported request shape |

| Responses field or result | Bridge behavior |
| --- | --- |
| `input`, `instructions` | Text and typed text parts become Chat messages. Instructions precede history. Replayed refusal text becomes assistant text. |
| Function call and result history | Each group of calls must be followed by its matching results before the next conversational turn. System or developer reminders interleaved with results follow the complete result group. `call_id` correlates each result to its call. |
| `tools`, `tool_choice`, `parallel_tool_calls`, `additional_tools` | Alongside ordinary functions, stateless bridge aliases support Codex Lite namespaces, custom tools and client-side `tool_search`. Tools with deferred loading become callable after an authorized search result loads their definitions. Anthropic retains its adapter restrictions on tool arguments and instruction placement. |
| `max_output_tokens`, `temperature`, `top_p`, `stream` | Map to the Chat output limit, sampling controls and streaming flag. The Anthropic adapter applies its own temperature range. |
| JSON and SSE results | Serve text, refusal, function, custom and client tool-search items with the public alias, gateway-generated response/item IDs and the original provider call IDs. Normalize provider usage including cached input when reported. A length limit or content filter yields `incomplete`. |
| Other features | The stateless request validator rejects stored continuation, background mode and hosted tools. Explicit native reasoning effort and reasoning history require a native Responses alias. |

The stream emits Responses events as Chat chunks arrive. It completes only after a valid upstream finish and terminator. If the upstream fails after SSE is committed, Clever sends a Responses error event when the downstream connection is still writable. Authorization, attempt routing, quotas, budgets and usage settlement follow the same path as native Responses.

Select **Responses API with automatic provider routing** (`responses_auto`) to combine native and translated targets in a stateless alias. By default, ordinary requests use native Responses on OpenAI-compatible targets and bridge through Chat on Anthropic, Azure OpenAI, Bedrock and Vertex. To use native Azure Responses, set the Azure target's surface to `native`. A request requiring native reasoning history or effort can use a native target, while an incompatible translated target is removed before dispatch. Retries select the protocol for the target actually attempted. User messages may include `input_image` with a Base64 JPEG, PNG, WebP or GIF data URL, within the ordinary request size limit. Native Responses receives the image part. The Chat bridge converts it to an image block before applying the target adapter's media support. Image-bearing Responses skip Headroom. [AISIX Responses routing](https://docs.api7.ai/ai-gateway/endpoints/responses-api#provider-behavior)

For a stateless OpenAI target at `https://api.openai.com/v1`, `responses_auto` and `responses` can preserve validated Codex Lite `additional_tools` items for text requests using functions, namespaces and custom tools. Native tool calls are checked against the caller's declarations and the stream's item and call IDs. Explicit bridge aliases use the Chat bridge. Third-party native aliases require ordinary Responses requests. Native Lite skips Headroom. [AISIX Lite tools](https://docs.api7.ai/ai-gateway/endpoints/responses-api#lite-mode-tool-requests)

For [client-executed tool search](https://developers.openai.com/api/docs/guides/tools-tool-search#client-executed-tool-search), declare `tool_search` with `execution: "client"` on a supported model. Run the search in the client. On the next stateless request include the original `tool_search_call` and one `tool_search_output` with the same `call_id`. Official OpenAI targets can preserve this native exchange, including matched deferred tools. A new native tool call must use fresh item and call IDs. Use a bridge alias when the client returns declarations still marked deferred. See the [Responses contract matrix](llm-responses-contract.md) for selection rules, fallback, signed URL restrictions and provider verification limits.

In an automatic Responses alias, open **Routing policy** to choose the Responses surface for the primary provider and each fallback. The versioned fallback policy accepts `primary_responses_surface` and `targets[].responses_surface`. `auto` selects by adapter and request, `native` uses the supported upstream Responses API, and `bridge` translates the request through Chat Completions. Use `bridge` for an OpenAI-compatible target that serves Chat Completions. Omit a field to preserve its current value or set it to `auto` to clear the override. The explicit Responses and stored Responses aliases keep their existing contracts.

A native target is eligible when the adapter implements the Responses wire and the request fits that wire. Bridge-only tools require an eligible bridge target. The selected surface is checked on each attempt against the current model routing version. The Chat bridge retains its existing tool validation and Headroom continuation limits.

Use `primary_effort_mapping` and `targets[].effort_mapping` in the versioned fallback policy to rewrite reasoning effort. A present effort takes its exact entry first, then the `"*"` entry. The `""` entry applies to requests with omitted, null or empty effort. A null value removes a matching effort so the provider chooses its own default, for example `{"":"medium","high":null,"*":"low"}`. An unmatched effort keeps its existing behavior. Omit a map on update to keep it, or send `{}` to clear it. Each retry applies its selected target's map once to the caller's original effort.

Anthropic Messages and Count Tokens use `output_config.effort`. A request that explicitly disables thinking cannot gain an effort tier. Defaults for earlier Claude models, including Haiku 4.5 and Sonnet 4.5, use a compatible thinking budget bounded by the caller's existing maximum. If the caller set a thinking mode or the maximum leaves no room for a thinking budget, the gateway keeps that request unchanged.

OpenAI-compatible Chat and native Responses apply their normalized effort field. Native Anthropic Messages and CountTokens retain the existing beta, model and thinking requirements. OpenAI and Azure OpenAI Chat bridges accept a Responses effort when the selected target has an exact mapping for it. Requests containing Responses reasoning history still require the native Responses wire. [AISIX effort mapping](https://docs.api7.ai/ai-gateway/models/reasoning-effort-mapping)



Chat adapters that report `reasoning_content` return it as a bounded `reasoning` item, with matching SSE events. Any provider-reported reasoning token count remains a breakdown of output tokens.

Run `python3 scripts/smoke_llm_responses_bridge.py --jar <shaded-jar>` to verify both adapters through two JVMs and the console. Use the same disposable PostgreSQL variables as the native probe. The script also uses Node.js with Playwright and Chromium. Set `CLEVER_PLAYWRIGHT_MODULE` or `CLEVER_CHROMIUM_EXECUTABLE` if using an existing installation.

#### Remote images

Set `CLEVER_LLM_RESPONSES_REMOTE_IMAGE_HOSTS` on each gateway replica to opt in to fetching remote `input_image` URLs. The setting is empty by default and accepts a comma-separated list of exact DNS hostnames. Image URLs must use HTTPS on port 443, with public DNS addresses and no credentials, query or fragment. Clever downloads images directly without forwarding caller headers or following redirects. It uses the selected validated address with the original hostname for TLS and converts the result to an inline image before sending the model request.

Native Responses and Chat targets on OpenAI-compatible and Azure OpenAI providers support this path. Access to the selected alias and its quota must allow the attempt before Clever downloads an image. A request can contain up to four remote PNG, JPEG, WebP or GIF images. Each download is limited to 512 KiB. Downloads share a three-second deadline bounded by the request deadline, and the encoded payload still has to fit the normal request limit. Remote images skip Headroom.

#### Remote PDFs and audio

Set `CLEVER_LLM_RESPONSES_REMOTE_FILE_HOSTS` to enable downloads from exact public HTTPS hostnames. This allowlist is separate from remote images and empty by default. Send `{"type":"input_file","file_id":"https://media.example/report.pdf","filename":"report.pdf"}` on an OpenAI-compatible native or Chat target with a supported PDF model. Clever verifies the PDF's media type and signature, then sends the bytes inline. A bridge or automatic alias targeting a supported Vertex Gemini model can also send the PDF as `inlineData`. The Anthropic Messages bridge accepts inline and allowlisted remote PDFs for Claude models as Base64 document blocks. Using a team-owned Files handle in `file_id` requires the corresponding Files and provider grants. Remote images and files share the per-request download count and deadline.

An automatic or bridge Responses alias targeting a supported Gemini 2.5 or 3 model on Vertex AI can also use an `input_file` whose `file_id` is a public HTTPS URL ending in `.wav` or `.mp3`. Clever uses the remote file allowlist, verifies the audio type and signature, and sends `inlineData` to Vertex AI. A Vertex Gemini request using remote audio can also include text and PDFs. Use `input_audio` for inline Base64 audio. [Vertex AI audio input](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/capabilities/audio-understanding)

#### Inline audio and PDFs

User messages can include an `input_audio` part containing `input_audio: {"data":"<Base64>","format":"wav"}`. The format can also be `mp3`. Use a bridge or automatic alias backed by a documented Chat audio model ID, such as `gpt-audio-1.5` or `gpt-audio-mini`. Azure OpenAI audio targets use `?api-version=v1` on the resource URL and a deployment named for a supported audio model. Audio inputs can accompany text and produce a text response. [OpenAI Chat audio](https://developers.openai.com/api/docs/guides/audio-chat-completions) · [Azure Chat audio](https://learn.microsoft.com/en-us/azure/foundry/openai/audio-completions-quickstart)

For a PDF, send `{"type":"input_file","filename":"report.pdf","file_data":"data:application/pdf;base64,<Base64>"}`. Use an OpenAI-compatible native or Chat target with a recognized vision model ID, such as `gpt-4o` or `gpt-5`. The optional filename is a PDF name without a directory. Native Responses preserves the optional PDF `detail` value (`auto`, `low` or `high`). The Chat bridge accepts files with no explicit `detail` and sends a Chat `file` content part. [OpenAI file inputs](https://developers.openai.com/api/docs/guides/file-inputs)

Clever validates Base64 before dispatch, applies the configured request size limit and accepts up to 16 audio and PDF parts combined. Only compatible targets participate in routing. Media requests skip Headroom.

To use an uploaded PDF, pass its Clever Files ID in `{"type":"input_file","file_id":"<Clever Files ID>"}`. Upload the file with a `.pdf` filename and purpose `user_data` or `assistants`. A referenced PDF must be under 50 MB and the combined size of referenced and inline PDFs must be at most 50 MB. The caller needs current grants for both the Files alias and the Responses alias in the same team. Clever sends the upstream file ID only to the provider registration, version and primary account that accepted the upload. The gateway verifies file visibility again before every send. File URLs and raw provider IDs are outside the supported input contract. [OpenAI file IDs](https://developers.openai.com/api/docs/guides/file-inputs)

### Azure OpenAI provider

In **Platform catalog → Providers**, choose **Azure OpenAI** (`adapter: "azure-openai"`). Set `base_url` to the Azure resource origin, for example `https://example.openai.azure.com`. Set the model alias's `provider_model` to its Azure deployment name. Use letters, digits, periods, underscores and hyphens, starting with a letter or digit. Select the alias capability for the deployment and grant the alias to the team as usual.

| Resource URL option | Azure inference path |
| --- | --- |
| Omit the query | Deployment path. The default is `2024-10-21` for Chat, Embeddings, Transcription and Translation, and `2025-04-01-preview` for Image Generation, Image Editing and Speech. Realtime has its own default. |
| Add `?api-version=2025-01-01-preview` or a supported dated version | Deployment path with that version in its query. |
| Add `?api-version=v1` | `/openai/v1/{operation}` with the deployment name in the request's `model`. |

Supported Azure inference includes Chat Completions and stateless Responses (JSON and SSE), Embeddings, image generation and editing, speech synthesis, audio transcription and translation, and Realtime. Dated Azure image requests use the deployment from the URL. For audio uploads, Clever rewrites only the multipart model field and preserves the media and other fields. A Chat alias also supports translated Anthropic Messages requests using the existing Chat translation. Use a deployment that supports the operation and its chosen API version. Responses bridge aliases can use an Azure Chat deployment. [AISIX Azure OpenAI](https://docs.api7.ai/ai-gateway/providers/azure-openai) · [Microsoft Azure OpenAI v1 API](https://learn.microsoft.com/en-us/azure/foundry/openai/api-version-lifecycle)

For native Azure Responses, select `responses` or set `native` on an Azure target of a `responses_auto` alias. Clever always posts to `/openai/v1/responses`, puts the deployment name in `model` and omits the API version query, including on a resource configured for dated Chat requests. Use a deployment that supports native Responses. The stateless contract covers text, declared function tools and image input. Native Azure targets exclude stored continuation, the OpenAI-specific Lite tool route, PDF and audio input. Explicit `responses_bridge` and the default Azure `auto` surface keep the Chat deployment route.

Azure may start SSE with a prompt-filter annotation and empty choices. The adapter consumes filter metadata without answer content and preserves a terminal `content_filter` reason. Dated versions before September 2024 and image-input streams omit the upstream usage request for Azure compatibility. [Microsoft Azure streaming](https://learn.microsoft.com/en-us/azure/foundry/openai/concepts/content-streaming)

Set `secret` to the Azure resource API key, or paste a single-line JSON string for a public-cloud Microsoft Entra service principal.

```json
{"tenant_id":"<tenant UUID>","client_id":"<application UUID>","client_secret":"<secret value>"}
```

For an API key, Clever sends the stored credential as `api-key`. For Entra, Clever exchanges the credential at `login.microsoftonline.com` and sends the resulting bearer to Azure. It acquires a fresh token per Entra attempt within the same request deadline, then rechecks the caller grant and registration before dispatch. Native Responses uses the Cognitive Services scope (`https://cognitiveservices.azure.com/.default`) for every resource URL. Chat uses the same scope for dated requests and the Azure AI scope for v1. The public model alias, team grants, quotas and usage stay on the existing gateway path. [Microsoft Entra client credentials flow](https://learn.microsoft.com/en-us/entra/identity-platform/v2-oauth2-client-creds-grant-flow)

Run `python3 scripts/smoke_llm_azure.py core/target/clever-core-<version>.jar` with the OpenAI Python SDK and GraalVM JDK 25 for the inference, fallback and key lifecycle checks. `AzureOpenAiTest` verifies the Entra exchange with a loopback authority.


### AWS Bedrock provider

Select **AWS Bedrock** (`bedrock`). Use the HTTPS Runtime origin for the signing region, such as `https://bedrock-runtime.us-east-1.amazonaws.com`. Provide an encrypted provider credential in the usual `secret` string. Enter a JSON object with `region`, `access_key_id`, `secret_access_key`, and `session_token` when using temporary credentials. The signing region and Runtime origin must match. Use an IAM identity scoped to the models and operations required by the alias.

For **Chat Completions**, use the native Bedrock model ID or inference profile ID supported by Converse. The gateway translates buffered responses and AWS event-stream messages, including function calls and usage where supported. Supported inputs include text and inline JPEG, PNG, GIF or WebP. Choose only Converse-capable models for the primary and fallbacks.

For **Anthropic Messages**, use a supported Claude model on a Chat alias. JSON and SSE use Bedrock Runtime native inference, with Claude thinking, tool calls, and tool results preserved. The token count endpoint uses Bedrock Runtime CountTokens. If a supported commercial-region Runtime returns 400 or 404, Clever revalidates the grant, credential and the derived official endpoint, then tries the Bedrock Mantle Anthropic count route once. The same count request retains one quota admission and one usage record. China and GovCloud regions use Runtime only. Use an IAM identity with the corresponding inference and CountTokens permissions. [Bedrock Claude Messages](https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-anthropic-claude-messages.html) · [Bedrock CountTokens](https://docs.aws.amazon.com/bedrock/latest/userguide/count-tokens.html)

For **Embeddings**, use `amazon.titan-embed-text-v1`, `amazon.titan-embed-text-v2:0`, `cohere.embed-english-v3`, or `cohere.embed-multilingual-v3`. Titan accepts a string or 1–9 nonblank texts of up to 50,000 Unicode code points each. G1 uses 1,536 dimensions. V2 defaults to 1,024 and accepts 256, 512 or 1,024. Choose float or Base64 output. Cohere Embed v3 and `cohere.embed-v4:0` accept up to 96 text inputs. Embed v3 uses fixed dimensions. Embed v4 defaults to 1,536 dimensions and also supports 256, 512 and 1,024. Both default to `search_document` without truncation and support float and Base64 results. [Amazon Bedrock Converse](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Converse.html) · [Titan embeddings](https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-titan-embed-text.html) · [Cohere Embed v3](https://docs.aws.amazon.com/bedrock/latest/userguide/model-parameters-embed-v3.html)

For a Titan batch, Clever sends one signed request per text in input order, including duplicates. Each invocation consumes an attempt and receives its own authorization, quota and spend checks. The nine-attempt limit includes retries and earlier targets. A target needs room for the entire batch. Successful batches return ordered indices and summed token counts under one request ID.

A retry or fallback can resend the batch only before the first successful item. After that, a denied, malformed or failed item stops the request. No partial vectors are returned. Completed calls remain billable even when the combined response exceeds `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. Check the attempt records before retrying a failed batch.

### Google Vertex AI provider

Select **Google Vertex AI** (`vertex`). Set the base URL to `https://us-central1-aiplatform.googleapis.com/v1/projects/example-project/locations/us-central1` for a regional endpoint, or `https://aiplatform.googleapis.com/v1/projects/example-project/locations/global` for a global endpoint. Keep the project and location in the URL and set the upstream model ID to the bare Google publisher model name.

In the encrypted `secret` string, provide a service-account JSON key with `client_email` and a PKCS#8 RSA `private_key`. The standard `private_key_id` is optional. The gateway exchanges a signed assertion at `https://oauth2.googleapis.com/token`, refreshes short-lived access tokens, and rechecks the current authorization and provider configuration before inference.

| Capability | Supported upstream models and options |
| --- | --- |
| Chat Completions | Text Chat and SSE for selected Gemini Flash and Pro models. Current Gemini 3.x text coverage includes 3.1 Flash-Lite, 3.5 Flash and Flash-Lite, and 3.8 Flash. These aliases accept text-only calls. The native function-call contract is verified against Gemini 2.0 and 2.5 family fixtures. Check the provider lifecycle for availability of those model versions. |
| Anthropic Messages | Native Claude Messages JSON and SSE via `rawPredict` and `streamRawPredict`. Select a Claude Model Garden deployment on a Chat alias. Supported requests preserve Claude thinking, tool use and tool results. Remote media sources are unsupported. |
| Messages token counting | Uses the Vertex Claude Count Tokens route for eligible Claude targets. |
| Embeddings | `text-embedding-005` and `text-multilingual-embedding-002` take up to five text inputs. `gemini-embedding-001` takes one text input. The gateway requests untruncated input and returns float or Base64 vectors. |

The adapters expose the granted gateway alias to callers and use the ordinary inference limits, usage reports, and retry policy. Native streams retain the selected provider after the response starts. Choose an available model and location from the provider’s model lifecycle. [Vertex inference API](https://cloud.google.com/vertex-ai/generative-ai/docs/model-reference/inference) · [Vertex model lifecycle](https://docs.cloud.google.com/gemini-enterprise-agent-platform/models/model-versions) · [Google service-account OAuth](https://developers.google.com/identity/protocols/oauth2/service-account)

### Anthropic Messages provider

Choose **Provider protocol → Anthropic Messages** when creating a provider. Use `https://api.anthropic.com/v1` (or a permitted Messages-compatible API prefix), `"adapter":"anthropic"`, and the Anthropic API key as `secret`. The adapter appends `/messages` and sends the managed key through `x-api-key` with `anthropic-version: 2023-06-01`. An existing provider retains its adapter during rotation. Create a separate provider registration to use a different protocol. [Anthropic Messages API](https://platform.claude.com/docs/en/api/messages) · [AISIX provider compatibility](https://docs.api7.ai/ai-gateway/providers/compatibility)

This adapter supports aliases with `capability: "chat"` on `POST /v1/chat/completions`, in JSON and SSE. Choose a Claude model ID as `provider_model`. Embeddings, Responses and legacy text completions require an eligible adapter. Both primary and fallback selections check capability. A Chat alias can use an Anthropic primary and an OpenAI-compatible fallback under the existing retry rules.

| OpenAI Chat input | Anthropic Messages conversion |
| --- | --- |
| Leading `system` and `developer` messages | Ordered `system` text blocks |
| User and assistant turns | Native text blocks, plus supported user image URL and Base64 parts |
| Function definitions and selection | `tools.input_schema`, `tool_choice` and parallel control |
| Assistant calls and tool results | Native `tool_use` with object arguments, followed by `tool_result` with the correlated ID |
| `max_tokens` or `max_completion_tokens` | `max_tokens`, defaulting to 1,024 |
| `stop`, `temperature`, `top_p` | Stop sequences and sampling options. Anthropic temperature is limited to 0–1. Nonzero penalties are rejected. |

The adapter returns the public alias and projects text, tool calls, finish reasons and use of cached input into OpenAI Chat output. Anthropic prompt tokens include ordinary input, cache creation and cache reads. Cached tokens record the cache-read subset. SSE relays native text and input JSON fragments in order, sends usage when requested, and completes with `[DONE]` after Anthropic's `message_stop`. If the stream has started, cancellation or a malformed event ends that stream.

LLM upstream I/O uses the lifecycle-owned Apache HttpClient 5 async NIO transport. It shares the MCP Apache connection-pool policies and bounded JSON response consumer. The SSE relay requests bounded byte capacity, retains no transport-owned buffers and cancels its upstream exchange when the client disconnects or the deadline expires.

Run `python3 scripts/smoke_llm_anthropic.py <first-installation> <second-installation>` with GraalVM 25, the OpenAI Python SDK and a disposable shared PostgreSQL database configured through `CLEVER_TEST_POSTGRES_URL`, `CLEVER_TEST_POSTGRES_USER` and `CLEVER_TEST_POSTGRES_PASSWORD`.

For an omitted opening usage report or a provider correction, see [streamed Messages accounting](llm-stream-usage.md#anthropic-messages-upstream). The native and translated routes apply different rules to a lowered output count. Both require a valid terminal delta followed by `message_stop`.

### Anthropic prompt caching

In **LLM gateway → Model aliases**, select a native **Anthropic Messages** provider with a Claude model ID beginning with `claude-`. Turn on **Anthropic prompt caching**, then choose a lifetime of **5 minutes** or **1 hour** and a limit of **one** or **two** automatic breakpoints. The option is off by default. Its defaults when enabled are five minutes and two breakpoints.

The model create or versioned update body accepts `"anthropic_prompt_cache":{"ttl":"5m","max_breakpoints":2}`. An omitted field preserves the stored setting and `null` turns it off. Platform model grants inherit the setting. Clever evaluates each verified attempt and only inserts markers for a native Claude target. Other compatible fallback targets receive their normal payload. Automatic markers apply to inference requests. Token counting keeps the request shape sent by the caller.

With two automatic breakpoints, Clever can mark an eligible last system block and last block of the final conversation message. A one-breakpoint policy prefers the final message. Eligible blocks contain nonblank text. Scalar system or message text becomes one native text block when marked. Caller-supplied markers and their lifetimes take precedence, including a native top-level `cache_control`. The gateway preserves tool and message order and validates the provider's four-breakpoint request limit. Anthropic applies minimum prefix lengths and decides whether a marked prefix is written or read. [Anthropic prompt caching](https://platform.claude.com/docs/en/build-with-claude/prompt-caching) · [AISIX automatic prompt caching](https://docs.api7.ai/ai-gateway/traffic-controls/prompt-caching)

Native Messages retains the provider's `cache_read_input_tokens` and `cache_creation_input_tokens`. The translated Chat and Responses APIs expose reported cache writes as `cache_write_tokens` in their input token details. In the **Usage** report, `tokens.cached` counts reads and `tokens.cache_creation` counts writes when reported. Input and total tokens already include both. Existing spend estimates use the configured base input rate for writes and the configured cached input rate for reads.

### Anthropic Messages clients

Use `POST /v1/messages` with a granted Chat alias backed by Anthropic or a compatible Chat Completions provider. Set a Clever-issued caller Token as `x-api-key` or `Authorization: Bearer …`. Send one of those headers. The stable `anthropic-version: 2023-06-01` header is optional. Clever uses the registered provider key and the provider’s authentication scheme upstream. Client credentials and other caller headers stay at the gateway.

```python
import os
from anthropic import Anthropic

with Anthropic(base_url="http://localhost:6011", api_key=os.environ["CLEVER_CALLER_TOKEN"]) as client:
    reply = client.messages.create(
        model="claude-chat",
        max_tokens=128,
        messages=[{"role": "user", "content": "Hello"}],
    )
    print(reply.model, reply.content[0].text)
```

The stable request contract includes text and system instructions in the top-level `system` field or as text-only `system` turns, user image blocks, custom tools with object input schemas, correlated tool results, standard sampling options and explicit ephemeral cache markers. Tool results must lead the user turn immediately following the tool call. For native beta requests, Clever also accepts bounded thinking, output effort and context-edit options and relays validated thinking and signature events. Server tools and unsupported content blocks remain outside the request contract. Use the same JSON request size limit and authorization as Chat Completions.

JSON responses use the native Message envelope and SSE ends with `message_stop`. Both return the public alias as `model`. Errors use the Anthropic envelope without upstream diagnostics. Eligible targets retain their configured order and the shared failover rules. An interruption after streaming starts terminates the stream.

| Registered target | `POST /v1/messages` |
| --- | --- |
| Anthropic with a Chat alias | Native JSON and SSE |
| Vertex AI or Bedrock Runtime Claude with a Chat alias | Native JSON and SSE |
| OpenAI-compatible Chat alias | Translated JSON and SSE for the supported request subset |
| Embeddings, Responses or Text Completions alias | Ineligible |

The OpenAI-compatible target receives `POST /chat/completions` with the configured model, `max_completion_tokens`, system instructions, text and image parts, custom tools and correlated tool history. On the official OpenAI endpoint, translated instruction turns retain their roles. Other endpoints registered with the generic OpenAI adapter receive opening instructions as system text and later instructions as labeled user messages. This also applies to Responses bridged through the generic adapter. It must accept the Chat options in use, including `stream_options.include_usage` for streaming. Explicit cache markers, `top_k`, `metadata.user_id`, more than four stop sequences, image or error-marked tool results, and assistant history with text after a tool call require a native Anthropic target. Clever skips incompatible targets and returns an Anthropic permission error when no eligible target remains.

On translated SSE, text deltas are sent as they arrive. Parallel tool inputs are buffered and validated as JSON objects before Clever emits their tool-use blocks in order. Aggregate buffered tool arguments are limited to the smaller of 128 Ki UTF-16 code units and the configured SSE event byte ceiling. A Chat stream must end with `[DONE]` after a valid finish reason. For a Chat `stop` result, Clever reports `end_turn` when the provider provides no specific stop reason or sequence. Cache reads appear as `cache_read_input_tokens` and are subtracted from the Anthropic response’s `input_tokens`; the usage store retains the provider’s total input and cached subset. The translated stream starts with zero counts and supplies reported counts in the final `message_delta`. If the provider omits usage, required response counts are zero and usage accounting records unknown counts. [OpenAI Chat Completions](https://platform.openai.com/docs/api-reference/chat/create)

Run the [Anthropic adapter smoke](#anthropic-messages-provider) with `--native-sdk` and both Anthropic and OpenAI Python SDKs installed to exercise this endpoint through two installed JVM gateways.

### Anthropic Messages token counting

Use `POST /v1/messages/count_tokens` or `client.messages.count_tokens(model="claude-chat", messages=[{"role": "user", "content": "Hello"}])` to ask the provider for an input Token estimate. It accepts the same Chat alias, caller credential, Anthropic version, bounded beta options and supported message content as Messages. Optional `system`, custom `tools` and `tool_choice` are accepted. Generation options such as `max_tokens` and `stream` are outside this endpoint's contract.

The upstream can be a native Anthropic target or a Vertex AI or Bedrock Runtime Claude target with Count Tokens support. Eligible count targets follow the same ordered failover as Messages. The JSON response contains the provider's nonnegative `input_tokens` estimate.

Count attempts share RPM and concurrency gates with inference at the caller, alias and provider levels. The estimate stays in the response. No inference Tokens are reserved or recorded for count attempts, so TPM and daily Token budgets apply only to inference. [Anthropic Token Count API](https://platform.claude.com/docs/en/api/messages/count_tokens)

### Team usage

`GET /llm/usage` reads platform usage with global `llm.manage`. `GET /teams/{team}/llm/usage` reads team usage with `llm.read` on that team. Combine optional `caller_id` (Clever token ID), `model_id` (stable alias ID) and `provider_id` (actual provider) filters. Each admitted gateway request has a gateway-generated ID. Its provider attempts have separate ordinals and only the first terminal write per attempt is accepted. The aggregate counts distinct requests and all attempts across replicas sharing the database. Attribution uses the platform or team scope, caller ID, alias ID/name and configured provider ID/model at dispatch.

Valid provider JSON or SSE usage remains authoritative, including explicit zero. Cached input is a subset of input. A token sum is null when no matching attempt contributes that field. Successful attempts are counted as `provider_reported`, `estimated` or `unavailable`. Interrupted attempts retain their outcome and count as incomplete. The [attribution report and export](llm-attribution-export.md#interpret-a-batch) include real provider counts received before interruption in reported totals. Interrupted estimates stay in the estimated totals. A row can remain `pending` until its terminal update commits. [Delivery and replay settings](#billing-delivery-and-local-replay) determine what can be recovered.

When valid provider usage is absent, Clever can estimate eligible text and function-tool requests sent to OpenAI-compatible or Azure OpenAI Chat Completions upstreams. This also applies to endpoints routed through one of those Chat upstreams. Clever uses bounded, provider-aware approximations for the input and accepted output, including partial output from interrupted streams. Input containing media, unsupported content and attempts without observable model output retain unknown counts when the provider supplies none. The **Usage** report shows local estimates separately. Its `estimated_tokens` object reports the estimated attempt count and available input, output and total subtotals, including interrupted attempts. The overall `tokens` aggregates include those subtotals. Caller-facing usage fields retain the provider values unless the alias explicitly allows [CCR estimates](#chat-guardrails-and-exact-response-caching). Spend continues to treat absent provider usage as unconfirmed.

The process-local `clever_llm_*` metrics count admitted requests, provider attempts, terminal outcomes and known tokens. Duration starts at dispatch preparation after accounting admission. First content is the first validated function-call delta, nonempty assistant text or refusal (the complete response for buffered JSON). Role-only events, heartbeats and usage frames do not count. Metrics use fixed dimensions. The usage table contains identifiers, timing, outcome and counts, with no message text or credential values.

### Datadog Logs usage export

For a deployment using JDBC usage accounting, set `CLEVER_LLM_DATADOG_SITE` to a supported Datadog site and supply `CLEVER_LLM_DATADOG_API_KEY` from the deployment's secret source. Sites include `datadoghq.com`, `us3.datadoghq.com`, `us5.datadoghq.com`, `datadoghq.eu`, `ap1.datadoghq.com`, `ap2.datadoghq.com` and `ddog-gov.com`. Set `CLEVER_LLM_DATADOG_SERVICE` to change the default service name, `clever`. Export is off when the site is unset.

Each replica sends gzip-compressed JSON arrays to its site's fixed HTTPS endpoint at `/api/v2/logs`. Records include the operation and protocol when available, timing, outcome and provider-reported counts. Estimates and audio durations have separate fields. A configured upstream model is included only when it is a simple label and the registration contains no caller-supplied wildcard capture. The export excludes prompts, responses, tool content, HTTP headers, caller and tenant identities, request IDs and credentials. The Datadog key is used only in the intake authentication header. [Datadog Send logs API](https://docs.datadoghq.com/api/latest/logs/send-logs/)

After an attempt's terminal write commits, the gateway adds it to a local queue of up to 1,024 events. The worker sends up to 64 records at a time. A full queue drops incoming events, and a failed delivery drops that batch. Shutdown gives the worker a short opportunity to drain. The export does not replay historical usage or provide durable delivery. Intake errors do not affect requests or accounting.

### Aliyun SLS usage export

For a deployment using JDBC usage accounting, set `CLEVER_LLM_SLS_REGION`, `CLEVER_LLM_SLS_PROJECT` and `CLEVER_LLM_SLS_LOGSTORE` for an existing Alibaba Cloud project and Logstore. Supply `CLEVER_LLM_SLS_ACCESS_KEY_ID` and `CLEVER_LLM_SLS_ACCESS_KEY_SECRET` from the deployment's secret source. An STS credential also requires `CLEVER_LLM_SLS_SECURITY_TOKEN`. Leave the SLS settings unset to keep export off. [SLS public regional endpoints](https://www.alibabacloud.com/help/en/sls/developer-reference/service-entrance)

The gateway sends signed, gzip-compressed Protobuf LogGroups to the selected region's fixed HTTPS PutLogs endpoint. Log fields include the operation, timing, outcome, provider-reported token counts and a configured model label when it can be verified. Estimates and audio durations have separate fields. The export excludes prompts, responses, tool content, request headers, caller and tenant identities, request IDs and credentials. [SLS PutLogs API](https://www.alibabacloud.com/help/en/sls/developer-reference/api-sls-2020-12-30-putlogs)

The [SLS sender](../core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java) checks a fixed list of public regions and constructs `https://<project>.<region>.log.aliyuncs.com/logstores/<logstore>/shards/lb`. An incomplete configuration prevents startup. [V1 signing](https://www.alibabacloud.com/help/en/sls/developer-reference/request-signatures) covers the compressed body digest, date, path and sorted service headers, including the temporary token when present. The client does not follow redirects. Restart replicas to pick up credential changes.

### Amazon S3 usage export

For JDBC usage accounting, set `CLEVER_LLM_S3_REGION` and `CLEVER_LLM_S3_BUCKET` to an existing general purpose bucket in one of the [sender's supported regions](../core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java). Use a [bucket name](https://docs.aws.amazon.com/AmazonS3/latest/userguide/bucketnamingrules.html) without dots. The sender constructs `https://<bucket>.s3.<region>.amazonaws.com` and never follows redirects. Leave every S3 setting empty to disable export. Partially populated or malformed settings prevent startup.

By default, supply `CLEVER_LLM_S3_ACCESS_KEY_ID` and `CLEVER_LLM_S3_SECRET_ACCESS_KEY` from your deployment's secret source. Include `CLEVER_LLM_S3_SESSION_TOKEN` for temporary credentials. Restrict [PutObject](https://docs.aws.amazon.com/AmazonS3/latest/API/API_PutObject.html) permissions to the selected prefix in that bucket, `clever/llm-usage/*` by default. Restart replicas to rotate explicit credentials. For attached identities, see [cloud identity for usage export](#cloud-identity-for-usage-export).

By default, each PUT uploads a gzip-compressed UTF-8 NDJSON file to `clever/llm-usage/dt=YYYY-MM-DD/hh=HH/<uuid>.ndjson.gz`. The first record's UTC start time selects the partition. Use each record's `occurred_at` for queries spanning hour boundaries. Each line contains one settled attempt with the same metadata allowlist as SLS, using JSON numbers and booleans and omitting absent fields. No request or response content, identity, request ID or credential goes into the key or file.

[Signature Version 4](https://docs.aws.amazon.com/AmazonS3/latest/API/sig-v4-header-based-auth.html) covers the exact uploaded bytes, escaped object path and `If-None-Match: *`. A random key keeps identical redacted batches distinct. A collision fails the batch without overwriting the existing object. No deduplication or replay is provided.

### Object storage usage export

With JDBC accounting enabled, each replica can also write the [same NDJSON and UTC partitions](#amazon-s3-usage-export) to these three independent destinations. Provision each bucket or container before enabling its exporter. Leave every setting for a destination empty to disable it. Incomplete settings fail startup. For explicit credentials, supply secrets through your deployment's secret manager and restart replicas after rotation. The examples in [clever.properties.example](../distribution/conf/clever.properties.example) list the matching properties.

| Destination | Required settings | How the upload works |
| --- | --- | --- |
| S3-compatible | `CLEVER_LLM_S3_COMPAT_ENDPOINT`, `CLEVER_LLM_S3_COMPAT_REGION`, `CLEVER_LLM_S3_COMPAT_BUCKET`, `CLEVER_LLM_S3_COMPAT_ACCESS_KEY_ID`, `CLEVER_LLM_S3_COMPAT_SECRET_ACCESS_KEY` | Set an HTTPS origin such as `https://objects.example.com:9443` with no user info, path prefix, query or fragment. Clever sends a path-style SigV4 PUT to `/<bucket>/<prefix>/…`. Use the signing region required by the service. Temporary credentials can include `CLEVER_LLM_S3_COMPAT_SESSION_TOKEN`. |
| Google Cloud Storage | `CLEVER_LLM_GCS_BUCKET`, either `CLEVER_LLM_GCS_SERVICE_ACCOUNT_JSON` or [cloud identity](#cloud-identity-for-usage-export), optional `CLEVER_LLM_GCS_ENDPOINT` with a service account | In the default mode supply the raw service-account JSON with its RSA private key, preferably as an environment variable to preserve PEM escapes. Clever exchanges a signed JWT at `https://oauth2.googleapis.com/token`, refreshes the [storage-scoped token](https://docs.cloud.google.com/storage/docs/oauth-scopes) on demand and uses the [XML PUT API](https://docs.cloud.google.com/storage/docs/xml-api/put-object-upload) at `https://storage.googleapis.com/<bucket>/…`. Grant only object creation in the target location. |
| Azure Blob Storage | `CLEVER_LLM_AZURE_BLOB_ACCOUNT`, `CLEVER_LLM_AZURE_BLOB_CONTAINER`, `CLEVER_LLM_AZURE_BLOB_ACCOUNT_KEY` | For an account permitting [Shared Key](https://learn.microsoft.com/en-us/rest/api/storageservices/authorize-with-shared-key), supply its base64-encoded account key. Clever signs a [Put Blob](https://learn.microsoft.com/en-us/rest/api/storageservices/put-blob) request for a block blob at `https://<account>.blob.core.windows.net/<container>/…`. Account keys grant broad access. Use a dedicated storage account. |

Use credentials dedicated to the S3-compatible endpoint. The exporter never falls back to regional AWS settings. Before each upload it checks the host against the gateway's upstream network policy. For a private endpoint, allow its host through `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS`. The service must accept path-style requests and honor `If-None-Match: *` to prevent replacement. Azure uses the same precondition. GCS sets [`x-goog-if-generation-match: 0`](https://docs.cloud.google.com/storage/docs/request-preconditions) to require a new object.

To override the default Azure Blob address, set `CLEVER_LLM_AZURE_BLOB_ENDPOINT` to a trusted HTTPS origin such as `https://blob.example.com:9443`. The endpoint must support Shared Key and the same container path. Keep all three required Azure settings. A trailing slash is allowed. User info, path prefixes, queries and fragments are rejected at startup. Before signing each batch, Clever checks the custom host against the same upstream network policy as S3-compatible uploads. A failed upload is never replayed or sent to a fallback destination. The Azure worker never follows redirects, discovers workload credentials or creates containers.

To replace `storage.googleapis.com`, set `CLEVER_LLM_GCS_ENDPOINT` to a trusted HTTPS origin such as `https://gcs.example.com:9443`. A trailing slash is allowed. User info, path prefixes, queries and fragments are rejected at startup. The bucket and service-account settings remain required, and the token exchange stays at `https://oauth2.googleapis.com/token`. Clever sends the path-style XML PUT to `<endpoint>/<bucket>/…`, and the trusted destination receives the storage bearer token. Before acquiring a token for each batch, Clever checks the custom host against the upstream network policy. For a private host, allow it through `CLEVER_UPSTREAM_ALLOWED_PRIVATE_HOSTS`. A rejected host prevents that batch's token acquisition and upload. Clever requires HTTPS even though the [pinned AISIX implementation](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs#L390-L419) also allows HTTP. Failed batches are never replayed or sent to the public endpoint as a fallback.

### Object prefixes and compression

Configure each object destination independently. The defaults keep the existing `clever/llm-usage` prefix and `gzip` compression. Changing the prefix also requires granting the uploader permission to create objects at that location.

| Destination | Prefix | Compression | Maximum retries | Cache events | Job events |
| --- | --- | --- | --- | --- | --- |
| Amazon S3 | `CLEVER_LLM_S3_PREFIX` | `CLEVER_LLM_S3_COMPRESSION` | `CLEVER_LLM_S3_MAX_RETRIES` | `CLEVER_LLM_S3_CACHE_EVENTS` | `CLEVER_LLM_S3_JOB_EVENTS` |
| S3-compatible | `CLEVER_LLM_S3_COMPAT_PREFIX` | `CLEVER_LLM_S3_COMPAT_COMPRESSION` | `CLEVER_LLM_S3_COMPAT_MAX_RETRIES` | `CLEVER_LLM_S3_COMPAT_CACHE_EVENTS` | `CLEVER_LLM_S3_COMPAT_JOB_EVENTS` |
| GCS | `CLEVER_LLM_GCS_PREFIX` | `CLEVER_LLM_GCS_COMPRESSION` | `CLEVER_LLM_GCS_MAX_RETRIES` | `CLEVER_LLM_GCS_CACHE_EVENTS` | `CLEVER_LLM_GCS_JOB_EVENTS` |
| Azure Blob | `CLEVER_LLM_AZURE_BLOB_PREFIX` | `CLEVER_LLM_AZURE_BLOB_COMPRESSION` | `CLEVER_LLM_AZURE_BLOB_MAX_RETRIES` | `CLEVER_LLM_AZURE_BLOB_CACHE_EVENTS` | `CLEVER_LLM_AZURE_BLOB_JOB_EVENTS` |

Use a static prefix such as `analytics/env=staging`. A single `/` places partitions at the root of the bucket or container. The prefix must have 1–512 characters before dropping outer slashes. Use at most 16 nonempty segments of 1–64 ASCII letters, digits or `_.=-` characters. The segments `.` and `..` are invalid. Keep secrets and personal data out of keys.

Set compression to `none` to write plain UTF-8 `.ndjson` without a `Content-Encoding` header. The default `gzip` writes `.ndjson.gz` with `Content-Encoding: gzip`. Both forms keep the same fields, UTC partitions, create-only preconditions and unique file names. Invalid settings and options without a destination fail startup.

### Cache hit objects

Set the destination's cache option to `true` to count Chat replies served by Clever's exact or semantic cache. Use lowercase `true` or `false`. The default is `false`. For example, `CLEVER_LLM_S3_CACHE_EVENTS=true` sends an extra object stream to the configured S3 bucket. Grant create access below `<prefix>/cache_hit/` and let inference readers scan only `<prefix>/dt=…/`. Datadog and SLS receive only the settled usage feed.

Each cache row carries `schema_version` (`1.0`), `event_type` (`cache_hit`), `occurred_at` (UTC) and `cache_layer` (`exact` or `semantic`). A cached reply with provider usage adds `saved_input_tokens`, `saved_output_tokens` and `saved_total_tokens`. Missing counts stay absent and reported zero stays zero. These figures describe the original completion. A new prompt can have a different length, especially on a semantic hit. Do not treat the figures as charges, guaranteed savings or a basis for refunds. The embedding lookup can still incur a separate provider charge.

An event is eligible after the final access and output checks when a successful response is ready and cancellation has not been observed. This does not confirm that the client received the bytes. No text, model, caller, credentials or request identifiers enter the cache records. The destination shares its bounded queue and delivery counters across event types. Supplemental records can be dropped on overflow, shutdown or receiver failure. They have no journal or retry path beyond the [object upload policy](#object-upload-retries).

### Terminal job objects

Set the configured destination's job option to `true` to collect summaries of committed batches and fine-tuning jobs. The default is `false`. Use lowercase values. For example, `CLEVER_LLM_GCS_JOB_EVENTS=true` writes summaries under `<prefix>/job_terminal/` on GCS. Grant create access there and keep these files separate from inference and cache records.

Each row contains `schema_version` (`1.0`), `event_type` (`job_terminal`), `occurred_at` (UTC at notification), `job_kind` and `job_status`. Batch rows use `job_kind=batch` and may report `batch_input_tokens` and `batch_output_tokens`. Fine-tuning rows use `job_kind=fine_tuning` and may report `trained_tokens`. A known zero stays zero. Missing counts stay absent. Batch statuses are `completed`, `failed`, `expired` and `cancelled`. Fine-tuning statuses are `succeeded`, `failed` and `cancelled`. These summaries omit prompts, files, metadata, caller and job identifiers, model names, credentials and prices. Video jobs are outside this feed.

A summary becomes eligible only after the first terminal state commits to the job ledger. A replica with a provisional local result waits for the database writer. A repeated poll, losing concurrent update or failed output binding does not trigger another summary. Delivery is best effort. A crash or ambiguous commit can lose the notification. A receiver cannot deduplicate job summaries by ID or use them as a billing source. Object retries share the original key and deadline.

### Object upload retries

Each destination accepts `0` (default), `1` or `2` retries after the first upload. Only object PUTs returning HTTP 429, 500, 502, 503 or 504 are eligible. All sends reuse the same object key, create-only precondition, signed headers and payload. Custom endpoints pass through target validation again before a retry. Datadog and SLS keep a single upload per batch.

The worker waits 50 ms before the first retry and 100 ms before the second. A single `Retry-After: 0` retains that delay. A single `Retry-After: 1` requests a full second. Longer, malformed, repeated or date-form hints stop the retry. The initial request, identity exchanges, delays and later attempts all share the original two-second delivery deadline. Timeouts and connection errors do not trigger a repeat.

Enable retries only on destinations that enforce the create precondition. A remote write can succeed even if the gateway observes a failure. A later conflict or failed precondition is recorded as failed delivery, because the worker cannot verify the earlier write. Delivery counters count events at their final outcome. A retry does not create another usage entry or provider charge. There is no exactly-once guarantee.

### Cloud identity for usage export

The default `credential_ref` mode reads each destination's explicit settings. To opt in to a workload identity, set only the corresponding mode below. Configure the bucket and, for S3, its region. Limit the workload to object creation under the [configured prefix](#object-prefixes-and-compression). A custom upload endpoint or explicit export credential for the same destination conflicts with cloud identity and prevents startup. Azure Blob and S3-compatible uploads accept only `credential_ref`.

| Mode | Source |
| --- | --- |
| `CLEVER_LLM_GCS_AUTH_MODE=cloud_identity` | The default service account from the [Compute Engine metadata server](https://docs.cloud.google.com/compute/docs/access/authenticate-workloads) or [GKE workload identity](https://docs.cloud.google.com/kubernetes-engine/docs/troubleshooting/workload-identity). Clever sends and requires `Metadata-Flavor: Google`. It does not read ADC files, invoke external credential programs or use a configurable metadata URL. |
| `CLEVER_LLM_S3_AUTH_MODE=cloud_identity` | The first matching source in the table below. AWS variables come from the process environment. An incomplete source or failed refresh never falls through to a different identity. |

| Priority | Native S3 source and required settings |
| --- | --- |
| 1 | Process keys `AWS_ACCESS_KEY_ID`, `AWS_SECRET_ACCESS_KEY` and optional `AWS_SESSION_TOKEN`. Restart to rotate process variables. |
| 2 | [Web identity](https://docs.aws.amazon.com/sdkref/latest/guide/feature-assume-role-credentials.html) with `AWS_ROLE_ARN`, `AWS_WEB_IDENTITY_TOKEN_FILE` and optional `AWS_ROLE_SESSION_NAME`. The default name is `clever-usage`. The worker posts [AssumeRoleWithWebIdentity](https://docs.aws.amazon.com/STS/latest/APIReference/API_AssumeRoleWithWebIdentity.html) to the configured S3 region's HTTPS STS endpoint. |
| 3 | [ECS task roles](https://docs.aws.amazon.com/sdkref/latest/guide/feature-container-credentials.html) via `AWS_CONTAINER_CREDENTIALS_RELATIVE_URI` under `/v2/credentials/` or [EKS Pod Identity](https://docs.aws.amazon.com/eks/latest/userguide/pod-id-how-it-works.html) via `AWS_CONTAINER_CREDENTIALS_FULL_URI=http://169.254.170.23/v1/credentials` and `AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE`. Supply one container source. |
| 4 | [EC2 instance profiles](https://docs.aws.amazon.com/AWSEC2/latest/UserGuide/instance-metadata-security-credentials.html) via IMDSv2 only. Set `AWS_EC2_METADATA_DISABLED=true` to disallow this last source. Without an earlier source that setting prevents startup in cloud identity mode. |

Projected tokens must be compact JWTs in regular files at absolute paths. The worker rereads up to 20,000 token characters at each refresh. Use trusted local mounts. The S3 cloud mode rejects endpoint overrides (`AWS_ENDPOINT_URL`, `AWS_ENDPOINT_URL_S3`, `AWS_ENDPOINT_URL_STS`, `AWS_EC2_METADATA_SERVICE_ENDPOINT`), `AWS_CONTAINER_AUTHORIZATION_TOKEN`, `AWS_PROFILE`, `AWS_SHARED_CREDENTIALS_FILE` and `AWS_CONFIG_FILE`. This is a limited set of credential sources.

Only enable these modes on trusted workloads with access to the intended identity. Link-local metadata calls use fixed IPv4 destinations, bypass system proxies and never follow redirects. Each worker acquires credentials on first delivery and refreshes expiring credentials on demand with a 30-second margin. Startup validates configuration without contacting cloud services. Test permissions and monitor delivery after deployment. An inaccessible token file, unavailable identity, invalid credential response or failed upload loses the affected batch.

### Usage delivery and monitoring

All six destinations can run together. Each destination has a separate, nonblocking queue of up to 1,024 entries per replica. The worker batches up to 64 events of the same type at a time. It reads settled usage by key after terminal JDBC commits. Optional cache and job records travel in separate objects and never enter the synchronous usage ledger. By default it sends each batch once. [Optional object retries](#object-upload-retries) share the same two-second delivery budget. The upload response limit is 8 KiB. Each identity request and the upload share the same deadline. Identity responses have a separate 32 KiB limit per exchange. A 401 on a native S3 or GCS upload invalidates cached credentials for the next batch. A 403 leaves the credential in place. Neither response causes the worker to resend the rejected batch. A failure on one destination does not undo settlement or suppress other subscriptions. The queues have no spool or historical replay. Shutdown closes both the usage writer and the job writer before the exporters and keeps the HTTP client available while each exporter drains for up to three seconds. Work remaining at cancellation or process failure can be lost.

The process-local Prometheus counters below use the fixed destination labels `datadog`, `aliyun_sls`, `aws_s3`, `s3_compatible`, `gcs` and `azure_blob`. Count events per destination since the same attempt can reach multiple sinks. When you enable cache or job records, the object counters combine all subscribed event types. Use the directory and the row's `event_type` field to count delivered summaries separately.

| Counter | Meaning |
| --- | --- |
| `clever_llm_usage_export_delivered_total` | Events in batches acknowledged by HTTP 2xx. Acknowledgement does not establish durable storage. |
| `clever_llm_usage_export_failures_total` | Events lost during lookup, encoding or transport, including a rejected batch. A network failure can leave receiver acceptance unknown. |
| `clever_llm_usage_export_dropped_total` | Events refused when full or discarded during shutdown. A crash can prevent final accounting. |

For [#368](https://github.com/funky-eyes/clever/issues/368), the comparison uses [AISIX OSS 11bf123](https://github.com/api7/aisix/tree/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/sink) and [3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink). Only the object store file differed within that directory, adding a TLS configuration warning. The original Clever baseline was [2bd114238](https://github.com/funky-eyes/clever/tree/2bd11423859a696b58d00a6af94396db7f17487e). S3 builds on the [shared export worker introduced with SLS](https://github.com/funky-eyes/clever/pull/399).

| AISIX OSS | Clever support in this change |
| --- | --- |
| [Record](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/sink/record.rs) wraps usage and optional captured content. | Settled attempt metadata only. The SLS `schema_version` value does not imply identical fields. Identity attribution, request correlation and content capture remain outside this delivery channel. Operators can [export usage attribution for one team](llm-attribution-export.md). |
| [Datadog](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/sink/datadog.rs) and [SLS](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/sink/sls.rs) have independent HTTP encoders. | Datadog retains gzip JSON. SLS signs Protobuf with gzip. The compared AISIX SLS sender uses LZ4. Credentials stay in their respective requests. |
| [Pipeline](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-obs/src/sink/pipeline.rs) uses bounded queues, drop counters and a timed retry budget. | Separate bounded workers, optional object retries within two seconds, counters above and rate-limited warnings without exception text. |
| [Object storage](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs) writes partitioned NDJSON objects to S3-compatible, GCS and Azure Blob destinations. | All four object storage exporters default to gzip NDJSON and support [per-destination prefixes and uncompressed NDJSON](#object-prefixes-and-compression). S3-compatible, GCS and Azure Blob destinations accept custom HTTPS origins. AISIX hashes the payload for its key. Clever assigns a fresh UUID per batch. Native S3 and GCS support opt-in [cloud identity](#cloud-identity-for-usage-export). |

[Datadog](../core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java), [SLS](../core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java), [S3](../core/src/test/java/icu/funkye/clever/llm/LlmS3UsageExporterTest.java) and [additional object storage](../core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java) tests use synthetic credentials, H2 and HTTP loopback receivers. They check the encoded payloads, fixed signing vectors, OAuth exchange, redirects, failure isolation, backpressure and shutdown. Live cloud acceptance remains unverified.

### Request and attempt diagnostics

Inference routes return a gateway-generated `x-clever-request-id` header on both JSON and SSE responses. The same ID is available as Anthropic `request-id` or OpenAI-style `x-request-id`. In the OpenAI Python SDK, read the header before parsing the raw response. For SSE, use `with_streaming_response` to read the header before iterating.

```python
response = client.chat.completions.with_raw_response.create(
    model="assist", messages=[{"role": "user", "content": "Hello"}]
)
request_id = response.headers["x-clever-request-id"]
answer = response.parse()
```

In the console, open **LLM gateway → Explain routing** in the team or platform workspace and paste the ID. The explanation shows the strategy, known skips and final outcome. A stream that is still open shows a pending outcome. A team member can see the summary for their own local caller token. Operators with `llm.manage` in the exact team or platform scope can also see selected target identifiers and the attempt timeline. Use `GET /teams/{team}/llm/usage/explain?request_id=<id>` or `GET /llm/usage/explain?request_id=<id>` for the same console view. With the original active inference credential, use `GET /v1/request-explanations?request_id=<id>` to get the caller summary. Caller summaries use a bounded in-memory view of the 8,192 most recently accessed explanations per node. On a cache miss, this endpoint returns `explanation: null` while the owner-scoped lookup runs in the background; retry to retrieve a persisted explanation. During a database outage, a node can serve only explanations already in its view. The 24-hour retention and caller ownership checks remain in force.

For Chat streams with enforced output guardrails, the summary shows `stream_guardrail_pending` until Clever records delivery of the guarded result. A successful provider attempt can coexist with `guardrail_blocked` or `guardrail_unavailable` in the request explanation. If delivery ends before Clever can confirm a result, delivery remains unconfirmed.

The explanation timeline includes up to ten admitted attempts when a semantic lookup precedes inference. Operators can still use `GET /teams/{team}/llm/usage/attempts?request_id=<id>` or its platform equivalent for at most nine admitted attempts in order. These endpoints require `llm.manage` in the specified scope. An unknown or unauthorized ID produces an empty result. Older requests can have retained attempts without recorded routing decisions. The explanations and attempt lookups use a 24-hour window and `Cache-Control: no-store`. Expiration leaves accounting rows and aggregate usage intact.

Each row shows the public alias, configured model sent to the selected provider, provider ID, fallback flag, operation, streaming flag, start in epoch milliseconds, outcome, usage state and available token counts. Duration and time to first accepted content are in nanoseconds. A same-target retry keeps its target's fallback flag. A legacy row can have an unknown operation or fallback flag, represented by JSON `null`. A pending attempt or an attempt that ended before content has no first-content time.

When OTLP/HTTP tracing is enabled, admitted attempts export GenAI client spans under the HTTP request span, subject to existing sampling and exporter limits. The span includes `gen_ai.operation.name`, `gen_ai.provider.name` (provider protocol), `gen_ai.request.model`, `gen_ai.request.stream`, provider-reported input/output token counts when present, and `clever.llm.*` attributes for the request ID, ordinal, alias, fallback, outcome and first-content timing. An available local estimate is marked without sending estimated counts as provider usage. Model identifiers in spans are limited to simple configured labels. Diagnostics and GenAI spans carry no prompt, response or tool content, credentials, provider endpoint or query. Export failure is independent of the inference response and the JDBC attempt record. Configure trace retention at the collector. [OpenTelemetry GenAI span conventions](https://github.com/open-telemetry/semantic-conventions-genai/blob/main/docs/gen-ai/gen-ai-spans.md)

For SSE attempts, [read the stream counters](llm-sse-diagnostics.md) to compare provider events with gateway writes and interpret disconnects or guardrail blocks.

## Caller, model and provider quotas

Use `GET` or `PUT` on `/llm/quotas/{callers|models|targets}/{id}` for platform resources, or `/teams/{team}/llm/quotas/{callers|models|targets}/{id}` for team resources. Platform access requires global `llm.manage`. Team reads require `llm.read`, and team writes require `llm.manage` in that team. A caller token must belong to that platform or team scope. Read the current version first. An unconfigured target returns version zero. PUT replaces all four limits and increments the version. Omitted or null limits are unlimited. A stale version returns HTTP 409.

```json
{"version":0,"rpm":60,"concurrency":4,"tpm":10000,"daily_tokens":200000}
```

The caller, alias and provider must all have capacity before an upstream attempt. All aliases sharing a provider draw from its target quota. Each admitted provider attempt, including a routing retry with a new attempt number, costs one request. A rejected attempt consumes nothing.

### Multi-replica deployments

All [accounting modes](llm-replica-contract.md#choose-a-billing-topology) enforce RPM, conditional rate limits and concurrency per replica. In `database` mode, replicas share direct TPM, direct daily token quotas and monetary reservations. Conditional token limits stay local to each gateway. Sharing a database does not provide a cluster-wide RPM limit. For example, with a caller limit of `rpm: 1`, two concurrent requests from the same caller can both be admitted if they reach different replicas in the same minute. In `memory` mode, each replica also counts tokens locally, writes usage asynchronously and refreshes committed spend separately. Seeing updated spend on a standby does not synchronize its token counters.

To reduce split counting for caller quotas, configure the load balancer in front of Clever to use consistent hashing on a stable caller identifier. Requests that use the same hash key and backend set are routed to the same replica. Rolling upgrades, scaling and failures can move the caller to another replica. In `memory` mode, that replica may still admit an attempt after the caller's token usage has reached the limit and been committed to the database. Traffic from different callers can still reach different replicas and count separately against per-process model and provider limits.

### Quota windows and responses

RPM and TPM use fixed UTC minutes. Daily tokens reset at UTC midnight. A metered attempt provisionally counts as one token. By default, final usage replaces that unit with the provider's reported total, including a refund for zero, or the available local estimate. Cached input is already included. In-flight requests can collectively exceed the token limit. A late completion adjusts only its admission windows that are still current.

To exclude local estimates from caller, model, provider and conditional token limits, set `clever.llm.quota.exclude.estimated.usage=true` or `CLEVER_LLM_QUOTA_EXCLUDE_ESTIMATED_USAGE=true`. The environment overrides the file. The default is `false`. Only lowercase `true` and `false` are accepted. The switch applies at startup in all accounting modes.

**Enable this only when you trust every caller.** A caller can close a stream before the provider reports usage. When Clever can estimate that interrupted attempt, the exemption also covers the generated tokens already delivered to the caller. Retain the default for untrusted traffic.

When enabled, an `estimated` or `estimated_incomplete` attempt releases its provisional token in the original TPM and daily windows. The exemption covers that entire attempt, including any reported component combined with a local estimate. Other attempts in the same request are settled independently. Exclusion leaves request limits unchanged. Fully reported counts remain authoritative even on interrupted attempts. When neither a provider count nor a local estimate is available, direct limits and conditional admission accounting keep their provisional token. Conditional completion accounting adds zero. Usage reports and exports retain the original counts and state. An approximation cannot confirm a monetary charge or release a financial hold.

In all modes the serving replica releases its local concurrency slot on completion or lease expiry. Review the [journal upgrade order](llm-replica-contract.md#estimated-token-quota-policy) before changing this setting.

In `database` mode the database clock determines the token window. The JDBC gate locks the caller, model and provider quota rows in that order and commits their debits and the pending attempt together. Replaying an attempt or its terminal event cannot double-charge it. Editing a policy preserves its existing counters, and requests already in flight retain their original attribution. A failed terminal write leaves the attempt pending for inspection. If no final token count or estimate is available, the provisional unit stays charged. [AISIX implementation](https://github.com/api7/aisix/blob/a31ba1e2e1d97e89eb2a7e3cc15b850f4c4b5684/crates/aisix-proxy/src/quota.rs)

A quota refusal returns HTTP 429 with OpenAI error code `quota_exceeded`. For direct configured limits, `X-RateLimit-Scope` identifies the exhausted dimension as `rpm`, `tpm`, `daily_tokens` or `concurrency`. `X-RateLimit-Limit` is its configured cap and `X-RateLimit-Remaining` is zero. `X-RateLimit-Reset` and `Retry-After` report the same wait in seconds. Concurrency uses a 60-second backoff hint because the gateway cannot predict a slot's release. Conditional-policy refusals keep their existing `Retry-After` behavior. The refusal fields carry no caller, provider or policy identifiers. A synchronous admission-store failure returns HTTP 503 before upstream dispatch. [AISIX rate-limit headers contract](https://github.com/api7/aisix/blob/bc8bc6e51db5f81b034ef1ece96f6f121962f3b6/tests/e2e/src/cases/ratelimit-standard-headers-e2e.test.ts)

A routed Chat Completions success using a local Clever token with a caller RPM limit includes `X-RateLimit-Limit-Requests`, `X-RateLimit-Remaining-Requests` and `X-RateLimit-Reset-Requests`. These are the cap, remaining requests and reset time in seconds recorded with the accepted attempt's request debit. They are advisory and can change before the client receives the response. Shared model, target and conditional counters and externally mapped callers' counters are excluded from these success fields. Cache hits carry no allowance snapshot. Usage aggregates retain the provider's actual or unknown counts independently of quota reservations.

## Conditional request quotas

Use **LLM gateway → Quotas → Conditional policies** to create a rule with optional groups and suspension periods. Team policies use `/teams/{team}/llm/quota-policies`. The platform catalog uses `/llm/quota-policies` and matches the platform scope. Team reads require `llm.read` and writes require `llm.manage` in the exact team. Platform policy administration requires global `llm.manage`. Upgrade all serving replicas and administration clients before enabling the new fields. Old replicas reject definitions with unknown fields and an older editor could drop the new conditions when replacing a policy.

Send `POST` to the collection to create a policy, or `GET` to list its `items`. Read an individual policy at `/{id}`; `PUT` replaces the definition and requires its current integer `version`. A policy starts at version zero. Delete with `DELETE /{id}?version=<version>`. An outdated version returns HTTP 409.

```json
{
  "name": "Reporting requests",
  "match": {"model_id": "<team-model-id>"},
  "group_by": "caller",
  "window": "hour",
  "max_requests": 20,
  "schedules": [
    {
      "timezone": "Asia/Shanghai",
      "days_of_week": ["sat", "sun"],
      "start_time": "00:00",
      "end_time": "24:00"
    }
  ]
}
```

`match` accepts exact `caller_id`, `model_id` and `provider_id` selectors. Team policies also accept `member_id`. Every included selector must match the current authorized attempt. An empty or omitted match covers the whole scope. A provider selector matches the provider registration selected for the attempt, including a fallback provider.

**Additional conditions.** A policy applies when its exact selectors and all top-level `conditions` match. An omitted or empty list adds no filter. In the console choose **Add condition** or **Add group**. For example, this policy gives each verified caller region a sliding allowance of 20 requests per hour for either the Chat family or an alias tagged as a report. A missing region skips the rule.

```json
{
  "name": "Regional reporting",
  "conditions": [
    {"logic": "or", "children": [
      {"dimension": "model_name", "operator": "~*", "value": "^chat"},
      {"dimension": "model_tag:purpose", "operator": "in", "value": ["report", "summary"]}
    ]}
  ],
  "group_by": "caller_tag:region",
  "window": "hour",
  "window_type": "sliding",
  "max_requests": 20
}
```

A group accepts `logic` set to `and` or `or` with nonempty `children`. Groups and leaves can set `negate` to a boolean. An absent dimension fails the leaf even for `~=` or `negate: true`. An OR sibling can still match. Group negation flips the combined result, so a negated group may match when every child lacks data. Every dimension comes from the authenticated request or selected route. An inference header cannot assert a caller ID, member ID or cost tag.

| Condition dimension | Value |
| --- | --- |
| `team`, `member`, `api_key` or `caller`, `model` | Scope, verified local owner, caller or registered model ID. `api_key` and `caller` use the same stable identifier. |
| `model_name`, `provider` | Clever alias name and selected provider registration ID. The alias stays the same across fallback targets. |
| `tag:<key>` | Effective caller budget tag, also used by **grouping** `caller_tag:<key>`. |
| `model_tag:<key>` | Corresponding model or target budget tag. Either value can satisfy a positive test. `~=` requires every present value to differ. Negation applies after combining them. |
| `provider_key_tag:<key>` | Selected provider account tag. An absent account supplies no value. |

Every leaf accepts case-sensitive `==`, `~=` and `in`. Use a single nonempty string for the first two and an array of 1–64 nonempty strings for `in`. Exact IDs use 1–36 ASCII letters, digits, underscores or hyphens. Caller IDs allow up to 64 characters. The platform scope uses `@platform` as its team ID. New exact references are checked in the policy scope at write time. String dimensions (name, provider and tags) additionally accept RE2/J searches with `~~` or case-insensitive `~*`. Anchor the pattern for a whole-string test. Lookaround and backreferences are unsupported. Patterns are limited to 256 UTF-8 bytes, a conservative product of counted repetitions of 128 and a compiled program size of 512. Other values are limited to 512 UTF-8 bytes. The top level is depth one. A tree allows three levels, 16 leaves, up to 128 distinct exact ID references and 48 KiB of compact UTF-8 JSON. Invalid shapes and operators return HTTP 400 before writing.

To limit one team member across their tokens, enter their case-sensitive user ID in **Team member ID** (`match.member_id`) and keep the default `team` grouping. The ID must belong to that team when added or changed. Only an enabled team member verified as the local API token owner can match. An unbound caller, a caller-supplied header or an OIDC subject alone cannot establish membership. To give each verified member a separate allowance, leave the filter blank and group by `member`.

`group_by` accepts a single dimension or an array of up to eight distinct dimensions. For example, `["member", "model", "tag:region"]` gives each member a separate request limit for each combination of model and region. Two tokens owned by the same verified member share that limit. Reordering the array preserves the counter. Unknown and duplicate dimensions return HTTP 400.

| Dimension | Value for this attempt |
| --- | --- |
| `team` | All matching callers share one counter in the policy scope. This is the default for an omitted field or an empty array. |
| `caller` | Stable Clever caller ID, including an OIDC-bound caller. The API also accepts `api_key` and returns `caller`. |
| `member` | Enabled team member verified as the local token owner. |
| `model` | Registered team or platform model ID. Concrete names under one wildcard registration share this ID. |
| `provider` | Selected provider registration ID. |
| `provider_key` | Selected account ID on a platform OpenAI-compatible or Anthropic provider. Team-owned providers have no separate account ID. |
| `tag:<key>` | Configured account tag value, falling back to the provider tag with the same key. Use a lowercase ASCII letter followed by up to 62 lowercase letters, digits or underscores. |
| `caller_tag:<key>` | Effective caller budget tag. For a configured `region` this gives one bucket per region across the callers of this policy scope. |

**Missing grouping dimensions skip the entire policy.** For example, a request without a verified member can still pass a member policy. Add a separate `team` or `caller` policy for a limit that also covers those requests. Caller-supplied headers and routing tags never supply grouping values. The console accepts tag dimensions such as `tag:region` in the grouping selector. Upgrade all replicas before writing new dimensions. Original single `team` and `caller` policies keep their existing keys.

**Combine multiple limits.** Choose this option to enforce several limits on the same group. One policy can enforce up to seven limits. For example, the following policy admits up to 20 attempts per minute and three simultaneous attempts from each caller. At 5,000 tokens in the day window, the gateway pauses new metered attempts from that caller.

```json
{
  "name": "Per-caller controls",
  "group_by": "caller",
  "limits": {
    "rpm": 20,
    "tpd": 5000,
    "concurrency": 3,
    "window_type": "sliding"
  }
}
```

Use at least one numeric limit inside `limits`. Omit unused dimensions. An explicit zero blocks every attempt to which that dimension applies. Each value must be an integer between 0 and 9,223,372,036,854,775,807 inclusive, except that `concurrency` accepts up to 4,294,967,295. The console preserves these values as decimal digits, including values above JavaScript's safe integer range. Omit top-level `window`, `window_type` and `max_requests` when using `limits`. The only supported `action` is `reject`, which is the default and is omitted on readback.

| Field | Each accepted attempt |
| --- | --- |
| `rps`, `rpm`, `rph`, `rpd` | Uses one request per second, minute, hour or day window respectively. The second window is always fixed. |
| `tpm`, `tpd` | Counts total tokens per minute or day according to `limits.token_accounting`. Token counting and Fun-ASR calls bypass these two limits. |
| `concurrency` | Holds a slot until completion, cancellation or lease expiry. It has no time window. |

All direct and conditional checks must pass together before reservation. A later admission failure cancels every local reservation for that attempt. Token limits stop new work once recorded usage reaches the limit. In-flight attempts can exceed it. Token quotas do not cap monetary charges.

**Token charge time.** Include `limits.token_accounting` only with `tpm` or `tpd`. The table assumes the default [estimated usage policy](#quota-windows-and-responses). With exclusion enabled, an estimated attempt releases its starting reservation or adds zero at completion. The setting has no effect on missing usage.

| Value | At admission | When usage arrives | Missing usage |
| --- | --- | --- | --- |
| `admission` (default, omitted on readback) | Reserve one token. | Replace the reservation with reported or estimated tokens in the starting window. | Keep the reservation. |
| `completion` | Check recorded usage and leave the token count unchanged. | Add the reported or estimated total to the completion window once. | Count zero tokens. |

For example, with `"limits":{"tpm":100,"token_accounting":"completion","concurrency":2}`, a call starting at 12:00:59 and finishing at 12:01:03 counts toward 12:01. Both concurrent calls may start before either reports usage. A zero cap always blocks applicable calls. An error or cancellation with reported token usage still counts if the gateway receives it at settlement. Once the gateway reclaims an expired attempt, a late result can no longer change this local counter. A backward clock never credits an earlier slot. Admissions that would rewind a slot fail until the clock catches up.

Changing this option preserves compatible counters. In-flight attempts finish with the option they started with. The choice affects only the combined policy's local token counters. Direct quotas, monetary budgets and usage records retain their existing accounting rules.

Each gateway keeps all combined counters in memory, even in `database` mode and with fixed windows. Restarting that gateway clears the counters. A legacy direct JDBC call that matches a combined policy fails closed. Use `limits.window_type` to control minute, hour and day counters together. The default is `fixed`. Changing the cap, filters or schedules preserves usage for unchanged dimensions. A grouping change or a switch between the single and combined formats starts new counters. Changing the window type resets only the affected windows. Removing a dimension detaches its in-flight reservations. Reintroducing it starts a fresh count. A replica must observe an edit for these resets to take effect.

For the [AISIX comparison](llm-aisix-operations.md), see the [seven limit fields](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-core/src/models/rate_limit.rs#L1-L87) and [local admission and settlement](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-ratelimit/src/store/local.rs#L184-L264). AISIX checks existing usage at admission and adds tokens to the completion window. Clever supports that timing as an explicit option. Clever includes available token estimates by default and uses signed 64-bit request and token limits.

**Single request limit.** Choose `second`, `minute`, `hour` or `day` with a positive `max_requests` value. The default `window_type` is `fixed`, aligned to UTC epoch boundaries. Select `sliding` explicitly for minute, hour or day limits. A sliding second is invalid. Each replica counts its own upstream attempts in all accounting modes. Sliding counters start empty after a process restart and never enter the shared JDBC counter table. The legacy direct JDBC-only adapter refuses a matching sliding policy because it has no local admission state. [Multi-replica limits](#multi-replica-deployments) apply to every grouping.

| Sliding window | Epoch-aligned step | Counted buckets including the current one |
| --- | --- | ---: |
| Minute | 10 seconds | 7 |
| Hour | 5 minutes | 13 |
| Day | 1 hour | 25 |

A request recorded at 12:00:59 in a minute window first leaves the count at 12:02:00. This conservative approximation retains each request for one window and at most one extra step. For exhausted windows, HTTP 429 includes the whole seconds until enough usage expires, rounded up. Changes to the name, selectors, conditions, cap, enablement or schedules preserve the current count. For single limits, changing grouping, duration or window type clears the stored fixed counters and starts fresh local buckets when a replica observes the change. An older cancellation releases only its original reservation. An edit and immediate reversal between observations can leave the previous count in place until expiration.

Choose dimensions with a manageable number of distinct combinations. Each replica tracks up to 65,536 local conditional counters and 8,192 active local quota reservations. A pending completion keeps its group active even across window boundaries. Each configured dimension uses one counter per observed group. New combinations fail closed when no expired slot can be reclaimed. For single fixed request policies the database retains one row per observed combination until the policy is removed or its grouping or window changes. Expired rows are excluded from new admission snapshots.

Each schedule suspends its own policy during a half-open interval in the named IANA timezone. Supply either weekly `days_of_week` or explicit `dates` in `YYYY-MM-DD` format. An overnight interval belongs to its start day. `24:00` is valid for the end time. Repeated local hours on daylight-saving transitions follow the selected wall time in both offsets. Overlapping schedules suspend the policy whenever any window applies. The existing count carries across suspension and resumption.

Refusals consume zero units, and duplicate attempts or completion writes cannot charge the bucket twice. The existing caller, model, provider, token and concurrency gates also apply. A refusal tied to a provider selector, provider, account or resource tag can trigger fallback to another eligible target. Each fallback gets its own quota check. A refusal shared across all targets ends the request with HTTP 429. For conditional policies, the gateway includes `Retry-After` when a positive wait can be calculated. A concurrency refusal or explicit zero alone has no scheduled reset. [AISIX rate limit policies](https://docs.api7.ai/ai-gateway/traffic-controls/rate-limit-policies)

### Counting retries in a combined policy

By default each attempt that passes admission counts once, including retries. To count one call across ordinary retries and failovers, set `limits.request_accounting` to `request`. Use this only on a combined policy with at least one of `rps`, `rpm`, `rph` or `rpd`. Set it back to `attempt` for the default behavior. The API omits the default on read.

```json
{
  "name": "interactive",
  "group_by": "caller",
  "conditions": [{"dimension": "model_name", "operator": "==", "value": "chat"}],
  "limits": {"rpm": 3, "request_accounting": "request", "tpm": 12000, "concurrency": 2}
}
```

For example, two failed attempts at the primary and a successful fallback use one unit of the policy's three requests per minute. They still produce three distinct attempts. Direct caller, model and provider limits, charges, tokens, in-flight slots and other policies continue to apply independently. An upstream denial, a network timeout or a client cancellation after admission consumes the request. An attempt rejected during admission consumes nothing.

A policy using `request` must be independent of the target. Remove `match.provider_id`, grouping by `provider`, `provider_key` or `tag:*`, and conditions on `provider`, `model_tag:*` or `provider_key_tag:*`. This includes conditions inside OR and NOT expressions. Grouping by `caller_tag:*` and conditions on verified or managed caller tags are allowed. Keep a separate per-target policy when both limits are needed.

Only a successfully admitted attempt counts for a particular policy revision and group. A retry in the same call can use its original request charge even across a window boundary. Policy edits keep compatible counters but cannot reuse an earlier revision's charge. Repeating a client request, including an identical client ID or idempotency key, starts a new call. Each ensemble panel, judge, semantic embedding, Headroom continuation and extra split embedding dispatch uses independent admission. Combined policies remain per replica in all accounting modes. Upgrade all readers and writers before enabling the option. Restore `attempt` before reverting to an older version.

### Counting a Headroom retrieval turn

Set `limits.request_accounting` to `ccr_turn` or choose **Once per Headroom turn**. With a daily request limit of one, the first admitted call and its retrieval rounds use one request in this policy. A new client request is then refused. Every ordinary retry and fallback starts a new count. A request without retrieval uses the normal per-attempt count.

```json
{
  "name": "regional-analysis",
  "group_by": "api_key",
  "conditions": [{"dimension": "model_tag:tier", "operator": "==", "value": "gold"}],
  "limits": {"rpd": 1, "request_accounting": "ccr_turn", "tpd": 24000, "concurrency": 2}
}
```

Only the gateway's original turn can reuse its first admission, including across a request window boundary. The caller, team, membership, selected model, target, account, tags, group and policy revision must still match. An external request ID confers no credit. A changed authorization can stop a continuation. A failed relay cannot refund an admitted provider call. Each round still checks the direct limits, other matching policies, token and concurrency limits, and spend. It produces its own attempt record. This setting leaves response usage unchanged.

The policy requires at least one request limit. Model tags are allowed. Keep `match.provider_id`, groups `provider`, `provider_key`, `tag:*`, and conditions `provider` or `provider_key_tag:*` in a separate per-attempt policy. This restriction extends to nested and negated conditions. Upgrade every reader and writer before enabling this option and restore `attempt` before reverting. Each replica keeps its own counters.

## Chat guardrails and exact response caching

In **LLM gateway → Model aliases**, open **Chat policy** for a Chat alias. Settings belong to that alias in its exact team or platform scope. A team grant has its own settings. Upgrade every serving replica before enabling a policy. The editor and the management API require `llm.manage` in the exact scope. Use `GET` and `PUT /teams/{team}/llm/models/{id}/chat-policy`, or `/llm/models/{id}/chat-policy` for the platform alias. `PUT` replaces both settings and requires the current integer `version`. A stale version returns HTTP 409. An unset alias has version `0`, `guardrails: null`, and `cache_ttl_seconds: 0`.

Local `guardrails.input_messages` defaults to `all`, which checks the full history. Set it to `latest_turn` only when earlier answered history and all system/developer instructions may pass without local inspection or redaction. The window starts after the last assistant message before the final non-instruction message. It includes a trailing assistant prefill and current tool results. Each local rule may optionally specify its own `input_messages` (`all` or `latest_turn`). Omitted values inherit the policy window. The choice affects input only. Output checks cover the full answer. [Presidio](#external-content-safety-with-presidio) has its own input window. Upgrade all serving replicas before configuring per-rule overrides because older replicas cannot parse them. See the [OSS comparison](GUARDRAIL_OSS_COMPARISON.md).

Chat output guardrails inspect each returned tool call’s argument string separately, including fragments of the same call across held SSE frames. Enforcing redaction that matches structured tool arguments blocks the response instead of changing the arguments. Enforcing inspection fails closed if more than 16 nonempty output fields require inspection; streaming failures emit an error without releasing held tool data. Monitor mode forwards the stream and records matches. Configured external or semantic output inspection may send tool arguments to the selected inspection or embedding service; review that service’s access to these values. Input inspection also checks each selected history tool’s function name and argument string; tool-call IDs are excluded so correlation identifiers remain intact. The configured input window applies. Enforcing redaction of a matched tool name or argument blocks the request rather than rewriting its structure. Configured external or semantic input inspection may send these values to the selected service. A tool call's arguments are a JSON document carried as one string, so they are also inspected once more with their JSON string escapes resolved, and a word hidden inside them as Unicode escapes is still seen. Only arguments are inspected this way; function names, message content and every other field are inspected as they stand, and an arguments string without an escape is not scanned twice. The resolved text is only used to find a match: a matched arguments string is refused, never rewritten. This holds whether or not any rule joins messages. When external or semantic inspection is configured, on input or on output, each field is still sent as one text; arguments that contain an escape are sent with the escapes resolved in place of the arguments as they stand, so the number of texts and their total length do not grow, and field limits are unchanged.

To enable Headroom, set `headroom` in the Chat policy or use **Enable Headroom compression** in the console. Set `api_base` to an allowed service URL. Clever sends only eligible earlier text to `{api_base}/v1/compress` after input checks. The compressor also sees the model, turn structure, names and call identifiers. In this initial request, other message text uses placeholders and tool arguments are empty. Active CCR turns also send provider replies to a separate response relay, which can receive newly generated tool arguments. Treat the service as a recipient of sensitive data. The optional `timeout_ms` accepts 1 to 60,000 and defaults to 60,000, capped by the remaining request deadline. Omit `credential` to retain the encrypted bearer token, use a string to replace it, or send `null` to clear it. The read API reports only `has_credential`. A different endpoint requires replacement or explicit clearing of the token. Omit `headroom` to retain the policy or send `null` to remove it.

Headroom compresses eligible earlier text for JSON and SSE requests. Chat targets include compatible OpenAI, Azure OpenAI and translations to Anthropic, Bedrock and Vertex. Responses-to-Chat and Messages-to-Chat bridges compress validated caller history before translation. On a `responses_state` alias, only the history included in this request can be compressed. The sidecar never receives the previous response ID or provider-owned history. This alias always uses marker-free compression, including on `store:false` requests. Chat audio, media-bearing Responses, active protocol guardrails and native Messages on aliases with Chat guardrails skip compression. Messages token counting retains the original transcript.

Clever keeps system and developer instructions, assistant history, the latest user turn, recent tool results, cache breakpoints and request metadata. A request without eligible history skips Headroom. Input checks run before configured Chat history is sent to Headroom and again before compressed Chat history reaches the provider. Headroom bypasses Chat response caches by default. Compression failures return HTTP 502 with code `headroom_error` by default. Set `fail_open: true` to use the original history if compression fails before the first provider call.

Set `ccr_retrieval: true` to allow continuation for eligible buffered OpenAI-compatible Chat, native Anthropic Messages and native stateless Responses. Headroom receives validated provider replies over `POST /v1/compress/response` and may ask Clever to submit retrieval results for that turn. The Responses relay shares a Chat projection containing function calls and usage. Assistant text and reasoning are excluded. Streaming, forced tool selection, structured Chat output, log probabilities and Responses with parallel application tools use marker-free compression. Each continuation stays on the selected provider account and rechecks authorization. Each provider call has a separate quota admission, usage entry and target timeout within the original request deadline. A turn can perform at most eight continuations. A failed relay or invalid continuation returns `headroom_error`.

These optional boolean settings default to `false`. Enable them only after all serving replicas support them.

- `bridge_retrieval` allows CCR on stateless Responses bridged to OpenAI Chat or Anthropic Messages with ordinary function tools. Client-executed tool translations remain excluded. For application tools set `parallel_tool_calls: false`. A mixed retrieval and application call on the Responses surface blocks continuation.
- `aggregate_usage` shows the sum of provider-reported counts across CCR calls. Without this option only the last reply’s usage is shown. The ledger always settles each call separately. By default, missing usage in any otherwise valid round suppresses the combined `usage` object. Estimates remain distinguishable in the ledger. Cache writes use the existing `cache_write_tokens` field on Chat and Responses. Native Messages reports cache reads and writes separately from input and preserves consistent 5-minute and 1-hour creation counts.
- `estimate_missing_usage` requires both `ccr_retrieval` and `aggregate_usage`. It applies to a reversible, buffered turn only, including eligible Responses bridges. Clever estimates missing counts from the actual request and result of that provider call. Chat uses the existing text estimator. Native Messages and Responses count bounded input and output structures, with three and four weighted text units per token respectively. When only the total is missing, Clever adds the two reported counts exactly and keeps the round classified as reported. When just one component is missing, only that side is estimated. Explicit zeroes survive. Negative or mistyped counts, a total without both components, media requiring token estimation and over-budget estimates fail the attempt before relay. Streaming, stored Responses and compression without a retrieval turn retain their prior behavior.
- When a round needs an estimate, the response includes `X-Clever-Usage-Estimated: true`. The relay sends `usage: null` at the top level and keeps estimated counters out of its nested response. The ledger records one estimated attempt for that call. [Token quotas](#quota-windows-and-responses) include estimates by default. A priced attempt with estimated usage keeps its provisional amount as uncertain spend. Returning an aggregate causes no additional settlement.
- `cache_retrieval` enables caller-scoped exact reuse of completed Chat retrievals. It requires `ccr_retrieval`, `aggregate_usage`, a positive TTL and direct routing. Disable semantic caching. A repeat that passes current access and content checks can reuse the final visible Chat reply with fresh identifiers and the original aggregate counts. The key uses the original request, caller, policy revision and configured routes. Cache hits skip the sidecar and generation, with no additional generation charge. Ordinary cache eligibility and purge rules apply. A single round, application tools, a skipped or failed compression, missing or estimated counts, a guardrail match or `Cache-Control: no-store` prevent writes.
- `turn_id_utf8` limits the sidecar's turn ID to 128 UTF-8 bytes. The default is 128 UTF-16 code units. Both reject blank IDs and malformed Unicode. This setting also applies to compression without retrieval.
- `affinity_header` sends a fresh `X-Clever-Headroom-Affinity` key to the sidecar on each reversible turn. The same key accompanies the compression and all relay requests. Caller-supplied keys are ignored. Configure the load balancer to route a key to the same Headroom instance. Test this before enabling retrieval with multiple instances. A header alone provides no routing guarantee.

```json
{
  "version": 0,
  "guardrails": {
    "mode": "enforce",
    "rules": [
      {"direction": "input", "action": "block", "literal": "blocked phrase"},
      {"direction": "output", "action": "redact", "literal": "private example"}
    ]
  },
  "cache_ttl_seconds": 60
}
```

### Local Chat guardrails

The policy covers `POST /v1/chat/completions` regardless of the supported upstream Chat adapter. Input checks inspect message text, typed text parts joined in message order, and assistant reasoning text. Output checks inspect the normalized assistant content, refusal, and reasoning text in Chat JSON or SSE. A policy accepts 1–32 rules, each with an `input`, `output`, or `both` direction and a `block` or `redact` action. Choose one of `literal`, `regex` or `pii` per rule. Literal and regex text must be nonblank and at most 256 UTF-16 code units. Keywords are case-sensitive by default. Set `case_sensitive: false` for Unicode simple case folding. Regex uses RE2/J search semantics on each inspected field. Use `(?i)` for case-insensitive regex. Backreferences, lookarounds, large repetition expansion and oversized compiled programs are rejected on save. Regex evaluation has a work budget. Exhaustion is an inspection error. An enforcing regex redaction that finds a zero-width match blocks delivery. For tool calls, see the [inspection boundaries](llm-aisix-chat-tool-inspection.md). The text rules skip image and audio bytes, URLs in media parts and schema metadata. Native Anthropic Messages, Responses, and other inference endpoints have separate protocol boundaries outside this policy.

- `monitor` preserves the original content and SSE timing. Gateway logs record the direction, mode, and decision without including the prompt, output, or literal. An inspection error is recorded and the original traffic continues.
- `enforce` checks input before cache lookup or provider dispatch. A block takes precedence over redaction and returns HTTP 422 with `guardrail_blocked` for JSON. Redaction replaces the matching text with `[REDACTED]` before forwarding input or delivering output. A redaction match in structured assistant content blocks delivery to preserve the requested JSON format. A buffered inspection error returns `guardrail_unavailable` with HTTP 503 on input or 502 on output.
- SSE enforcement holds up to 1 MiB and 4,096 normalized frames before releasing content. It matches text split across deltas in the same field. A blocked, incomplete, malformed, or oversized stream terminates with an SSE error and without `[DONE]`. Full-stream checking delays delivery of the first content frame. In-flight streams use the policy selected at dispatch. Regex monitoring inspects bounded assembled text at the end of a stream while content frames continue to flow.

### Local sensitive data rules

Upgrade every serving replica before saving these rules. Remove them before downgrading. The **Chat policy** editor and API support the same selectors. Try a rule in `monitor` with synthetic examples first. Set the policy to `enforce` to block or mask actual matches. A local rule does not send text to a separate inspection service. Any other enabled services retain their own data flows.

```json
{
  "mode": "enforce",
  "rules": [
    {"direction": "both", "action": "redact", "pii": "email"},
    {"direction": "input", "action": "redact", "regex": "ref=([a-z]+);", "capture_group": 1}
  ]
}
```

The second rule changes `ref=example;` to `ref=[REDACTED];`. By default a custom regex selects the whole match. Only the integer `1` selects the first capturing group. Alternatives in which that group does not participate are skipped. A participating empty capture fails closed on enforcing redaction. Only literal rules accept `case_sensitive` and `join_messages`.

| `pii` selector | Text considered for matching |
| --- | --- |
| `email`, `china_mobile`, `us_ssn`, `ip_address` | Common ASCII email addresses, 11-digit mainland China mobile numbers, hyphenated US Social Security numbers and dotted-decimal IPv4 addresses |
| `china_id_card` | 18 characters with a valid check digit, including a final X or x |
| `bank_card` | 13–19 contiguous digits or selected space- or hyphen-separated groups, with a Luhn check. For a valid 4–4–4–4 number followed by a separated three-digit suffix, masking includes the suffix. |
| `api_key`, `jwt`, `private_key` | Selected token prefixes and lengths, three-part JWT-like strings and PEM private key blocks |

These are pattern checks using RE2/J and ASCII word boundaries where applicable. They can miss other formats and match synthetic values. Check digits cannot establish that a document or account exists. Use sample traffic to assess false positives and missed matches. Separate rules apply to each field and each inspection window. No detector reads binary audio or images.

For an input or both-direction literal rule, set `join_messages: true` or turn on **Match across messages**. In addition to checking individual fields, Clever joins the nonempty visible message text in the rule's effective input window with one newline between messages. A literal that crosses a message boundary must include that newline. The rule uses its existing case-sensitivity setting. Joined matches can block or redact. Redaction applies to the matched text inside each affected message and preserves the messages and their roles. Reasoning remains a separate field. Each joined window can contain up to 1,048,576 UTF-16 code units, including separators. An oversized window follows the policy's inspection-error behavior. Existing rules keep field-by-field matching, and only literal rules with an input direction can use this option.

### Reusable Chat guardrail bindings

Set `CLEVER_LLM_CHAT_GUARDRAIL_BINDINGS` to a JSON object in the environment or use `clever.llm.chat.guardrail.bindings` in `clever.properties`. This is operator-owned startup configuration. Deploy the same value to every serving replica and restart them to update it. A missing setting leaves the feature disabled. Malformed configuration prevents LLM startup without logging the rule text or examples. Upgrade the fleet before persisting new rule fields in the Chat policy API.

Each definition has a unique `id` and exactly one policy selected by `local`, `semantic` or [protocol-only `external`](#external-review-for-text-protocols). Bind the same definition to multiple selectors. The supported selectors are `deployment` (no `scope_id`), `model` (addressed model registration ID), `model_tag` (tag configured in the alias's primary routing tags), `team` (authenticated caller's team ID) and `caller` (registered caller ID, including verified OIDC bindings). A request header cannot supply a guardrail selector. Optional per-definition `exclude` entries use the same selectors except `deployment` and apply across all bindings of that definition.

Higher integer `priority` is considered first, with zero as the default. Equal priorities prefer caller, team, model or model tag, then deployment, with declaration order breaking remaining ties. A definition is evaluated once even when multiple bindings match. The alias's versioned local policy is also applied. Local enforcing rules in the selected policies evaluate against the same text before redaction so a blocking rule still takes precedence. Monitor matches leave traffic unchanged.

```json
{
  "definitions": [
    {
      "id": "mask-reference",
      "local": {
        "mode": "enforce",
        "rules": [{"direction": "both", "action": "redact", "regex": "(?i)ref-[0-9]{4}"}]
      }
    },
    {
      "id": "screen-topic",
      "semantic": {
        "mode": "enforce",
        "direction": "both",
        "embedding_model_id": "embedding-model-id",
        "deny_examples": ["Disallowed example text"],
        "allow_examples": ["Allowed support topic example"],
        "deny_threshold": 0.85,
        "allow_threshold": 0.85,
        "timeout_ms": 500,
        "input_fail_open": false,
        "output_fail_open": false
      }
    }
  ],
  "bindings": [
    {"guardrail_id": "mask-reference", "scope": "model_tag", "scope_id": "support"},
    {"guardrail_id": "mask-reference", "scope": "caller", "scope_id": "caller-id", "priority": 10},
    {"guardrail_id": "screen-topic", "scope": "team", "scope_id": "team-id"}
  ]
}
```

A semantic definition compares each nonblank inspected field with up to eight combined allow and deny examples. A deny score at or above its threshold blocks even if an allow example matches. When allow examples exist, every inspected field must meet the allow threshold for at least one example. Thresholds are cosine scores in `[0, 1]` and default to 0.85. Deny/allow checks produce a block or a monitor event because the score describes the whole field. Input windows use `all` by default and can select `latest_turn`.

For semantic screening and routing, a cosine threshold of `1` requires identical directions after reading the provider's coordinates as finite 32-bit floats. Positive rescaling and the sign of zero do not affect that comparison. If two directions differ, the score stays below one even when the dot product rounds up to one.

The examples and inspected text, after local redaction, are sent in one batch per definition and stage to an authorized OpenAI-compatible Embeddings alias in the caller's team or platform scope. This uses the caller's existing grants, quota and usage accounting. A semantic stage screens at most 16 text fields totaling 16,384 UTF-16 code units. Each definition has a 50–1,000 ms timeout, with a one-second aggregate deadline per stage inside the Chat request deadline. Enforcing input failures return HTTP 503 and output failures return HTTP 502 unless that stage explicitly enables fail-open. An enforcing SSE policy still uses the bounded full-output buffer. Monitor failures and fail-open decisions preserve content and make the result ineligible for cache admission. Input screening runs before both cache lookups and generation dispatch. Output screening runs before delivery and cache admission, including for cached replies.

The catalog limits configuration to 32 definitions, 128 bindings, 64 local rules, four semantic definitions and four external definitions across the deployment.

### Protocol and route guardrail bindings

Bindings with the existing model, tag, team, caller and deployment selectors apply to Chat Completions by default. Add a `surface` to apply that binding to another protocol. Use `messages` for Anthropic Messages, `responses` for OpenAI Responses, `gemini` for Gemini generate and stream actions, `completions` for legacy text completions, and `rerank` for the normalized rerank endpoint. Set a separate binding for each surface where the definition should apply. On these surfaces Clever checks projected text after request validation and authorization, before generation dispatch, and checks the projected successful response before delivery. Messages token counting has only an input check. Messages and Responses with these bindings bypass Headroom for the guarded request. A Gemini request with a protocol binding bypasses the Chat cache on the Gemini-to-Chat bridge. A protected legacy completion with numeric token IDs is unavailable for input inspection. Monitor rules allow the request to continue.

Media and job bindings use local rules. Bind each surface separately. Roll out support on every replica before enabling these bindings and remove them before a downgrade.

| Surface | Input | Output |
| --- | --- | --- |
| `speech` | Speech text and instructions | None |
| `image_generation`, `image_editing` | Prompt | None |
| `embeddings` | Text inputs. No token decoding | None |
| `batches`, `fine_tuning` | Validated job creation JSON, including metadata, before any provider file lookup | None |
| `audio_transcription`, `audio_translation` | Optional prompt only | Projected JSON transcript, plain text, SRT and VTT. Streaming transcription checks joined deltas, joined segments and the final transcript separately |

Set every rule on an input-only surface to `direction=input`. Enforcement buffers a bounded transcription stream until completion. An inspection failure in monitor mode leaves the response unchanged. No rule here reads file contents, filenames, image bytes, synthesized sound or embedding vectors. Job status, listing and cancellation remain separate operations.

For [WebSocket text inspection](llm-realtime-traffic.md#what-the-websocket-guardrails-inspect), bind `realtime` or `fun_asr` explicitly. Both accept local rules. Each check covers one complete reassembled message. Realtime checks the serialized text, including escaped views. Fun-ASR checks decoded commands and transcript text per task. Audio is outside the inspection boundary. Deploy the new version on every serving replica before adding either surface and remove those bindings before downgrading.

| Binding scope | Registration to use | Inspection |
| --- | --- | --- |
| `mcp_server` | Physical Gateway registration ID, on federated and direct MCP | Tool arguments, including plugin changes, and client-visible Tool result text and structured content. A direct call checks submitted arguments before live tool discovery. |
| `virtual_server` | Virtual Server registration ID | The same Tool phases for calls through that authorized Virtual Server, including projected local, A2A and gRPC tools. |
| `passthrough_route` | Passthrough alias registration ID | The body of the selected alias or mounted route before upstream dispatch and the successful response body before delivery. |

The last three selectors infer their surface. You can set `surface` explicitly to `mcp` or `passthrough` when binding by team or deployment. MCP matches the target team when that team is verified on the caller. Shared or cross-team calls evaluate the caller's verified teams. A team exclusion removes its matching context while other matching teams can still apply the definition. Passthrough uses the exact authenticated LLM scope, with the same model, tag and caller selectors as other LLM routes. Scope selection uses authorized records and caller grants.

```json
{
  "definitions": [{
    "id": "screen-sensitive-text",
    "local": {"mode":"enforce","rules":[{"direction":"both","action":"block","literal":"sensitive phrase"}]}
  }],
  "bindings": [
    {"guardrail_id":"screen-sensitive-text","scope":"mcp_server","scope_id":"gateway-id"},
    {"guardrail_id":"screen-sensitive-text","scope":"passthrough_route","scope_id":"route-id"},
    {"guardrail_id":"screen-sensitive-text","scope":"model","scope_id":"alias-id","surface":"responses"}
  ]
}
```

Protocol checks preserve the wire payload. A matching enforcing `redact` rule blocks delivery because these bindings cannot replace text in the payload. MCP and passthrough accept local policies. The normalized LLM surfaces also accept semantic definitions and use the caller's authorized embedding alias and per-stage failure settings. Message windows and `join_messages` are Chat features.

Passthrough checks strict UTF-8 JSON or plain text bodies. For SSE it recognizes Chat Completions, text completions, Messages, Responses and Gemini. Enforcement holds the stream and joins deltas for each logical text field before deciding. It returns HTTP 422 on a match or HTTP 502 when it cannot complete output inspection, before the client receives provider content. Uninspectable passthrough input returns HTTP 503 in enforce mode. Monitor mode forwards content and records matches or inspection errors. Limits are 1 MiB of wire bytes, 4,096 SSE events and 64 Ki UTF-16 units of projected text per phase. MCP reports an enforcing match as JSON-RPC `-32003` and an inspection error as `-32603`, with a phase and non-retryable guardrail code.

These bindings cover the documented text stages. Passthrough headers and queries, binary media, MCP methods other than `tools/call`, and asynchronous task and resource reads have separate contracts. Responses continuation checks the supplied request payload and delivered result. Referenced provider-side history is outside the projection. See the [OSS comparison](GUARDRAIL_OSS_COMPARISON.md).

### External review for text protocols

An operator can bind an `external` definition to one or more of `messages`, `responses`, `gemini`, `completions` and `rerank`. Include the surface explicitly. Each definition uses the [external screening service settings](#external-chat-screening-services) with `action=block` and all input messages. An alias's Chat policy remains separate. Do not enable both routes to a service unless it should receive both reviews.

Inject the complete setting through secret-managed deployment configuration on every replica. A credential in this startup JSON is separate from the encrypted alias credential. Keep it out of shared examples, diagnostics and version control. Remove the binding or rotate its service credential in the deployment configuration and restart every replica to apply the change.

```json
{
  "definitions": [{
    "id": "screen-messages",
    "external": {
      "backend": "custom",
      "endpoint": "https://screen.example.org/v1/review",
      "direction": "both",
      "mode": "enforce",
      "action": "block",
      "timeout_ms": 1000,
      "fail_open": false,
      "output_fail_open": false,
      "credential": "REPLACE_ME"
    }
  }],
  "bindings": [{"guardrail_id": "screen-messages", "scope": "deployment", "surface": "messages"}]
}
```

The inspector receives the selected text, including relevant tool text, even in monitor mode. Local and semantic checks run first. Allow up to 16 nonempty fields totalling 16,384 UTF-16 units per inspection. Enforcing output review buffers the stream and checks the joined text before releasing any content. A block or requested rewrite with changed text stops delivery. Invalid service responses and timeouts use the configured failure policy for the direction. The optional custom `include_model` flag shares the addressed alias. See the [wire contract](llm-aisix-custom-guardrail.md#operator-service-contract).

### Exact Chat response cache

Requests can send `Cache-Control: no-cache` to skip exact and semantic reads and refresh eligible entries with the new result. `Cache-Control: no-store` permits both reads and skips writes. Sending both skips both reads and writes, including the embedding probe. An eligible request that skips reads returns `x-clever-cache: bypass` after successful inference.

Separate directives with commas. Invalid directive names, invalid unquoted arguments, malformed quoting and arguments on `no-cache` or `no-store` cause a [bypass of both cache layers](llm-aisix-cache-matrix.md). For example, `Cache-Control: no-cache no-store` skips reads, embedding probes and writes. Quoted extension values may contain commas.

For Chat Completions, set `clever.llm.cache.debug.headers=true` or `CLEVER_LLM_CACHE_DEBUG_HEADERS=true` at startup on each replica to expose cache diagnostics to callers. Leave it off (the default) if similarity scores are sensitive. The setting applies to both memory and shared caches. It does not enable caching or change request eligibility.

| Eligible request | `x-clever-cache` with diagnostics on | `x-clever-cache-layer` | `x-clever-cache-similarity` |
| --- | --- | --- | --- |
| Exact hit | `hit` | `exact` | absent |
| Semantic hit | `semantic-hit` | `semantic` | cosine score rounded to four decimal places, e.g. `0.9988` |
| Reads allowed, fresh completion | `miss` | absent | absent |
| Reads disabled by `no-cache` | `bypass` | absent | absent |

A miss means the gateway served a fresh completion. It can occur with `no-store` or during a cache outage and gives no assurance that a write succeeded. With diagnostics off, the layer and score are omitted. The status still identifies hits and bypasses, and reports a miss only after a successful shared write.

A positive `cache_ttl_seconds` from 1 to 604,800 (seven days) opts the alias into exact response reuse. Upgrade every serving replica before setting a TTL above 3,600 seconds; older releases reject those stored policies. Before rolling back to an older release, lower every affected policy to at most 3,600 seconds and confirm all replicas have observed the update. The subset is non-streaming, single-choice Chat with plain string message content and ordered failover. Requests carrying a session routing header, tools, media, reasoning controls or `json_schema` structured output use the provider path. By default an eligible completion must have a normal `stop` finish and a nonempty plain assistant message. Errors, filtered or interrupted completions, and requests or results that match a guardrail or encounter inspection errors are excluded.

Exact caching for plain-string history is unchanged. Text-only content block arrays need an independent startup opt-in. Set `clever.llm.cache.exact.text.blocks=true` or the environment variable `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true` on every replica (default `false`). It requires a positive exact TTL and covers a nonblank single prompt or a role-labelled and escaped transcript of at most 1,024 UTF-16 units. The original canonical request fingerprint preserves block order and boundaries. The setting alone does not trigger embeddings. The existing `semantic_cache.include_history` path is unchanged even when this flag is false. Turning the flag off does not purge stored rows.

Exact caching for `response_format.type=json_object` needs its own startup opt-in. Set `clever.llm.cache.exact.json.object=true` or the environment variable `CLEVER_LLM_CACHE_EXACT_JSON_OBJECT=true` on every replica (default `false`). A positive exact TTL is required. Plain string prompts qualify with the JSON option alone. Text-only block arrays must also meet the bounds above and have `CLEVER_LLM_CACHE_EXACT_TEXT_BLOCKS=true`. The semantic `include_history` option cannot substitute for this setting. Only non-streaming, single-choice requests without tools or media qualify. The response format must contain only `{"type":"json_object"}`. Memory and JDBC use exact matching without embeddings. Only a completion whose assistant content is exactly one valid JSON object with a normal `stop` finish is stored. That content is checked again before a replayed hit is served. No schema is applied to the object. Exact JSON keys include eligible Vertex Gemini and OpenAI-compatible targets and their provider versions. A change to either registration invalidates reuse. JSON Schema requests bypass the cache.

For exact reuse of additional text outcomes, set `clever.llm.cache.exact.extended.text=true` or `CLEVER_LLM_CACHE_EXACT_EXTENDED_TEXT=true` on each replica at startup. The default is `false`. A positive TTL and caller scope are required. Three more single-choice replies qualify for the **exact** cache only. A `stop` may carry the empty string or an explicit null `content` with a nonblank `refusal`. A `length` finish must carry nonblank text. The same reply and finish reason are replayed, so a caller can receive a cached refusal or an incomplete answer until the entry expires. These outcomes never provide a semantic vector, even if an embedding was obtained for the lookup. Whitespace-only text, refusals mixed with text, filtered results and tool calls remain excluded. Team-scoped and JSON-object requests retain their original checks. The switch selects a distinct exact-key partition for eligible caller text. Switching back can expose unexpired entries from the earlier partition again. Purge the alias when changing policy if those entries should no longer be reachable.

The cache fingerprints the full validated request, ignoring object-member order and preserving array order and option values. The fingerprint includes the team, alias, authorized target registrations and revisions, and policy version. The default caller partition uses the local caller token ID, or the verified OIDC issuer and subject together with their bound caller ID. Team scope replaces that caller partition with the alias's team. The default memory cache holds at most 512 entries and 16 MiB of response data per JVM. Both backends accept up to 256 KiB per response and expire entries from insertion. Restarting a replica clears its memory cache. Policy and model or target revisions make the old key unreachable, and the gateway checks current grants and policy again before serving a hit. To purge both exact and semantic results for an alias across replicas, call `POST /teams/{team}/llm/models/{id}/chat-policy/cache/purge` with the current Chat policy version in `{"version":2}` and a credential with `llm.manage` in that scope. Use `/llm/models/{id}/chat-policy/cache/purge` for platform models. The operation advances the policy version while retaining its settings. A stale version returns HTTP 409. Entries under the prior version become inaccessible and expire on their existing TTL.

A hit carries `x-clever-cache: hit`, a fresh completion ID and timestamp, and its own `x-clever-request-id`. Its Chat `usage` field still describes the original completion. A hit skips generation usage, spend and quota charges. An active semantic guardrail still meters its authorized embedding calls. The reply itself remains HTTP `no-store`. Output guardrails still run before delivery on a hit.

### Share response cache entries through PostgreSQL or MySQL

Cache TTL defaults to zero. With a positive TTL, the default `cache_backend: "auto"` shares eligible exact replies and, if configured, their semantic vectors through the deployment's existing PostgreSQL or MySQL database. Replicas use the same database. H2 uses process-local caching in automatic mode. Select `memory` for process-local caching or `shared` to require a shared backend. Omitting the field preserves the saved setting. Existing Redis policies migrate to `auto` and warm the replacement cache with fresh traffic.

The shared backend stores exact replies and their optional vectors together in up to 1,024 slots. A slot collision can evict an entry. The JVM scores at most 32 live candidates in the request's semantic partition using cosine similarity, with up to 3,072 coordinates per entry. Shared hits require no vector database extension. When writes are allowed, a semantic hit can also populate an exact entry for the new request with the original expiry. Expired rows are ignored, then removed by periodic background cleanup. A failed cache lookup counts as a miss. If only the optional copy to the exact cache fails, the gateway can still serve the semantic hit after checking that the caller, route and policy remain eligible.

Cache SQL is specific to eligible, enabled Chat caching. Existing authorization, routing, usage and other store operations follow their respective data-plane contracts.

By default a cache entry is reusable only by the same caller (`cache_scope: "caller"`), added by LLM schema migration 49. Set `cache_scope: "team"` to opt into exact and semantic reuse across the alias's authorized team through the management API only. Team entries stay disjoint from caller-scoped entries.

Omitting `cache_scope` on `PUT` preserves the current setting and an explicit `caller` restores per-caller isolation. Any other value returns HTTP 400. Team entries stay partitioned by route revision and Chat policy, and current grants, authorization and guardrails are rechecked before reuse. Team scope can share a sensitive reply with teammates on different prompts, so enable it only for trusted teammates.

### Presidio pipeline

After upgrading every replica, select **Presidio Analyzer and Anonymizer** in Chat policy to opt into `presidio_pipeline`. Keep the existing analyzer-only policy if the gateway should mask text locally. Example of an `external_guardrails` value for a Chat policy update with the current version, `guardrails` and `cache_ttl_seconds` supplied separately.

```json
{
  "backend": "presidio_pipeline",
  "mode": "enforce",
  "direction": "both",
  "action": "redact",
  "timeout_ms": 2000,
  "fail_open": false,
  "output_fail_open": false,
  "presidio": {
    "analyzer_url": "https://review.example.org/analyzer",
    "anonymizer_url": "https://review.example.org/anonymizer",
    "language": "en",
    "operator": "replace",
    "default_action": "mask",
    "score_threshold": 0.75,
    "entities": [{"type": "PERSON"}, {"type": "EMAIL_ADDRESS", "action": "block"}]
  }
}
```

The gateway sends each selected nonblank field to the first base URL plus `/analyze`. An empty or omitted list permits all recognizers. Otherwise supply up to 32 distinct uppercase names. The optional score threshold is sent to the analyzer. The gateway handles every reported match. It checks the entity, score and Unicode code point offsets before masking. A blocking entity stops inspection before anonymization. The top-level `block` action takes precedence over entity rules. In monitor mode inspection records outcomes and leaves the text unchanged.

For `redact`, only matching fields and the normalized findings go to the second base URL plus `/anonymize`. Both destinations must be trusted to receive the original matching text. Use `replace` (default), `mask` (asterisks covering at least the longest match), `hash` (SHA-256) or `redact` (removal). The default entity action is `mask` and the default language is `en`. Unchanged, empty or oversized replacement text, or text still containing any complete original match, is blocked in enforce mode. This conservative check can also reject a coincidental match. Rewritten content is subject to local checks and cannot supply a reusable raw response. Stream fragments are joined for inspection before delivery.

The optional write-only `credential` is a shared bearer. Both HTTPS base URLs must have the same host and effective port to use it. If either destination changes, explicitly clear the stored credential with JSON null or provide a replacement. Each phase shares one 50–5000 ms deadline across its calls, without retries. Each inspection is limited to 16 fields, 16,384 UTF-16 units in total, 128 findings per field and 64 KiB per service reply. A remote failure after a finding cannot bypass enforcement through `fail_open` or `output_fail_open`. Cancellation and authorization failures never grant permission. Controlled tests use synthetic analyzer and anonymizer responses. Verify the service versions and operator configuration in your environment before enabling this integration.

### External content safety with Presidio

Open **Chat policy → External guardrails** and select the direction, mode and action for a Microsoft Presidio Analyzer service. Set the full HTTP(S) URL ending in `/analyze`, the Analyzer language, 1–32 entity names and a timeout from 50 to 2,000 milliseconds. The endpoint uses Clever's upstream target policy on configuration and dispatch. Configure TLS for off-host traffic and allow the specific host if it resolves to a private network. [Microsoft Presidio Analyzer](https://microsoft.github.io/presidio/analyzer/)

Set `external_guardrails` on the existing Chat policy `PUT` to configure the inspector. The optional `credential` is a write-only bearer token for the Analyzer's authenticated proxy. Clever encrypts it in storage. Omit `credential` to retain it, send a new value to rotate it, or send `null` to clear it. Changing an authenticated endpoint requires an explicit token or `null`. Reads show `has_credential`. Set `external_guardrails` to `null` to disable the inspector and clear its token.

For Chat input, **Presidio input window** sets `external_guardrails.input_messages` independently of local and semantic rules. Omitting it or choosing `all` sends all applicable input text. Use `latest_turn` to send only current-turn text, including tool results and trailing assistant prefill. Earlier answered history and system/developer instructions bypass Presidio inspection and redaction. Output checks still cover the complete generated answer, including streamed text. Rerank queries and documents have no conversation history and remain fully in scope. Upgrade all serving replicas before enabling `latest_turn`. Older replicas reject the new field, so Clever omits it when storing or returning `all`.

```json
{
  "version": 0,
  "guardrails": null,
  "cache_ttl_seconds": 60,
  "external_guardrails": {
    "endpoint": "https://moderation.example.com/analyze",
    "direction": "both",
    "mode": "enforce",
    "action": "redact",
    "language": "en",
    "entities": ["EMAIL_ADDRESS", "PHONE_NUMBER"],
    "timeout_ms": 400
  }
}
```

The inspector receives only the projected Chat text, configured language and entity names, one text field per HTTP call. The local guardrail runs first. Enable external inspection only where those text fields may be sent to the configured service. The inspector receives no caller token, tenant metadata, media URL, tool argument or schema. Clever logs the decision and phase without recording submitted text, raw inspector responses or credentials. The external service controls its own handling and retention of the text it receives.

An empty result allows the text. Valid spans trigger the configured block or redaction, with Unicode code-point offsets mapped to the original text. In monitor mode, matches and failures are recorded and traffic continues. In enforce mode, timeout, invalid response, or inspection limit violations return `guardrail_unavailable`. One phase deadline covers endpoint resolution, egress authorization and the full HTTP exchange within the Chat deadline. Each replica allows up to 16 in-flight phases. A phase accepts up to 16 text fields and 16,384 UTF-16 units in total, with up to 64 KiB per response and 128 spans per field. Enforced SSE holds content until inspection completes. Monitor SSE forwards content as it arrives and checks the collected text before its terminal marker. Cache lookups run after the input checks, and cached results pass through the output checks again.

### OpenAI Moderation for input text

For the original input-only configuration, choose **OpenAI Moderation** under **Chat policy → External guardrails**. The gateway sends bounded, selected input text to the fixed HTTPS `/v1/moderations` endpoint at `api.openai.com` with `omni-moderation-latest`. Configure a separate OpenAI API credential. The gateway encrypts it in storage and omits it from responses. The inspector uses each result's `flagged` boolean. In enforce mode, flagged input returns HTTP 422 with `guardrail_blocked` before inference. Monitor mode records the finding and allows the request. [OpenAI Moderation](https://developers.openai.com/api/docs/guides/moderation) · [AISIX implementation](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-guardrails/src/openai_moderation.rs)

By default, all projected input text goes to this external service. Set `external_guardrails.input_messages` to `latest_turn` to exclude older history and system or developer instructions. Those excluded fields receive no moderation from this check. Enabling this backend replaces the Presidio inspector for this alias. In this configuration it checks only input text.

Set the timeout between 50 and 2,000 milliseconds. Enforce mode defaults to HTTP 503 when inspection fails. Setting `fail_open` to true allows an authorized request to continue if the remote call fails. Authorization or policy invalidation still stops dispatch, and invalid or oversized local input remains subject to enforce mode. This configuration uses the provider flag. For a configurable service and output checks, see below.

```json
{
  "version": 0,
  "guardrails": null,
  "cache_ttl_seconds": 0,
  "external_guardrails": {
    "backend": "openai_moderation",
    "direction": "input",
    "mode": "enforce",
    "action": "block",
    "timeout_ms": 800,
    "fail_open": false,
    "credential": "YOUR_OPENAI_API_KEY"
  }
}
```

Omit `credential` in an update to keep the current OpenAI Moderation credential. Provide a new key to switch from another inspection service. Set `external_guardrails` to `null` to disable inspection and remove its credential.

#### Configure a Moderation service and output checks

After upgrading every replica, select **Configure Moderation service and output checks** or add a `moderation` object under `external_guardrails`. This changes the payload even with the default endpoint and model. Enter a separate credential when switching modes or changing the destination. Confirm the operator, data retention policy and approved content before enabling an external service.

```json
{
  "backend": "openai_moderation",
  "direction": "both",
  "mode": "enforce",
  "action": "block",
  "input_messages": "latest_turn",
  "timeout_ms": 1500,
  "fail_open": false,
  "output_fail_open": false,
  "moderation": {
    "endpoint": "https://api.openai.com/v1",
    "model": "omni-moderation-latest",
    "category_thresholds": {"violence": 0.65}
  }
}
```

Supply `credential` separately in this same object on first save. The example threshold illustrates the wire format. Calibrate any cutoff on representative data. The endpoint is an HTTPS base URL without credentials, query or fragment. Clever appends `/moderations`, checks custom destinations when saving and validates the target before each call. Keep the defaults by omitting `endpoint` and `model`. The timeout range in this mode is 50–5,000 ms.

- Choose `input`, `output` or `both` on Chat. For each enabled direction the inspector joins selected fields with newlines into a single input string. Output can include cached answers and tool arguments. Monitor also sends this content. No images or audio are sent by this text inspector.
- With no thresholds, the single result's boolean `flagged` determines the verdict. With one to 32 thresholds, only the listed scores count. A score greater than or equal to its threshold in [0, 1] blocks in enforce mode. A positive finding takes precedence over other missing scores. An incomplete result without a positive finding counts as service failure.
- `fail_open` governs input and `output_fail_open` governs output. Both default to false. A finding returns HTTP 422 for buffered Chat. A service failure returns 503 on input or 502 on output. A blocked or unavailable enforced stream ends with an error instead of the withheld content and a successful `[DONE]`. Monitor records the verdict and can deliver streamed content before inspection completes.

<a id="lakera-guard-for-input-text"></a>

### Lakera Guard for Chat input and output

Upgrade every serving replica before choosing **Lakera Guard** under **Chat policy → External guardrails**. This replaces the previous external inspector on that alias. Enter a separate Lakera API key. Clever encrypts it in storage and returns only `has_credential`. To keep the key, keep the same Lakera project and HTTPS base when updating this model. Switching to Lakera, changing the project or moving to a different base requires an explicit replacement key. To remove the key and policy before downgrading, set `external_guardrails` to `null` on the current version.

By default Clever posts to `https://api.lakera.ai/v2/guard`. To select a trusted alternative, set **Lakera HTTPS base URL** (`lakera_base_url`) to an allowed HTTPS origin, optionally with a path prefix. For example, `https://review.example.org/team` sends requests to `https://review.example.org/team/v2/guard`. The service receives the key and selected text. Do not supply credentials, query, fragment, encoded path segments or the final `/v2/guard` suffix. A single trailing slash is removed. Omit the field to restore the default. An empty string or JSON null in the API is invalid. Returning from a different base requires a new key. The 50–2,000 ms inspection timeout still applies.

The optional **Lakera project ID** selects the [policy used for screening](https://docs.lakera.ai/docs/quickstart) for both directions. Leave it blank in the console to use the default policy. Clever accepts `project-` followed by 1–120 ASCII letters, digits, underscores or hyphens. This is a Clever input limit. IDs are case-sensitive and visible in management responses. Never enter a key in this field. Only use a project you are authorized to access. Saving the policy does not test access with Lakera.

| Chat policy update | Result |
| --- | --- |
| Omit `external_guardrails` | Keep the existing inspector, project and key. |
| Supply a Lakera object with the same `project_id` and base URL | Omit `credential` to retain the key, or send a replacement. |
| Change `project_id`, including a case change | Send the key for the new project in `credential`. Changing the project in the console clears any unsaved key. |
| Supply a Lakera object without `project_id` | Use the default policy. Returning from an explicit project requires a replacement key. An empty string or JSON null is invalid. |

Choose which Chat text may leave the gateway. Each enabled direction sends one request per nonempty inspection to [Lakera Guard](https://docs.lakera.ai/api-reference/lakera-api/guard/screen-content) at the selected destination, even in monitor mode. The two checks use separate calls. Use `action=block` to check the joined message.

| `direction` | Text sent and timing | Optional failure settings |
| --- | --- | --- |
| `input` | Selected input fields as `user` before cache lookup or inference. Existing input policies keep their behavior. | `fail_open` |
| `output` | Reply text as `assistant`, including reasoning, refusal and tool argument text when present. Cached replies are checked again. Omit `input_messages` and `fail_open`. | `output_fail_open` |
| `both` | An input check followed by a separate output check. | `fail_open` for input and `output_fail_open` for output |

For blocking, Clever joins projected fields with newlines. The input window defaults to `all`. Selecting `latest_turn` skips answered history and system/developer instructions on input only. A check accepts up to 16 fields and 16,384 UTF-16 units including separators. Each check has a 50–2,000 ms timeout within the request deadline and a 64 KiB verdict limit. The endpoint is fixed.

To mask personal information, choose **Mask identified personal data** or send both `action=redact` and `mask_pii=true`. Omit `mask_pii` for a blocking policy. Masking sends each selected field as a separate message in one request and requests a detector breakdown and offsets. This changes the field boundaries seen by Lakera. A flag can be masked only if every detected type is `pii/*` and each type has valid, non-overlapping Unicode code point ranges. At most 128 findings and 128 detector entries are accepted. A mask replaces the range with a marker such as `[MASKED EMAIL]`. Mixed findings, ambiguous offsets or matches in a structured or tool field block delivery in enforce mode.

**Check the selected [Lakera policy for each enabled role](https://docs.lakera.ai/docs/policies/saas-policies).** Lakera [Detect mode](https://docs.lakera.ai/docs/quickstart) returns `flagged=false` even for detections. Set both services to enforce to block a true boolean `flagged`. For JSON replies this returns HTTP 422. A failed remote check, including a malformed verdict, blocks by default with HTTP 503 for input or 502 for output. Enable a failure switch only if authorized traffic in that direction may continue after a service failure. Neither switch overrides a positive verdict, a local size limit, or failed authorization or policy checks. A bypassed output cannot populate the cache.

For streamed output, Clever's enforce mode buffers up to 1 MiB and 4,096 frames before release. The smaller inspection text limit still applies. A blocked or unavailable stream returns a terminal error event without the held text. Monitor mode alone forwards fragments immediately and inspects the assembled text at completion. It cannot retract delivered text. A blocked output may already have incurred provider costs.

For a new policy, send this body to `PUT /teams/{team}/llm/models/{model}/chat-policy`. For an update, use the current revision and preserve any other settings you need.

```json
{
  "version": 0,
  "guardrails": null,
  "cache_ttl_seconds": 0,
  "external_guardrails": {
    "backend": "lakera",
    "project_id": "project-Example42",
    "direction": "both",
    "mode": "enforce",
    "action": "block",
    "timeout_ms": 1000,
    "fail_open": false,
    "output_fail_open": false,
    "credential": "YOUR_LAKERA_API_KEY"
  }
}
```

### External Chat screening services

Choose one inspection service per Chat alias under **Chat policy → External guardrails**. Upgrade every serving replica before enabling a new backend. Before downgrading, remove the new settings while the upgraded version can still load them. No schema change is needed. A model provider and an inspector use separate credentials.

Use the current policy version when writing `external_guardrails`. Preserve the other fields you need. Omit the entire object to leave the inspector unchanged, set it to `null` to disable it and clear the credential, or omit `credential` within the same binding to retain the encrypted key. A change of backend, endpoint, region, Bedrock guardrail ID or version, or Lakera project requires a replacement key. The API exposes `has_credential` on reads.

| `backend` | Required destination and authentication | Policy and call behavior |
|---|---|---|
| `azure_content_safety` | Set `endpoint` to `https://<resource>.cognitiveservices.azure.com` and use a separate subscription key. | Prompt Shield checks the joined text as a user prompt with an empty documents array. Any detected attack blocks. |
| `azure_content_safety_text_moderation` | Use the same resource URL form and a key issued for the resource. | Text Moderation checks user messages by default. Set `text_source` to `concatenate_all_content` to include every selected role. Output checks include the assistant text. |
| `bedrock` | Set `region`, `guardrail_id` and `guardrail_version` (a positive numeric string or `DRAFT`). Supply a Bedrock bearer key or a serialized key object. | Sends one ApplyGuardrail request with the direction and one text block per segment. With `action=redact`, only fully attributed anonymization with aligned output can replace text. All other interventions block. |
| `aliyun_text_moderation` | Set `region` such as `cn-shanghai` and supply a serialized key object. | TextModerationPlus selects the query or response service. `risk_level_threshold` accepts `low`, `medium` or `high` and defaults to `high`. At or above threshold the verdict blocks. |
| `aliyun_ai_guardrail` | Set `region` and supply a serialized key object. | MultiModalGuard defaults to `service_level=pro`, with `basic` also available. A mask blocks unless redaction is enabled and a single segment in one chunk has a consistent sensitive-data replacement. |
| `custom` | Set a canonical absolute HTTPS `endpoint` and a separate bearer credential for an operator-run screening service. Set `include_model` to true only if the service needs the requested model alias. | The [content hook contract](llm-aisix-custom-guardrail.md#operator-service-contract) defines allow, block and per-segment rewrite. A trusted service may see and replace sensitive text. |

Enter a serialized key object as text in the credential box, for example `{"access_key_id":"EXAMPLE12345","secret_access_key":"REPLACE_ME"}`. In JSON API requests, encode this as a string. Bedrock signing also accepts a `session_token` field. Rotate temporary keys before expiry. No inspector discovers ambient cloud credentials. Keep credentials out of URLs, examples, shell history and logs.

For Azure Text Moderation choose one or more of `Hate`, `Sexual`, `SelfHarm`, `Violence`. The default is all four. Set `output_type` to `FourSeverityLevels` (default) or `EightSeverityLevels`. Severity thresholds are integers from 0 through 7. The default is 2. A match at or above the effective threshold blocks. `severity_threshold_by_category` may only override selected categories. Any `blocklistsMatch` entry blocks. Supply up to 32 distinct `blocklist_names` and optionally enable `halt_on_blocklist_hit` to request early termination at the service.

For example, the following value of `external_guardrails` checks user input and assistant output, including cached output.

```json
{
  "backend": "azure_content_safety_text_moderation",
  "endpoint": "https://example.cognitiveservices.azure.com",
  "direction": "both",
  "mode": "enforce",
  "action": "block",
  "timeout_ms": 1500,
  "categories": ["Hate", "Violence"],
  "severity_threshold": 4,
  "severity_threshold_by_category": {"Hate": 2},
  "fail_open": false,
  "output_fail_open": false,
  "credential": "REPLACE_ME"
}
```

**Processing order and limits**

- Set `direction` to `input`, `output` or `both`. `input_messages` defaults to `all`. `latest_turn` skips answered turns and system/developer instructions on input. Omit input options for output-only checks and output options for input-only checks. Monitor mode still sends text to the selected service. An enforcing input check runs before cache lookup and model dispatch. An enforcing output check runs before delivery, including cache hits. Tool arguments, reasoning and other selected text may leave the gateway. Inspect the [provider comparison](llm-aisix-external-guardrails.md) before enabling a service.
- Each new service uses a single 50–5,000 ms budget per direction within the request deadline. The gateway limits inspection to 16 simultaneous operations per inspector, 16 fields, 16,384 UTF-16 units of selected text, and 64 KiB per HTTP reply. Calls do not retry. Long Azure messages use 10,000-code-point chunks with a 256-point overlap. Aliyun uses 2,000 and 128 respectively. One request can therefore incur several billed calls. Overlap cannot guarantee detection across every boundary.
- In enforce mode a block returns HTTP 422 before streaming. Authorized service failures default to HTTP 503 on input or 502 on output. Enable `fail_open` or `output_fail_open` only if bypass on a remote failure is acceptable in that direction. Local limits, disallowed destinations and authorization failures remain enforced. A positive block remains a block. Enforced streams hold at most 1 MiB and 4,096 frames. Rejection returns a terminal error event without the withheld answer. Monitor mode delivers progressively and cannot retract delivered text.
- Choose `action=block` unless the service and text field support safe replacements. In enforce mode an unsafe rewrite blocks. Replacements are checked again against local and semantic policies, with the remaining deadline. The gateway never submits a replacement recursively to the same hook. Rewritten replies are excluded from caching.

### Semantic Chat response caching

An eligible semantic hit can populate the exact layer for the paraphrased request. The copy keeps the original deadline. Requests with `Cache-Control: no-store` skip this write. The gateway checks authorization and request cancellation again after the copy attempt, even if it failed. A revoked caller cannot receive the cached text once the gateway observes that revocation. An aborted request cannot finish as a hit. See the [two-gateway checks](llm-replica-contract.md).

In memory, a reply and its vector share one expiry deadline. Replacing, expiring or evicting a reply removes its vector. If the closest reply is gone, another live candidate in the same partition can still qualify at the configured threshold. An exact refresh without a new embedding cannot reuse the previous vector. A concurrent refresh also prevents an earlier hit from populating the paraphrase key with an obsolete reply.

Keep a positive exact cache TTL and enable **Semantic cache** in the same Chat policy. Set `semantic_cache` to `{"embedding_model_id":"<same-scope-embedding-alias-id>","threshold":0.98}`. The embedding alias must have the Embeddings capability. The caller needs a current grant for it in the same scope, in addition to the Chat alias. Clever uses that alias's primary OpenAI-compatible `openai` target for one optional lookup. Provider eligibility, credentials, quota and spend checks are the same as for a normal embedding attempt. Set `semantic_cache` to `null` to disable semantic reuse. Setting the exact TTL to zero also clears semantic settings.

Exact reuse is checked first. By default, semantic lookup accepts a single nonblank plain-text user message of up to 1,024 UTF-16 units. Set `semantic_cache.include_history` to `true` to opt into eligible conversation histories and text-only content block arrays. Text blocks are concatenated for embedding and share the existing 1,024-unit limit. This sends the checked conversation text, including system and developer instructions and prior assistant messages, to the configured embedding target. Do not enable it unless that service may receive the full history. Multi-message inputs encode roles and message boundaries, and the resulting transcript must fit the same 1,024-unit limit. Media, tools and unsupported message fields still bypass semantic reuse. Matching requires the same message role sequence, alias, output options and current Chat policy, Chat target and embedding target revisions, plus the same scope partition — the caller under caller scope or the team under team scope. Choose a cosine threshold from 0.95 to 1.0 and calibrate it using prompts representative of the application.

By default, a single user message is embedded as plain text. To use the same role format as a conversation, set `semantic_cache.include_user_role` to `true`. For example, the embedding input for `hello` becomes `user: hello\n`, with a final line feed. Within the content, backslashes are doubled and each line feed is escaped as the two characters `\n`. The formatted string must fit the same 1,024 UTF-16 units, leaving 1,017 for content after escaping. Longer inputs skip the semantic lookup. The Chat provider still receives the original message.

This setting leaves history and text-block eligibility under `include_history`. It can change cosine scores, so retest the threshold on representative prompts. Saving the policy advances its version and makes previous exact and semantic entries unreachable.

Upgrade all serving replicas before enabling either `include_history` or `include_user_role`. Older releases reject unknown fields. Disable the unsupported settings before rolling back and confirm every replica has observed the update.

The optional lookup and final embedding revision check share up to one second of work time and reserve the final 100 ms of the Chat request budget for normal inference. Output guardrails use their own budget within the same Chat deadline. A missing grant, rejected quota, timeout, invalid vector, unavailable provider or saturated lookup capacity falls through to Chat. Each replica keeps up to 256 normalized vectors of 1–3,072 dimensions, with at most 32 per scope partition (caller or team) and configuration partition. Entries share the exact cache TTL. Dimension changes remove older vectors in the partition. Only an eligible provider completion that passed output inspection can seed a vector.

A semantic hit carries `x-clever-cache: semantic-hit` and a fresh completion ID and timestamp. Its response `usage` describes the reused completion. Diagnostics report any admitted embedding lookup as the first attempt, and a hit skips the Chat provider attempt. The returned content passes the current output guardrails before delivery. Both cache layers follow the `cache_backend` setting, and `auto` uses the shared PostgreSQL or MySQL backend whenever one is available.

### Semantic model routing

Use **Chat policy → Semantic routing** to select one target for `/v1/chat/completions` by comparing the latest user text with examples. Add one to eight examples of at most 512 UTF-16 units, choose a cosine threshold from 0 to 1, and set a default provider. The example and default providers must already belong to this alias's primary or fallback registrations. Configure the stable ID of an OpenAI-compatible Embeddings alias in the same scope. The embedding lookup requires a current caller grant for the Embeddings alias. A missing grant follows the configured lookup failure mode. [AISIX semantic routing](https://docs.api7.ai/ai-gateway/routing/semantic-routing)

Set `semantic_routing` on the versioned Chat policy `PUT`. Omit it to retain the configuration or send `null` to clear it.

```json
{
  "version": 0,
  "guardrails": null,
  "cache_ttl_seconds": 0,
  "semantic_routing": {
    "embedding_model_id": "<embedding-alias-id>",
    "threshold": 0.85,
    "default_provider_id": "<general-provider-id>",
    "failure_mode": "default",
    "examples": [{"text": "Explain a database query plan", "provider_id": "<expert-provider-id>"}]
  }
}
```

Use **Example similarity threshold** to override the policy threshold for an individual example. Set `examples[].threshold` to a number from 0 to 1 or omit it to inherit the policy value. To set one minimum for several examples of the same provider, enter that minimum on each example. The gateway compares the highest qualifying score for each eligible provider. If two qualifying scores tie, the earlier example wins.

The gateway checks Chat input first and sends one batched embedding request with the latest user text and the configured examples. The lookup uses up to one second and leaves a 100 ms reserve within the request deadline. The best eligible example at or above the threshold wins, with ties resolved by example order. A below-threshold comparison uses the default. Missing, oversized or media-bearing latest user content also uses the default. The `default` failure mode uses the configured default when the embedding route or result is unavailable. The `error` mode returns HTTP 503 with `semantic_routing_unavailable`. A required but unavailable default returns `semantic_routing_target_unavailable`.

The selected Chat provider is the only candidate for this request. Its existing safe same-target retry policy still applies. The embedding and Chat attempts have independent authorization, quotas, and usage entries under the same request ID. Chat response caches are bypassed while semantic routing is active.

#### Keep a successful semantic selection for a session

To use the same provider on later Chat turns, turn on **Keep the selected provider for this session**. The setting is off by default. Both embedding and native classifier policies accept this member inside `semantic_routing`.

```json
{"session_affinity": {"enabled": true, "ttl_seconds": 3600}}
```

Send one `X-Clever-Session-ID` or `X-Aisix-Session-ID` per request. Choose 1–128 case-sensitive ASCII letters, digits or `._~-` and avoid personal data. A missing header uses ordinary semantic routing. With affinity enabled, duplicate or invalid IDs return HTTP 400 before model dispatch. Chat requests marked `X-Claude-Code-Request-Class: auxiliary` can follow an existing selection but cannot create one.

The gateway remembers a matched provider after a successful buffered reply or after a complete stream with `[DONE]`. A default fallback, failed dispatch, rejected reply or interrupted stream cannot establish a selection. Concurrent first turns can reach different providers. The first successful completion controls later turns. A successful reuse renews the idle timeout, which accepts 60–604800 seconds and defaults to 3600.

The choice belongs to the caller, Chat alias and policy revision. Reuse checks the authorized embedding or classifier registration and the current Chat candidate, including routing tags and health. An invalid selection returns to ordinary lookup within the same deadline. On a hit the gateway skips the routing lookup even for a long follow-up turn. Normal input and output guards, Chat permissions, quotas and usage still apply. A hit incurs no embedding or classifier attempt. The map holds up to 4096 entries per gateway instance, uses a digest of the session identifier and retains no message text. Eviction and restart discard choices. Use a fresh session ID to start a new choice.

### Native semantic classifiers

Create a provider with adapter `google` at `https://generativelanguage.googleapis.com/v1beta`, or with adapter `typesafe` at `https://api.typesafe.ai`. Register a **Semantic classifier** alias with upstream model `gemini-decision-1` or a Jev model such as `jev-latest`. Grant callers access to that classifier alias and to the Chat alias. In the Chat policy, select **Semantic routing** and choose the classifier backend. Configure the default provider and route descriptions using providers already registered on the Chat alias.

The versioned Chat policy accepts a `semantic_routing` object with `default_provider_id`, `failure_mode`, `classifier` and `routes`. The classifier object takes `type` of `gemini_decision` or `jev`, `model_id`, optional `min_confidence` defaulting to 0.5, and optional `timeout_ms` defaulting to 3,000 milliseconds. Add two to eight Gemini routes or one to eight Jev routes. Each route has a unique `name`, a `description` of up to 512 UTF-16 units, and a `provider_id` from the Chat alias. For embedding similarity, use the embedding fields described above.

The classifier receives only the latest user text of up to 1,024 UTF-16 units and descriptions of eligible routes. Routing tags and provider eligibility are applied first. With no eligible route or usable text, the configured default applies if it is eligible. Low confidence also selects the default. A denied, failed or invalid classification follows `failure_mode`, which accepts `default` or `error`. Clever records classifier and Chat attempts separately under the same request ID. [Gemini Decision routing](https://docs.api7.ai/ai-gateway/routing/semantic-routing-gemini-decision) · [TypeSafe Jev routing](https://docs.api7.ai/ai-gateway/routing/semantic-routing-typesafe-jev)

### Multi-model ensemble and judge

Use **Chat policy → Ensemble** to choose one or two panel providers and a distinct judge from the same alias's registered primary and fallback providers. Set how many panel replies must succeed. The Chat policy can enable either semantic routing or ensemble. Both modes take precedence over the alias’s standard target ordering and session affinity. Set `ensemble` to `null` when switching away from the panel. [AISIX ensemble models](https://docs.api7.ai/ai-gateway/routing/ensemble-models)

```json
{
  "version": 0,
  "guardrails": null,
  "cache_ttl_seconds": 0,
  "ensemble": {
    "panel_provider_ids": ["<first-provider-id>", "<second-provider-id>"],
    "judge_provider_id": "<judge-provider-id>",
    "min_successful": 1
  }
}
```

This mode accepts one nonblank plain-text user message of up to 1,024 UTF-16 units and returns a buffered plain assistant response by default. Tools, media and multi-message histories fail before panel dispatch. Eligible generation options match the plain-text exact-cache subset. Each panel receives the guarded request. Panel replies pass output inspection before the judge sees them. The bounded judge input separates the question and panel texts as structured data, then passes the input policy before dispatch. The judge response passes the output policy before delivery. Panel text is limited to 2,048 UTF-16 units per successful reply. The normalized ensemble request and the serialized judge payload each have a 24 KiB limit.

Panel targets run in parallel within a limited portion of the shared deadline. The judge uses the remaining deadline when enough panel replies succeed. A panel that is unavailable, denied by quota, times out, or returns an unusable reply contributes no answer. Each provider dispatch has its own grant and configuration check, quota and spend admission, and usage record. Diagnostics list panel attempts in their configured ordinal slots and the judge at the next ordinal. The gateway returns the judge's completion with the public Chat alias. Cached responses and retries are bypassed in ensemble mode.

In the Chat policy editor, enable **Allow streamed judge replies** (`ensemble.stream_judge: true`) to accept `stream: true` requests on Chat Completions. Omit this setting or set it to `false` to reject such requests before contacting a panel member. The panel always runs with buffered replies, without client streaming options. Only the judge streams. Its chunks use the public alias. Output inspection still applies and can delay or block delivery.

Before enabling new Chat policy fields on a shared database, upgrade all gateways that read the policy. Earlier readers can reject unfamiliar settings such as `ensemble.stream_judge`, `ensemble.aggregate_usage`, per-example thresholds and semantic session affinity.

With `stream_options.include_usage: true`, a successful stream sends one final usage chunk with empty `choices` immediately before `[DONE]`. It adds the judge’s final report to those of the successful panel members whose replies reached the judge. Earlier provisional counts and repeated copies of the final report do not add tokens. The gateway omits this total if a report is missing, final reports disagree, token counts cannot be reconciled or the sum overflows. It never substitutes local estimates or adds a second billing entry. A failed or interrupted stream can still incur provider charges. Use the per-attempt usage records for reconciliation.

For buffered requests, enable **Show combined usage in buffered replies** (`ensemble.aggregate_usage: true`) to return the same combined counts in `usage`. The same completeness checks apply. The combined response must fit 32 KiB and `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. If the counts would exceed either limit, Clever omits `usage`. If even the reply without counts is too large, the gateway returns HTTP 502 and keeps the original usage history. Without this setting or when it is false, a buffered reply shows the judge’s own usage when reported. The setting leaves streaming and billing unchanged.

## Files

Create a model alias with capability `files` on an OpenAI-compatible Files provider or on Azure OpenAI. Grant this alias to each caller that needs access. The alias selects the primary provider for uploads. If the caller has exactly one eligible Files alias, the SDK can omit the header. The file content stays with that provider. Clever persists the tenant, alias, owner provider revision, public and upstream IDs, and file metadata. Azure uses resource-level Files routes. Dated versions default to `2024-10-21` and use `/openai/files`. The v1 Azure path is `/openai/v1/files`.

```python
with open("dataset.jsonl", "rb") as data:
    uploaded = client.files.create(file=data, purpose="batch",
                                   extra_headers={"X-Clever-Model": "training-files"})
for item in client.files.list(purpose="batch", limit=20):
    print(item.id, item.filename)
with client.files.with_streaming_response.content(uploaded.id) as response:
    response.stream_to_file("download.jsonl")
client.files.delete(uploaded.id)
```

Use `GET /v1/files/{id}` for current provider metadata. List pages use stored upload metadata and accept `after`, `limit`, `order` and `purpose`. Files with a recorded expiry disappear from the list when they expire. File IDs work across replicas sharing the registry. Callers within the same tenant need the current alias grant. Updating the owning provider increments its version and invalidates existing handles, including after credential rotation. Delete files before rotating a provider if you need Clever to remove their upstream content. Uploads, including multipart overhead, are bounded by `CLEVER_MAX_REQUEST_BYTES`. Downloads are bounded by `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES` and the recorded file size. If the provider accepts an upload and Clever cannot persist the ownership record, the provider may retain a file without a public handle. Check the provider inventory before retrying an upload with an uncertain outcome.

## Batch and fine-tuning jobs

Create a `batch` or `fine_tuning` model alias on an OpenAI-compatible or Azure OpenAI provider. Set its provider model to the model that will perform the work, using the deployment name for Azure. Grant the caller both the job alias and a `files` alias on the same provider. Upload each input file under that Files alias. Use purpose `batch` for batch input and `fine-tune` for training and validation datasets.

```python
batch = client.batches.create(input_file_id=batch_file.id,
                              endpoint="/v1/chat/completions", completion_window="24h",
                              extra_headers={"X-Clever-Model": "nightly-batch"})
batch = client.batches.retrieve(batch.id)
if batch.output_file_id:
    result_bytes = client.files.content(batch.output_file_id).read()

job = client.fine_tuning.jobs.create(model="support-supervised", training_file=train_file.id)
for event in client.fine_tuning.jobs.list_events(fine_tuning_job_id=job.id, limit=20):
    print(event.created_at, event.level, event.message)
```

Each UTF-8 JSONL file can contain up to 1,000 records and 1 MiB. Batch supports text Chat Completions. OpenAI-compatible providers can also use text Embeddings. For Azure Batch, use a supported Global Batch deployment and `/v1/chat/completions` in the public request. Clever sends `/chat/completions` to dated Azure APIs and `/v1/chat/completions` to Azure v1. Use a deployment and API version that support the chosen operation. [Azure Batch](https://learn.microsoft.com/azure/foundry/openai/how-to/batch) · [Azure fine-tuning jobs](https://learn.microsoft.com/en-us/azure/foundry/reference/rest/fine-tuning-create-fine-tuning-job) Each row needs a unique `custom_id`, method `POST`, the selected endpoint in `url`, and the alias's configured **provider model** in `body.model`. The gateway checks every row against that target before submitting the file. Streaming, tools and remote media inputs are unsupported. The batch selector is optional for a caller with exactly one eligible batch alias. Fine-tuning supports supervised text chat. Each example ends with an assistant message. Optional validation files follow the same rules. Job-scoped event IDs and pagination cursors are stable across replicas sharing the database. Events expose levels, times, recognized lifecycle messages and numeric training metrics.

The two collections are `/v1/batches` and `/v1/fine_tuning/jobs`. Create with `POST`, list with `GET`, retrieve with `GET /{id}`, and cancel with `POST /{id}/cancel`. Use `GET /{id}/events` on the fine-tuning collection. List pages accept `limit` from 1 through 100 and a public `after` cursor. The job list shows the last observed state. Retrieve a running job for a fresh provider observation. A terminal observation is stored once across replicas. The caller needs the original job and input file alias grants in the owning team, including for cached terminal reads. The public job stays bound to the original provider revision and provider model. A provider change invalidates the handle. Complete or cancel active jobs before rotating that provider. After an uncertain create, reconcile with the provider before submitting again.

The job ledger (`clever_llm_job`) attributes the work to its creating credential, team, alias and provider. Terminal batch input/output tokens and fine-tuning trained tokens come from the provider. Missing values remain unknown. Repeated polls and cancellations preserve the first terminal accounting record. [Optional job summaries](#terminal-job-objects) report the committed result independently of inference exports. Use the provider invoice for monetary charges. Synchronous inference pricing, quota admission and spend reports do not cover these asynchronous jobs. Authorize their dedicated aliases accordingly. Fine-tuning success returns a job-scoped model handle. To serve that model, an operator registers the ledger's private `trained_model` on the owning provider as a separate inference alias and grants it to callers. Generated result files have public Files handles. When the provider has already removed a newly reported artifact, the terminal state and usage remain available with that artifact omitted. Listing, reading and deleting them require the original job and input file grants.

## Gemini GenerateContent

Create a `gemini_generate` model alias on a Google AI Studio, Vertex AI, or OpenAI-compatible Chat provider and grant it to the caller. Send the Clever caller token as `x-goog-api-key` or as a Bearer credential. The Gemini SDK can use the gateway as its base URL. Use the public alias as the model name.

```python
from google import genai
from google.genai import types

client = genai.Client(
    api_key=clever_token,
    http_options=types.HttpOptions(base_url="https://clever.example", api_version="v1beta"),
)
reply = client.models.generate_content(model="gemini-support", contents="Summarize this document.")
for chunk in client.models.generate_content_stream(model="gemini-support", contents="Write a short update."):
    print(chunk.text or "", end="")
```

For native Google AI Studio, select the `google` adapter, use the base URL `https://generativelanguage.googleapis.com/v1beta`, and store the Google API key. Clever uses the configured upstream model and sends the managed key as `x-goog-api-key`. The native adapter preserves multiple candidates, thought signatures and function response metadata. An active Chat policy requires a compatible translated target. [Google Gemini authentication](https://ai.google.dev/gemini-api/docs/api-key) · [AISIX Antigravity](https://docs.api7.ai/ai-gateway/integrations/coding-agents/antigravity)

The gateway accepts `POST /v1beta/models/{alias}:generateContent` and `POST /v1beta/models/{alias}:streamGenerateContent?alt=sse`, with equivalent routes under `/v1`. Translated requests support one candidate, text turns, system instructions, common sampling controls, stop sequences and declared custom functions with JSON object arguments and responses. Send the returned function ID with a function response to correlate the turn. The translation requires a unique matching call when a client omits the ID. It rejects media, built-in tools, thought signatures and unsupported generation options before provider dispatch. Vertex models that require thought signatures remain limited to text. The provider receives its configured model ID. Replies use Gemini response envelopes, errors and usage fields. Standard Chat quota, retry and usage accounting apply. [Gemini GenerateContent API](https://ai.google.dev/api/generate-content)

Vertex SDK clients can send `POST /v1beta1/projects/{project}/locations/{location}/publishers/google/models/{alias}:generateContent` or `:streamGenerateContent?alt=sse` using the gateway origin, API version `v1beta1` and a Clever bearer token. Grant the caller a `gemini_generate` alias targeting a registered Vertex Gemini model. The project and location must match the registered provider's `/v1/projects/{project}/locations/{location}` base path exactly. Only matching Vertex Gemini targets can be selected, including during fallback and cache validation. Ineligible projects, locations, publishers served by other adapters and Claude models cannot supply an answer. The gateway uses its registered service account for OAuth. The same translated request limits apply.

## Asynchronous video generation

Create a Zhipu AI provider with base URL `https://open.bigmodel.cn/api/paas/v4` and a bearer API key. Create a `video` alias with provider model `cogvideox-3` and grant it to the caller. Use `POST /v1/videos` with `model`, `prompt` and optional `size` and `seconds` in a multipart form or a JSON object. Prompts are limited to 512 characters. Video length is 5 or 10 seconds and defaults to 5. The default size is 1280x720. Poll `GET /v1/videos/{id}` for status, then download MP4 via `GET /v1/videos/{id}/content`. Zhipu reports `PROCESSING` as `in_progress` on both submission and polling. Explicit queued states on other adapters remain `queued`. [Zhipu AI video API](https://docs.bigmodel.cn/api-reference/模型-api/视频生成异步)

For Runway, choose the `runwayml` adapter, set the provider base URL to `https://api.dev.runwayml.com` (optionally ending in `/v1`), and configure a bearer API key. The same `video` alias capability accepts `gen4.5`, `veo3.1` and `veo3.1_fast`. `gen4.5` accepts 2–10 whole seconds and sizes 1280x720 or 720x1280. Both Veo variants accept 4, 6 or 8 seconds and also support 1920x1080 and 1080x1920. The default is 1280x720, with 5 seconds for Gen4.5 and 8 for Veo. Runway prompts may contain up to 1,000 UTF-16 units. Clever submits to `/v1/text_to_video` and polls `/v1/tasks/{id}` with Runway API version `2024-11-06`. [Runway API reference](https://docs.dev.runwayml.com/api/)

For Alibaba Wan, choose `alibaba` and set the regional Alibaba Cloud Model Studio base URL and bearer API key. Clever accepts a service root, a native `/api/v1` base, or a `/compatible-mode/v1` base on the same origin. Set the upstream model to `wan2.1-t2v-plus`, `wan2.1-t2v-turbo`, `wan2.2-t2v-plus`, `wan2.5-t2v-preview`, `wan2.6-t2v`, `wan2.7-t2v` or `wan2.7-t2v-2026-06-12`. Wan 2.1 and 2.2 use a fixed 5 seconds and accept prompts up to 800 characters. Wan 2.5 accepts 5 or 10 seconds, while 2.6 and 2.7 accept 2–15 seconds. The default is 5 seconds with 1280x720 for 2.1 and 1920x1080 for newer models. Use a documented resolution for the selected model. Clever sends exact pixel sizes to the legacy API and maps the documented 2.7 pixel sizes to equivalent resolution and aspect-ratio values. [Wan 2.1–2.6 API reference](https://www.alibabacloud.com/help/en/model-studio/legacy-wan-text-to-video-api-reference) · [Wan 2.7 API reference](https://www.alibabacloud.com/help/en/model-studio/text-to-video-api-reference)

For Volcengine Seedance, choose `volcengine` and set `https://ark.cn-beijing.volces.com/api/v3` and an Ark API key. Use a Seedance 2.0 or 2.5 model ID, such as `doubao-seedance-2-0-260128`, or a compatible Ark inference endpoint ID. Clever maps documented pixel dimensions to Ark resolution and ratio. The default is 1280x720 and 5 seconds. The maximum duration is 15 seconds for Seedance 2.0 or an inference endpoint ID, and 30 seconds for a Seedance 2.5 model ID. All require at least 4 seconds. The maximum resolution for 2.0 fast/mini, 2.5 flash or an inference endpoint ID is 720p. Configure your deployment's exact Ark download origin in `CLEVER_LLM_VIDEO_ASSET_ORIGINS`. [Ark create task API](https://docs.volcengine.com/docs/ark/create-video-generation-task-api?lang=zh) · [Ark get task API](https://docs.volcengine.com/docs/ark/get-video-generation-task-api?lang=zh)

The gateway records the original team, creator, alias and provider version. A caller needs the current job alias grant in that team. The handle works across replicas sharing the registry. Provider configuration changes invalidate earlier handles. `CLEVER_LLM_VIDEO_JOB_TTL_SECONDS` sets the handle lifetime from 1 through 86,400 seconds and defaults to 86,400. Provider retention can end sooner. Proxied downloads enforce `CLEVER_LLM_VIDEO_MAX_DOWNLOAD_BYTES` (32 MiB by default and configurable up to 256 MiB) and close the upstream body when the client cancels. A submitted generation runs at the provider until the provider reports its final state. Clever re-polls the original task for a fresh MP4 URL. By default, it keeps the URL private and fetches it from an approved HTTPS origin without the provider key. `CLEVER_LLM_VIDEO_ASSET_ORIGINS` adds exact HTTPS origins for trusted deployments. The built-in origins are `https://sfile.chatglm.cn` for Zhipu, `https://dnznrvs05pmza.cloudfront.net` for Runway, and `https://dashscope-result-sh.oss-accelerate.aliyuncs.com` and `https://dashscope-result-bj.oss-accelerate.aliyuncs.com` for Wan. [Runway output formats](https://docs.dev.runwayml.com/assets/outputs/)

Only for clients authorized to see signed URLs, set `CLEVER_LLM_VIDEO_REDIRECT_ORIGINS` to a comma-separated subset of trusted HTTPS origins. For matching assets, the content route checks the current caller, job and provider again, then returns HTTP 302 with a non-cacheable Location and `Referrer-Policy: no-referrer`. A client must keep the URL private, strip credentials, verify TLS and enforce its own download limits. Revoking a gateway grant cannot recall an issued URL. See [video origin configuration](CONFIGURATION.md#video-asset-delivery).

Video creation consumes request and concurrency quota, and the usage ledger records the submitted attempt. The provider bills per video generation. Use the provider invoice to reconcile video charges. A lost submission acknowledgement may leave a billable job at the provider. Check the provider before resubmitting.

### Video prompt rules

To inspect the decoded `prompt` in a JSON or multipart `POST /v1/videos`, deploy a [reusable binding](#reusable-chat-guardrail-bindings) with an explicit `video` surface. Video submissions have no rules by default. A Chat binding alone leaves them unchanged. Apply the same startup settings to every replica. The example uses a model registration ID in `scope_id`. Replace it with the ID of the granted video alias. The other available selectors are `deployment`, `team`, `caller` and `model_tag`.

```json
{
  "definitions": [
    {"id":"prompt-check","local":{"mode":"enforce","rules":[
      {"direction":"input","action":"block","literal":"private storyboard"}
    ]}}
  ],
  "bindings": [
    {"guardrail_id":"prompt-check","surface":"video","scope":"model","scope_id":"video-model-id"}
  ]
}
```

Clever checks the prompt after authorization and provider-specific input validation, before quota admission, usage recording or upstream submission. In `enforce` mode, a matching `block` or `redact` rule rejects the whole request with HTTP 422 and `guardrail_blocked`. In `monitor` mode, a match records an event and passes the original prompt through. Use local input rules only. Startup rejects semantic rules, output rules, message joining and latest-turn selection on this surface.

The check excludes request metadata, media bytes, status polls and downloads. This scope follows the [AISIX video submission check](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/videos.rs#L1855-L1938). It does not establish compatibility with other AISIX inspection engines.

## Realtime WebSocket

Create a model alias with capability `realtime` on an OpenAI-compatible or Azure OpenAI provider. Enter the upstream Realtime model ID or Azure deployment name and grant the alias to the caller. Use the gateway URL `wss://clever.example/v1/realtime?model=voice-alias` with a bearer token and an HTTP/1.1 WebSocket upgrade. The upstream base URL uses HTTPS. For reverse-proxy deployments, enable the HTTP/1.1 upgrade on this path.

For Azure GA, configure the Azure resource URL with `?api-version=v1`. The upstream handshake uses `/openai/v1/realtime?model=<deployment>`. A dated Azure version uses `/openai/realtime?api-version=<version>&deployment=<deployment>`. Omitting the Azure version selects `2024-10-01-preview` for this operation. The handshake uses the configured Azure resource key or an Entra access token exchanged from the configured client credentials. Clever rechecks the caller grant and provider binding after preparing the Azure credential. [Microsoft Azure Realtime WebSockets](https://learn.microsoft.com/en-us/azure/foundry/openai/how-to/realtime-audio-websockets) · [AISIX Realtime](https://docs.api7.ai/ai-gateway/endpoints/realtime)

Browser clients can offer the WebSocket subprotocols `realtime` and `openai-insecure-api-key.<caller-token>`. Clever authenticates the caller token through the existing model grant, and returns only `realtime` as the negotiated subprotocol. Send one credential source. An explicit Realtime beta opt-in is forwarded to compatible OpenAI upstreams.

The gateway opens one upstream session for the alias’s provider and model. Text and audio use Realtime JSON events by default. Audio chunks carry Base64 in the protocol event. Operators may [allow uninspected binary messages for specific model and provider versions](llm-realtime-traffic.md#realtime-binary-messages). Session updates cannot switch models. The bridge allows up to 32 concurrent or pending sessions per JVM. It limits messages to 1 MiB, idle sessions to 5 minutes, and total session length to 60 minutes. It closes the peer on disconnect, revocation or provider change. Established sessions use one upstream connection for their lifetime.

When the Realtime provider closes with application code `3000`–`4999`, Clever sends the same code to the client with the fixed reason `Realtime upstream closed`. The session settles as an upstream error, including any usage already reported by the provider.

Session admission uses the caller, alias and provider quotas. The gateway aggregates provider-reported tokens from distinct completed responses and completed transcription items, and settles one usage record when the session closes. Duration-only transcription reports do not count as tokens. Sessions with a missing usage report on any terminal response are marked as having unavailable usage. [OpenAI Realtime WebSocket guide](https://developers.openai.com/api/docs/guides/realtime-websocket)

## DashScope Fun-ASR WebSocket

Configure a **DashScope Fun-ASR** provider and a `fun_asr` model alias. Use the HTTPS base URL corresponding to the provider's regional WebSocket host and store the provider API key in the credential field. Grant the alias to callers. Connect to `wss://clever.example/api-ws/v1/inference` with a Clever Bearer credential. In the DashScope `run-task` frame, set `payload.model` to the public alias. Send binary audio after the provider acknowledges the task and use `finish-task` to end it. A WebSocket can run successive tasks. Clever rechecks the caller, model grant and provider for each task and rewrites the public alias to its configured DashScope model. [DashScope Fun-ASR WebSocket](https://www.alibabacloud.com/help/en/model-studio/fun-asr-realtime-websocket-api)

Each task uses the caller, alias and provider quotas. Usage records report provider-reported billed duration as `audio_duration_ms`. Audio duration is tracked separately from inference tokens. [DashScope usage events](https://www.alibabacloud.com/help/en/model-studio/fun-asr-server-events)

## LLM URL rewrites

Use an alias when an existing client cannot change its request path. Set `CLEVER_LLM_URL_REWRITES` or `clever.llm.url.rewrites` on every gateway and restart. An absent or blank value or `[]` keeps rewriting off. In a properties file, put the JSON array on one line and follow Java properties escaping.

```json
[
  {"name":"chat","hosts":["gateway.example.com"],"match":"^/(?:pjt/)?chat$","rewrite":"/v1/chat/completions"},
  {"hosts":["*.apps.example.com"],"match":"^/legacy/(.+)$","rewrite":"/native/rank/$1"}
]
```

The first rule maps `POST /chat` and `POST /pjt/chat` to the registered Chat endpoint on `gateway.example.com`. The second maps `/legacy/items` on `one.apps.example.com` to `/native/rank/items`. Configure a [passthrough mount](#mount-a-provider-operation) separately and grant the caller access to that operation. Rewriting grants no permissions.

1. Clever validates the original HTTP request and checks the transport Host, ignoring its port. Each rule needs one to eight explicit hosts. A leading `*.` matches exactly one DNS label. Restrict `CLEVER_ALLOWED_HOSTS` and configure your reverse proxy to preserve or validate the incoming authority. Host is a routing input. Caller credentials and route grants still determine access.
2. Rules run in array order. Only the first matching Host and anchored RE2/J expression applies. Paths are case-sensitive. Use a canonical slash-prefixed path of up to 1,024 ASCII characters. Segments allow letters, digits and `.-_~`. Encoded paths, repeated slashes, dot segments, registered paths under any method, reserved namespaces and WebSocket upgrades cannot select an alias. An unmatched request follows normal routing.
3. The target is a local path. Use a literal typed endpoint or a mounted path with a fixed first segment. Only mounted paths can interpolate captures such as `$1` or `${name}`. Invalid expansions or collisions with registered non-LLM routes return HTTP 400. A rewritten path never runs through the rules again. Methods, body and query remain unchanged. Each destination applies its usual query policy. Mounted operations still require explicit allowed query names.
4. HTTP snapshots and plugins see the effective path. Existing authorization, guardrails, cache rules, retries and accounting apply to the selected handler. The rewrite creates no extra attempt. External URLs, management endpoints, MCP, A2A, WebSocket, file, batch, fine-tuning, video, request diagnostics and direct passthrough alias paths are excluded.

Supported typed targets are `GET /v1/models` and POST requests to `/v1/chat/completions`, `/v1/completions`, `/v1/embeddings`, `/v1/messages`, `/v1/messages/count_tokens`, `/v1/responses`, `/v1/rerank`, `/v1/decisions` and `/v1/systemone`.

Limit the JSON to 65,536 characters, 32 rules and 256 characters per expression. Start each expression with `^/` and end with `$`. Invalid rules stop startup. To roll back, remove the rules on every replica and restart. Before enabling a rule, check whether the source already serves a mount, since a matching rule takes precedence over mounted fallback routing.

## Governed passthrough

Create an OpenAI-compatible provider for a service that accepts bearer authentication. Create a `passthrough` alias in the owning team. Set its provider operation to the exact HTTP method and path, such as `POST /rerank`, and grant the alias to the caller. With provider base URL `https://provider.example/v1`, this operation calls `https://provider.example/v1/rerank`.

```sh
curl -X POST https://clever.example/v1/passthrough/rank-native \
  -H "Authorization: Bearer $CLEVER_CALLER_TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"query":"shipping","documents":["Free shipping","Return policy"]}'
```

Each registration allows exactly one operation. Choose GET, POST, PUT, PATCH or DELETE and a fixed path under the provider base URL. The gateway matches the incoming method and uses the alias’s provider with its registered credential. Caller cookies, authorization headers and proxy headers stay at the gateway. The gateway never follows upstream redirects. Requests can carry JSON, NDJSON, plain text or binary bodies where the selected method permits a body. Successful responses can also carry SSE. Streaming output shares the gateway response deadline and byte limit. By default the quota system records the attempt and concurrency. Realtime and passthrough aliases use a single provider with the default routing settings.

### Mount a provider operation

Add `passthrough_match` when creating or replacing a passthrough alias through the model management API. It accepts a `path_prefix`, up to eight `hosts`, or both.

```json
{
  "name": "rank-native",
  "provider_id": "<provider-id>",
  "capability": "passthrough",
  "provider_model": "POST /rerank",
  "passthrough_match": {"path_prefix": "/native/rank", "hosts": ["*.apps.example.com"]}
}
```

A request to `rank.apps.example.com/native/rank/jobs` forwards to `/rerank/jobs` under the registered provider base URL. A host-only match appends the entire incoming path under the registered operation. Host comparison ignores case and port. A leading `*.` matches one DNS label. Path prefixes match whole segments. When both selectors are configured, both must match.

Clever checks its built-in routes and reserved namespaces first. Among mount matches in the caller's scope, a host-qualified match wins over a path-only match, then the longest prefix wins. The winning alias requires the same caller grant as the explicit `/v1/passthrough/{alias}` endpoint. The Host header selects a registration and the provider base fixes the destination. Mounted paths accept ASCII letters, digits, dots, hyphens, underscores, tildes and slash separators. They reject encoded paths, dot segments and repeated separators. To permit query parameters on a mount, add a case-sensitive `query_parameters` list to `passthrough_match`. Each request may supply each listed name once. Credential-like names, malformed encoding and unlisted parameters are rejected before dispatch. Send `passthrough_match: null` to clear the mount and any metering policy.

### Buffered passthrough usage

Set `passthrough_match` to `{"buffered_usage":"rerank"}` on a fixed `POST` alias, or add `buffered_usage` to a mount. A policy with no host or prefix applies only to `/v1/passthrough/{alias}`. Choose `rerank` for JSON requests with `query` and `documents`, or `dashscope_native` for DashScope requests with `model` and an object-valued `input`. The `model` in the body passes to the provider unchanged. Clever attributes usage to the granted alias and its registered provider.

A recognized JSON request of up to 256 KiB reserves token quota before dispatch. Clever reads up to 256 KiB of completed JSON for metering alongside the original byte relay. Rerank records token counts such as Jina's `usage.total_tokens` or Cohere's `meta.billed_units.input_tokens`. DashScope uses reported total and output tokens when available. Without a total, flat image tokens are added to input. Cached tokens are included in input, and any reasoning tokens are included in the provider's output count. SSE, unrecognized bodies, invalid counts and responses above the inspection limit provide no token report. Clever relays response bytes without rewriting them. [AISIX passthrough envelope detection](https://docs.api7.ai/ai-gateway/endpoints/provider-passthrough#envelope-detection-and-usage)

#### Typed rerank and raw JSON

Choose `/v1/rerank` for a typed rerank contract. It validates the result array, uses the registered upstream model and rejects a top-level `error` field, including null. On malformed success envelopes the caller gets a sanitized HTTP 502 and no token report. An explicitly metered raw operation preserves a successful provider HTTP body, including application-specific error fields. Its `SUCCESS` outcome means the relay completed. A valid usage report in that body can still reconcile a token quota. A passthrough path has no trusted model identity for pricing and creates no monetary ledger entry. Interpret application errors at the caller and enable this option only for a trusted operation.

For example, a completed HTTP 200 body carrying both `"error":{"message":"example"}` and `"usage":{"total_tokens":37}` contributes 37 input tokens on a raw `rerank` mapping. The typed route rejects that body. With a price of one unit per token and a 60-unit hold, a valid typed report of 37 settles at 37. A mixed typed success and error retains 60 as uncertain spend. On the typed route a provider HTTP 429 releases the hold, while HTTP 503 leaves it uncertain. Neither status contributes response tokens. A missing count leaves the provisional quota reservation in place.

Both paths accept `meta.billed_units.input_tokens`. A `search_units` value alone does not represent a token count. Conflicting token counts remain unreported. The raw route caps individual readings at 4,294,967,295. Configuring a price named after the method and path cannot enable monetary enforcement. Use an explicitly registered typed model where a spend budget must apply.

The [loopback contracts](../core/src/test/java/icu/funkye/clever/llm/LlmPassthroughHttpTest.java) compare the two paths on the same synthetic JSON. The pinned AISIX implementation uses [envelope detection](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs#L1960-L1979), [raw usage observation](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs#L1263-L1282) and [raw error handling](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/passthrough_route.rs#L4421-L4435). In a controlled check of that AISIX revision, both routes returned the mixed `error` body and logged 37 input tokens. Its raw route also observed the 37-token report on HTTP 429 and 503. The typed route recorded zero input tokens on both HTTP failures. These are log observations. They do not establish prices or amounts charged by an external account.

## Console acceptance

On a disposable PostgreSQL database, set `CLEVER_TEST_POSTGRES_URL`, `CLEVER_TEST_POSTGRES_USER` and `CLEVER_TEST_POSTGRES_PASSWORD`. Use the shaded JVM JAR containing the compiled console, GraalVM JDK 25, Node.js, the OpenAI Python SDK, and Playwright with Chromium installed. From a clean package build, run the following command.

```sh
python3 scripts/smoke_llm_console.py core/target/clever-core-*.jar
```

The script starts two gateways and a local provider. It uses real browser sessions for two distinct team administrators, issues a one-time caller token, checks JSON and SSE with the SDK, verifies cross-team denials and revokes the caller. `CLEVER_PLAYWRIGHT_MODULE` may point to an installed Playwright module and `CLEVER_CHROMIUM_EXECUTABLE` to its Chromium binary. The fixture leaves its test teams and accounting rows in the disposable database. Destroy that database after the run.

Run `python3 scripts/smoke_llm_routing.py core/target/clever-core-*.jar` against a fresh disposable PostgreSQL database with the same environment. Two JVMs and three loopback HTTP providers exercise ordered failover, weighted distribution, cross-replica session affinity, provider changes and caller revocation. The smoke also checks quotas, configurable retries, Retry-After, target cooldown and recovery, shared team budgets, deadlines, accounting and interruptions after the first SSE event.


### Mid-conversation instructions on translated Chat targets

In a model alias routing policy, set `primary_mid_conversation_system` for the primary target and `mid_conversation_system` on each fallback target. Omitted settings default to `legacy`, preserving the existing behavior for already configured models. `preserve` keeps system and developer roles at their conversation position; `as_user` sends later instructions as marked user reminders, which have lower instruction authority. Tool results remain grouped before subsequent instructions. The policy is versioned with routing and selected independently for each attempt, including fallback.

These options apply when Messages or Responses are translated to OpenAI-compatible or Azure Chat Completions; they do not modify direct Chat requests, native Responses or native provider protocols. The legacy OpenAI-compatible behavior preserves instructions at the official OpenAI endpoint and otherwise uses marked reminders; the legacy Azure bridge retains its existing behavior. Choose `as_user` only when the upstream cannot accept later instruction roles.
