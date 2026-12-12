# Bedrock Converse PDF input

Use a `responses_bridge` or `responses_auto` alias backed by the `bedrock` adapter. The gateway signs requests to Converse for JSON and ConverseStream for SSE. Both accept a user `input_file` containing `file_data` with the prefix `data:application/pdf;base64,` and a Base64 PDF payload.

For a remote document, set `CLEVER_LLM_RESPONSES_REMOTE_FILE_HOSTS` to the exact public HTTPS hostname, then send a request like this to `POST /v1/responses`. Replace the example alias and hostname with your own. The allowlist is empty by default.

```json
{
  "model": "nova-pdf",
  "input": [{
    "role": "user",
    "content": [
      {"type": "input_text", "text": "Summarize the invoice."},
      {"type": "input_file", "file_id": "https://media.example/invoice.pdf"}
    ]
  }]
}
```

## Model and input limits

| Model family | Accepted model IDs |
| --- | --- |
| Nova | `amazon.nova-lite-v1:0`, `amazon.nova-pro-v1:0`, `amazon.nova-premier-v1:0`, `amazon.nova-2-lite-v1:0` |
| Claude | `anthropic.claude-haiku-4-5-20251001-v1:0`, `anthropic.claude-sonnet-4-20250514-v1:0` |

The gateway also recognizes one profile prefix (`us.`, `eu.`, `apac.`, `global.`, `au.`, `jp.` or `ca.`) and validated Bedrock `inference-profile` ARNs ending in a recognized ID. Verify actual profile availability and permissions in your AWS account. Other model IDs, application inference profiles and provisioned model ARNs cannot select this PDF path.

- Consecutive user turns form one Converse message. Each message can include up to five PDFs of at most 4,500,000 decoded bytes each. The gateway request limit still applies. Clever supplies a single period as text when a document message lacks nonblank text. [Bedrock message limits](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_Message.html)
- Clever generates neutral document names such as `Document 1` and sends the PDF bytes. The original filename and download URL stay out of the document block. Claude requests omit citations and use basic text extraction. [Bedrock document fields](https://docs.aws.amazon.com/bedrock/latest/APIReference/API_runtime_DocumentBlock.html) and [Claude PDF modes](https://builder.aws.com/content/2yuuUoj0uthPd6M3GR7t2SZ4r8E/claude-pdf-support-on-amazon-bedrock)
- The [remote file controls](llm-registry.md#remote-pdfs-and-audio) apply before dispatch. The download budget covers at most four remote parts, 512 KiB per file and three seconds in total, subject to the request deadline. Grant and quota checks precede the download. Credentials, signed queries, fragments and redirects are rejected. The download receives no model or caller credentials.
- PDF detail options, mixed audio and PDF input, and Clever Files handles cannot use the Bedrock PDF bridge. File ownership checks still apply, including when a handle accompanies a URL.

## Evidence

The [pinned AISIX OSS bridge](https://github.com/api7/aisix/blob/11bf123f094da132ba17c600839583dfdffa925d/crates/aisix-provider-bedrock/src/bridge.rs#L2394-L2437) and [later revision](https://github.com/api7/aisix/blob/3061a56f4bd1bdd81d026d8065b777a2e18deec3/crates/aisix-provider-bedrock/src/bridge.rs#L2444-L2487) both add a text block to a document-only message. Clever retains its own Base64 validation and explicit model list.

Run the focused checks on GraalVM JDK 25.

```sh
mvn -pl core -am -Dskip.installnodenpm=true -Dskip.npm=true -Dsurefire.failIfNoSpecifiedTests=false -Dtest=BedrockDocumentsTest,BedrockLlmTest,OpenAiResponsesCloudBridgeContractTest,ApacheRemoteMediaClientTest,OpenAiResponsesFilesHttpTest test
```

`BedrockDocumentsTest` exercises model selection and decoded byte limits. The cloud bridge fixture checks Claude JSON and SSE. The remote media fixture downloads a PDF over local TLS and checks Nova signing, usage, quota and zero outbound calls on refusal. These loopback tests use synthetic credentials. Live AWS availability, PDF rendering and model output require separate verification.
