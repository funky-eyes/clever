# LLM audio transcription and translation

Use an OpenAI-compatible provider with the required endpoint and register an explicit model alias with capability `transcription` or `translation`. Grant the alias to the caller token. `POST /v1/audio/transcriptions` transcribes in the input language. `POST /v1/audio/translations` produces English text from a Whisper-compatible provider. Configure each fallback to serve the same operation and response formats as its primary.

```python
from openai import OpenAI

client = OpenAI(base_url="https://gateway.example/v1", api_key="CLEVER_CALLER_TOKEN")

with open("interview.wav", "rb") as recording:
    transcript = client.audio.transcriptions.create(model="transcribe", file=recording)
with open("interview.wav", "rb") as recording:
    translation = client.audio.translations.create(model="translate", file=recording)
```

Send `multipart/form-data` with one `model` text part and one nonempty `file` part. Supported upload formats are WAV, MP3/MPEG/MPGA, FLAC, Ogg, MP4/M4A and WebM. Clever checks the file signature against its filename or media type and passes the original bytes, filename, content type, other fields and multipart boundary upstream. The provider decodes the recording and applies its model-specific rules. The entire form, including metadata, must fit the smaller of `CLEVER_MAX_REQUEST_BYTES` and 25 MiB. The default gateway limit is 8 MiB. The upstream response uses the existing response-size limit and request deadline.

Both operations accept optional `prompt`, `temperature` and `response_format`. Transcription also accepts `language` (ISO 639-1), `timestamp_granularities[]` with `verbose_json`, `include[]=logprobs` with `json`, and `chunking_strategy` with `auto` or SDK `server_vad` fields. Select options supported by the configured upstream model. Both routes return buffered results by default. Transcription also accepts an explicit `stream=false`.

## Streaming a transcription

Set the multipart field `stream=true` with `response_format=json` (the default) or `diarized_json`. Translation stays buffered and rejects the `stream` field. Enable streaming only on models and fallbacks that serve `text/event-stream` for the selected format.

```python
with open("interview.wav", "rb") as recording:
    events = client.audio.transcriptions.create(
        model="transcribe", file=recording, stream=True
    )
    for event in events:
        if event.type == "transcript.text.delta":
            print(event.delta, end="", flush=True)
```

Clever sends partial text as it arrives. A diarized stream can also carry a `segment_id` on each delta and a `transcript.text.segment` event with the speaker, text, start and end times. A complete stream must contain `transcript.text.done` with the full text. Providers may then close the stream or send `[DONE]`. Only the final transcript supplies usage. [OpenAI streaming transcription](https://developers.openai.com/api/docs/guides/speech-to-text)

The upstream SSE body must fit `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`, and each event must fit the smaller of that limit and 256 KiB. A malformed first event or a JSON response to a streaming request returns HTTP 502. After the first event, an interrupted stream reports a sanitized SSE error when possible. The gateway never replays the upload after delivery starts.

## Buffered formats

| `response_format` | Gateway response |
| --- | --- |
| `json` (default) | JSON transcript with provider usage when available |
| `verbose_json` | JSON transcript with available duration and time-aligned details |
| `diarized_json` | JSON transcript with available speaker segments on transcription |
| `text` | UTF-8 text |
| `srt` | UTF-8 SubRip subtitles |
| `vtt` | UTF-8 WebVTT subtitles |

Audio durations are in seconds. The gateway returns available provider duration and duration usage in JSON. Valid token reports count toward token quotas. A duration cannot be converted to tokens. Admitted attempts retain per-attempt request, concurrency and retry accounting. Clever cancels an in-flight upstream exchange when the caller disconnects. Use the `x-clever-request-id` header to look up admitted attempts through the authorized diagnostics API. [Request and attempt diagnostics](llm-registry.md#request-and-attempt-diagnostics)

Unsupported media types or a mismatch between file metadata and its signature return HTTP 415. Malformed multipart and unsupported fields or response formats return HTTP 400. An oversized form returns HTTP 413. Requests for an ungranted alias or an alias configured for another operation return HTTP 403.

## Charging for uploaded audio

By default, a dispatched upload that returns a valid transcript keeps its provisional amount as uncertain spend. A valid token report still contributes to token usage and quotas. It does not settle the monetary quote for these routes.

To opt in to duration pricing, upgrade all serving replicas and local journal readers. Check that you trust every upstream that serves uploaded audio, including fallbacks. Set `audio_per_second` for each exact upstream model in [Spend & budgets](llm-registry.md#spend-estimates-and-team-budgets), then set `CLEVER_LLM_AUDIO_REPORTED_DURATION=true` on all replicas and restart them. The property is `clever.llm.audio.reported.duration`. This global switch accepts lowercase `true` and `false`. The default is `false`. It leaves WebSocket pricing unchanged.

An upload can settle at the original rate only on success. For transcription streams the final `transcript.text.done` report requires a clean stream end or the optional `[DONE]` marker. A delta, a segment timestamp or an upload header cannot establish the charge.

| Provider report | Settlement |
| --- | --- |
| JSON or final transcription event with `"usage":{"type":"duration","seconds":2.75}` | At 2 currency units per second, one attempt costs 5.50 and records 2,750 milliseconds. |
| Buffered `verbose_json` with `"duration":2.75` and no `usage` field | The same calculation applies. |
| Both fields present | They must agree exactly. |
| Ambiguous, unsupported or missing report, or no rate per second | The quote stays uncertain. An accepted duration remains visible in usage even if a rate is missing. |

Seconds must be a positive JSON number no greater than 999,999,999.999, exactly representable in whole milliseconds. A duration usage object must contain only `type` and `seconds`. Token reports, extra usage fields and conflicting durations cannot establish a duration charge. No rounding, media probing or token conversion is applied.

Admission still uses the configured hold. Missing pricing with a blocking budget fails before dispatch. A matching price without a duration rate can still reserve the hold. A zero duration rate explicitly prices a valid report at zero. Settlement can exceed the hold and block later calls. A failed or interrupted upload cannot settle from a partial report. Existing release rules for connection failures and upstream HTTP 429 still apply.

A local journal records a confirmed duration with the original quote, attempt and admission window. Replaying that entry after disabling the switch still uses the recorded duration. An older entry without duration keeps its original accounting. Before a downgrade, disable the switch, drain in-flight requests and local journals, and reconcile pending attempts. An older binary can read these receipts but cannot settle uploaded audio by duration.

### Migration comparison

The [pinned upload implementation](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-proxy/src/audio.rs#L2593-L2636) can infer a duration from an uploaded file. In a separate loopback comparison a one-second WAV with a missing or zero-length report recorded one second there. The gateway keeps the hold uncertain in both cases. When migrating from a system that accepted untyped or conflicting seconds, arrange for the provider to send consistent typed readings before enabling duration pricing.

## Upstream lifecycle

OpenAI has scheduled its hosted `/v1/audio/translations` endpoint and `whisper-1` model to shut down on February 26, 2027. Check the lifecycle of the upstream configured for your translation alias. [OpenAI transcription API](https://developers.openai.com/api/reference/resources/audio/subresources/transcriptions/methods/create) · [OpenAI translation API](https://developers.openai.com/api/reference/resources/audio/subresources/translations/methods/create)
