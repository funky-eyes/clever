# Usage export contracts

[Issue #446](https://github.com/funky-eyes/clever/issues/446) compares [Clever ac3a089](https://github.com/funky-eyes/clever/tree/ac3a089c79bb110b27131a249d37eab68dd2554e) and [AISIX OSS 3061a56](https://github.com/api7/aisix/tree/3061a56f4bd1bdd81d026d8065b777a2e18deec3). This source comparison covers the six Clever JDBC usage destinations. See the [operator guide](llm-registry.md#usage-delivery-and-monitoring) for setup and counters. Cloud permissions, provider billing and live delivery remain unverified.

## What a receiver can count

Clever queues a key after an attempt settles. The [JDBC projection](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/persistence/jdbc/JdbcLlmUsageStore.java#L642-L768) looks up non-pending rows by request ID and attempt number. Neither key appears in the exported record. One request can generate several attempts. A receiver cannot reconstruct unique requests, deduplicate attempts by ID or assign costs to teams from this feed. Use the [request and attempt diagnostics](llm-registry.md#request-and-attempt-diagnostics) for correlation.

AISIX [flattens its usage event](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/record.rs#L314-L328) and can include captured content. The [event](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs#L126-L279) includes request, API key and team identifiers. Clever's projection excludes those identifiers, prompts, responses, credentials and prices. Model names can still disclose deployment details. The query checks the model against registered routes and fallbacks and excludes wildcard aliases. Each encoder applies a [model label filter](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmUsageAttempt.java#L176-L180) before export. A missing model label does not imply zero usage.

### Chat replies withheld after inference

A successful usage event tells you the provider attempt succeeded. To tell whether a client received a reply, also check the gateway response and guardrail outcome. For example, a policy can refuse the output after the provider has finished. A cache hit that passes or fails reinspection can produce no new inference event at all.

A separate loopback experiment extended the [Lakera Chat scenario](../core/src/test/java/icu/funkye/clever/llm/LlmChatExtensionsHttpTest.java#L241) from [#521](https://github.com/funky-eyes/clever/pull/521). It connected the Chat adapter directly to a synchronous JDBC usage store, counted settlement notifications and attached two [Datadog exporters](../core/src/main/java/icu/funkye/clever/llm/LlmDatadogUsageExporter.java) with independent counters and queue capacities of 64. One HTTP receiver returned 202 and the other returned 503 after reading the compressed body. This setup isolates receiver failures. The second receiver and the observer were specific to the experiment.

| Observation after draining both workers | PostgreSQL | MySQL |
| --- | ---: | ---: |
| Provider attempts / settled rows / notifications | 10 / 10 / 10 | 10 / 10 / 10 |
| Successful JSON attempts with provider counts | 7 | 7 |
| Successful streaming attempts with estimates | 3 | 3 |
| HTTP 202 receiver, delivered / failed / dropped events | 10 / 0 / 0 | 10 / 0 / 0 |
| HTTP 503 receiver, delivered / failed / dropped events | 0 / 10 / 0 | 0 / 10 / 0 |

On each engine, the first fresh request and its cache hit produced one inference. Input refusals left that count unchanged. A fresh output refusal took the count from three to four. Rejection during reinspection of a warm entry left it at five. The run also covered split streams and a policy replacement during output review.

Both receivers saw the same events including multiplicities. Counts by outcome, usage state and streaming flag matched the persisted rows. Payload checks found none of the selected text, credential, team, model ID or request ID markers. These checks cover only the synthetic fixtures. The 503 receiver read the bytes even though its exporter recorded failures. A failure counter cannot establish whether a remote system processed a batch. The experiment did not exercise overload, crash recovery or live cloud permissions.

### Timeout, overflow and recovery

A second JDBC probe on each engine settled seven attempts while two exporters were attached. The first two shared a request ID with different attempt numbers and recorded an upstream error followed by success. The probe drove these rows directly through the store. It did not run a routing retry. Repeated finishes for the first six attempts were rejected.

The first receiver read its initial upload and withheld the response past the worker's two-second budget. A test queue with room for one waiting key retained the second attempt and dropped four further events. The worker sent the queued event and a later fresh event successfully. Its final counters were two delivered, one failed and four dropped. The independent healthy receiver got all seven events once in this run. Both workers detached on close. An eighth settlement appeared in JDBC with no further delivery.

The [Datadog regression](../core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java) also tests a receiver that returns HTTP 202 headers and stalls the first response body. With three settled attempts and a single waiting slot, the expected counters are one timeout failure, one delivery and one drop. A separate receiver must receive all three events. This fixture uses H2 and real loopback HTTP.

The production queue holds 1,024 waiting keys. The smaller test capacity makes the loss boundary observable without predicting the load at which a deployment will drop events. Count failures and drops separately. The database can contain settled attempts missing from an otherwise healthy receiver's history.

## Field mapping

Clever sends a gzip JSON array to [Datadog](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmDatadogUsageExporter.java#L94-L128), a gzip Protobuf LogGroup to [SLS](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java#L217-L260) and gzip NDJSON to [all four object destinations](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java#L145-L175). SLS contents are strings and omit null values. NDJSON can carry explicit nulls. The shared `schema_version` value `1.0` on SLS and objects does not guarantee identical schemas across products.

| Meaning | Clever Datadog | Clever SLS and objects |
| --- | --- | --- |
| Route start, falling back to attempt start | `timestamp` in Unix milliseconds | `occurred_at` as a UTC instant. SLS also sets its native log time to send time in Unix seconds. |
| Operation, adapter, upstream model | `gen_ai.operation.name`, `gen_ai.provider.name`, `gen_ai.request.model` | `operation`, `provider`, `model_id` |
| Stream and fallback | `gen_ai.request.stream`, `clever.llm.fallback` | `stream`, `fallback` |
| Result and usage classification | `clever.llm.outcome`, `clever.llm.usage_state` | `outcome`, `usage_state` |
| Elapsed and first content, nanoseconds | `clever.llm.duration_ns`, `clever.llm.first_content_ns` | `duration_ns`, `first_content_ns` |
| Audio, milliseconds | `clever.llm.audio_duration_ms` | `audio_duration_ms` |
| Non-estimated counts when present | `gen_ai.usage.input_tokens`, `gen_ai.usage.output_tokens`, `clever.llm.cache_read_tokens`, `clever.llm.cache_creation_tokens`, `clever.llm.total_tokens` | `prompt_tokens`, `completion_tokens`, `cache_read_tokens`, `cache_creation_tokens` |
| Usage state starts with `estimated` | `clever.llm.estimated_input_tokens`, `clever.llm.estimated_output_tokens`, `clever.llm.estimated_total_tokens` | `estimated_input_tokens`, `estimated_output_tokens`. All six destinations omit the preceding row for estimates. |

Datadog totals come from the settled JDBC row and can differ from input plus output. An absent total stays absent. Compare [AISIX’s reported total](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/datadog.rs#L548-L558).

**Before comparing dashboards**, check how each encoder computes totals. [AISIX Datadog](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/datadog.rs#L209-L256) uses [GenAI helpers](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs#L1172-L1191) that add separate cache creation and read counts to prompt tokens and include reasoning tokens when counted outside completion. Clever's encoder forwards the stored counts without adding cache fields again. AISIX reports [audio duration in seconds](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/usage.rs#L365-L386). Its [SLS encoder](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/sls.rs#L136-L160) uses LZ4 block compression and [expands attribution tags](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/sls.rs#L235-L264).

## Delivery and failure handling

| Boundary | Clever | AISIX OSS |
| --- | --- | --- |
| Queue and batches | Each replica has one [bounded worker per destination](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmUsageExportWorker.java#L22-L106). It offers keys without waiting for space, counts overflow and drains up to 64 keys from a queue of 1,024. The 250 ms poll waits for the first key. | [Pipeline defaults](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs#L60-L76) are 8,192 records, a batch limit of 100 and a 5 s flush interval. The effective settings can vary by deployment. |
| Ordering and object keys | The JDBC read has no ordering clause. The [object path](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java#L115-L141) uses the first returned event's UTC day and hour and a random UUID. A batch can cross an hour boundary. | The [key](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs#L99-L117) uses the first record's partition and a digest of the encoded body. An identical retry can reuse the key. |
| Time and retries | After lookup, request preparation, any GCS token exchange and the upload share a [two-second budget](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmUsageExportWorker.java#L121-L150). The response limit is 8,192 bytes. The worker does not replay failed batches. | [Transient errors](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs#L435-L551) can be retried. Default budget is 300 s with backoff from 200 ms to 30 s. The [object client](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs#L225-L230) has a separate retry timeout. |
| Shutdown | [Close](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmUsageExportWorker.java#L157-L173) detaches the subscriber, waits up to 3 s, interrupts on timeout and allows a further 250 ms. Keys left queued are counted as dropped. | The [drain](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs#L352-L389) shares a [three-second retry budget](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/pipeline.rs#L598-L604) across batches. |

A 2xx response counts the returned events as delivered. Missing rows count as failures even if the rest of a batch succeeds. On transport failure the remote write may already have happened. A crash can lose queued keys and process counters. Neither the queue nor a create-only object precondition establishes exactly-once delivery.

## Credentials and destination trust

- [Datadog](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmDatadogUsageExporter.java) uses a site and API key. [SLS](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmSlsUsageExporter.java) signs requests with an access key pair and supports a security token. Compare the AISIX [Datadog header](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/datadog.rs#L34-L48) and [SLS signing path](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/sls.rs#L135-L180).
- [AWS S3](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmS3UsageExporter.java) and [S3-compatible endpoints](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java#L90-L142) use separate explicit credentials. [GCS](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java#L148-L181) uses service-account OAuth. A custom upload origin receives the bearer token and does not change the token issuer. A 401 invalidates the cached token for a later batch. [Azure Blob](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/main/java/icu/funkye/clever/llm/LlmObjectUsageExporter.java#L183-L208) uses Shared Key.
- Clever checks custom HTTPS destinations against the upstream policy. S3 and Azure send `If-None-Match: *`. GCS requires generation zero. The [AISIX explicit credential builders](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs#L341-L440) also permit HTTP endpoints. Its [cloud identity path](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-obs/src/sink/object_store.rs#L470-L536) supports native S3 and GCS endpoints, rejects custom endpoints and excludes Azure. Clever's four object exporters require explicit credentials.

## Regression evidence

| Receiver | What the Clever fixture checks |
| --- | --- |
| [Datadog](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/test/java/icu/funkye/clever/llm/LlmDatadogUsageExporterTest.java#L98-L326) | Committed usage, blocked intake, redirect handling, encoding failure and shutdown cancellation. |
| [SLS](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/test/java/icu/funkye/clever/llm/LlmSlsUsageExporterTest.java#L169-L345) | Protobuf delivery alongside Datadog, intake failure and separation of estimates and audio. |
| [Regional S3](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/test/java/icu/funkye/clever/llm/LlmS3UsageExporterTest.java#L148-L252) | Omission of an untrusted model, estimates, queue overflow and drain. |
| [S3-compatible, GCS and Azure](https://github.com/funky-eyes/clever/blob/ac3a089c79bb110b27131a249d37eab68dd2554e/core/src/test/java/icu/funkye/clever/llm/LlmObjectUsageExporterTest.java#L526-L686) | Separate batches, redirects, compressed payloads, credential handling and omission of the request ID. The fixture points the upload at its own loopback server for inspection. |

These fixtures do not establish live IAM, receiver durability or complete coverage of asynchronous jobs.
