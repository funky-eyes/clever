# One API, two model providers

Send an OpenAI-compatible chat request through Clever. The primary fictional provider
returns HTTP 429; Clever selects the configured fallback, which returns a fixed reply.
The example creates a team, two providers, a model alias, an ordered fallback, a daily
token quota and a scoped caller token. Both providers are paths on one local fixture;
no model inference, real provider account or paid API key is involved. This exercises
the **429** fallback path, not every failure or quota-enforcement condition.

## Run it

1. Start the **0.4.0 JVM** distribution with a fresh local H2 database
   using the [Quick Start](../../README.md#quick-start). Before starting, add this
   line to its private `conf/clever.properties`; restart if already running:

   ```properties
   clever.upstream.allowed.private.hosts=127.0.0.1
   ```

   This trusts **all services** on that loopback address. Use a disposable local
   installation, keep authentication enabled, and bind Clever to `127.0.0.1`.
2. With Python 3 and port 18082 free, run this from a checkout of the repository:

   ```sh
   python3 examples/llm-routing/demo.py
   ```

   Enter the local bootstrap admin password at the prompt. The script uses Python's
   standard library, and keeps credentials and the one-time caller token in memory.
   After creating the token, it polls `GET /v1/models` for up to 15 seconds
   so a freshly loaded snapshot can expose `demo-chat`. It sends a single chat
   request to Clever. Only the gateway attempts the fallback provider.
   To use the **OpenAI Python SDK** for the actual chat request instead, install the
   SDK in a virtual environment and add `--sdk`:

   ```sh
   python3 -m venv .venv
   . .venv/bin/activate
   python -m pip install openai
   python examples/llm-routing/demo.py --sdk
   ```

   The SDK request is in [`demo.py`](demo.py): it sets Clever's `/v1` as `base_url`,
   uses the Clever caller token as `api_key`, and calls `chat.completions.create`.

## Expected result

```text
Primary provider: HTTP 429 → backup provider: HTTP 200
Chat: Hello from the backup provider!
```

The fixture stops on exit. The team `llm-routing-demo`, its providers, model, quota and
caller token remain in the disposable database. Use a fresh installation to repeat the
demo; stop Clever and remove its temporary data afterward. If you keep the installation,
revoke the token, remove demo records and remove the loopback allowlist, then restart.
Use real provider credentials and TLS only with an appropriately configured deployment.
