# Image Editing

Set **Capability → Image Editing** on an OpenAI-compatible model alias backed by a provider that serves bearer-authenticated `POST /images/edits` under its API prefix. Use `"capability":"image_editing"` in the management API and grant the alias to the caller token. Each fallback model must accept the same form fields. [AISIX Image Editing](https://docs.api7.ai/ai-gateway/endpoints/image-editing) · [OpenAI Image Editing](https://developers.openai.com/api/reference/resources/images/methods/edit)

```python
from base64 import b64decode
from pathlib import Path

result = client.images.edit(
    model="editor",
    prompt="Replace the background with a blue wall.",
    image=[Path("front.png"), Path("side.jpg")],
    mask=Path("mask.png"),
    output_format="png",
)
Path("edited.png").write_bytes(b64decode(result.data[0].b64_json, validate=True))
```

Send `multipart/form-data` with one nonblank `model`, one nonblank `prompt` of at most 32,000 UTF-16 code units, and one to four source files. The `image` and SDK `image[]` field names both work. Repeat a single spelling to send multiple images. Use PNG, JPEG or WebP source files with the matching part media type. Add an optional PNG `mask` file. The gateway checks each file's signature. The upstream validates image dimensions and mask compatibility. Each file can be up to 4 MiB. The complete form is limited to the smaller of 8 MiB and `CLEVER_MAX_REQUEST_BYTES`, including headers, boundaries and the provider's model ID after rewriting.

The gateway preserves multipart field order, filenames and file bytes. Image Editing accepts the same buffered raster output options as [Image Generation](llm-registry.md#image-generation). A model may also accept `input_fidelity=high` or `input_fidelity=low`. The response contains one image in `data[0].b64_json` and obeys `CLEVER_UPSTREAM_MAX_RESPONSE_BYTES`. Send `stream=false` or omit it. URL output, partial image streams and JSON file references are outside the multipart contract.

Image Editing uses the same caller, alias and provider quotas and retry policy as other LLM requests. The gateway settles token quotas from validated input and output totals when available. Team spend budgets retain the configured per-attempt hold because image and text token prices differ. Lowest-cost routing uses configured order.

Run `python3 scripts/smoke_llm_image_edit.py <shaded-jar>` with GraalVM JDK 25 and the OpenAI Python SDK to verify the multipart contract against a disposable loopback provider.
