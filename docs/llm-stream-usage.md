# Usage on streamed LLM requests

A response can be interrupted after the gateway has accepted a usage report. Check both the terminal event and the attempt outcome before treating a stream as successful. [Spend estimates and budgets](llm-registry.md#spend-estimates-and-team-budgets) use the rates captured at admission.

## Anthropic Messages upstream

These rules apply when a Messages provider answers a native Messages request or supplies a Chat Completions or Responses bridge. A Chat provider serving a Messages client uses a [different translation](llm-registry.md#anthropic-messages-clients).

A relay may omit `message_start.message.usage` on an unfinished message with `stop_reason: null`. If that message also omits its nested `type`, Clever restores `type: "message"` and checks the usual ID, role, model and empty content. An explicit null or wrong type fails validation. A supplied initial report must be complete. A valid closing `message_delta` must include `output_tokens` and must supply `input_tokens` if no opening report supplied it. An empty object or negative, fractional or overflowing count fails validation. The buffered JSON contract is unchanged.

| Component | Metering rule |
| --- | --- |
| Input, cache read, cache creation | Keep the highest valid report for each component. Add these three once for the input total. Cache reads form the cached subset. |
| Output on native Messages | Keep the higher valid count. The client still sees the provider's individual readings. |
| Output on the Chat and Responses bridges | Treat the opening count as provisional. The closing delta supplies the final output, including an explicit zero. |

For example, an opening report with 5 ordinary inputs, 2 cache reads, 4 cache writes and 3 outputs followed by 1 input, 1 read, 5 writes and 0 outputs yields 12 input tokens. The native path retains 3 outputs. The bridges use 0. This difference matters when migrating between routes.

The gateway rejects a non-null top-level `error` alongside a normal event before forwarding its payload or accepting its counts. The Chat and Responses bridges also check for an error inside `message_start.message`. An ordinary provider error is sanitized. A successful stream still requires `message_stop`. On interruption, native Messages retains its last accepted report. The bridges retain complete counts once the closing delta has been accepted. An early disconnect before any accepted report leaves the token reservation provisional and the dispatched attempt's monetary hold uncertain. A charged incomplete request remains incomplete.

### Controlled checks

The [unit cases](../core/src/test/java/icu/funkye/clever/llm/AnthropicStreamUsageTest.java) and [HTTP and accounting cases](../core/src/test/java/icu/funkye/clever/llm/LlmStreamUsageHttpTest.java) use synthetic events. The [pinned AISIX relay case](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/messages-stream-delta-only-usage-e2e.test.ts) illustrates the late report. Its [native accumulator](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/messages.rs#L4182-L4221) and [Chat conversion](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-anthropic/src/wire.rs#L2735-L2759) motivate separate output rules. In a separate loopback exercise against this AISIX revision, the decreasing-count example produced public bridge totals of 12 with zero outputs. Its input metric recorded the five ordinary inputs. A metric that omits cache counts cannot be compared directly with the gateway's complete input total. Mixed error and payload events completed in that exercise. Clever deliberately rejects them. A partial input-only reading cannot be represented in a Clever token receipt. Provider-specific billing and production account behavior require separate verification.

## OpenAI-compatible Chat streams

For ordinary OpenAI-compatible text Chat, Clever requests `stream_options.include_usage=true` upstream even when the caller omits that setting or requests `false`. Only a caller that sets `true` receives a usage aggregate. The gateway removes interim readings from the forwarded content. When a provider supplies a valid final report, the gateway sends one usage chunk with `choices: []` after the last choice and immediately before `[DONE]`.

A usage-only event and a report attached to the final choice both work. For a single choice, the last valid final reading replaces the earlier one. Multiple choices still require one aggregate after all choices have finished, including when the aggregate arrives in the last choice event. A duplicate aggregate on a multi-choice stream is an error. Ordinary tool calls use the same rules.

If the provider breaks the stream before sending `[DONE]`, the gateway withholds the public usage chunk. The ledger keeps any valid final count that arrived before the interruption and records the outcome. A client may still disconnect while a completed upstream response is being delivered. A non-null top-level `error` invalidates a frame even if it also contains choices or usage. A provider can omit counts. The gateway never inserts a local token estimate into the client stream.

Azure, Chat audio, legacy `functions`, and translations from other providers keep their existing usage timing. A chunk parser that receives a non-null error still rejects it. [Anthropic upstreams](#anthropic-messages-upstream) have separate accounting rules.

The [controlled HTTP cases](../core/src/test/java/icu/funkye/clever/llm/LlmStreamUsageHttpTest.java) exercise caller visibility, upstream options, metering and interruption. Compare the [pinned AISIX request case](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-stream-forced-include-usage-2028-e2e.test.ts) and its [final usage logic](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/chat.rs#L6958-L7001), which can also fill estimates. A separate controlled comparison using cumulative totals of 6, 7 and 8 received only one public report of 8 when requested. The reference gateway could also expose the earlier 7 in the absence of a final reading and complete a response without an upstream `[DONE]`. Clever requires a final report and the upstream marker for its public summary. These tests use loopback providers.

### Optional upstream progress counts

Leave `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS` unset unless the upstream recognizes `stream_options.continuous_usage_stats`. To accept that field, set `CLEVER_LLM_CHAT_CONTINUOUS_USAGE_STATS=true` or `clever.llm.chat.continuous.usage.stats=true` at startup on every replica. The default is `false`. Only the exact lower-case operator values `true` and `false` are valid.

The option allows a caller to send the field as a JSON boolean on an ordinary single-choice streaming Chat request. Every candidate must use the `openai` Chat adapter. It excludes tools, functions, audio and active Chat policy actions. An unsupported request fails with 400 before dispatch. Omitting the field does not send a default value for it. The explicit value is sent beside the upstream `include_usage=true` setting.

For example, a request with `"stream_options":{"continuous_usage_stats":true,"include_usage":false}` can obtain provider-side progress readings while keeping all counts private to the gateway. To receive the one final summary instead, set `include_usage` to `true`. Interim readings are never added together and do not count as a final report. On a missing final report, the usual local estimation and provisional charge rules apply. A final report received before a lost `[DONE]` can still settle the attempt as incomplete.

This option follows the [pinned upstream request check](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/tests/e2e/src/cases/chat-stream-forced-include-usage-2028-e2e.test.ts#L195-L254). The controlled test uses an HTTP fixture. Confirm support in the configured provider and version before enabling the option.
