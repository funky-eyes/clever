# Turn a REST API into an MCP tool

Import an OpenAPI document into Clever, discover the generated `demo_inventory` tool,
and call it through `/mcp`. The REST endpoint is a small local fixture that returns
fictional inventory data; the request passes through the real Clever JVM gateway.

## Run it

1. Start the published **0.3.42 JVM** distribution with a fresh local H2 database
   using the [Quick Start](../../README.md#quick-start). Before starting, add this
   to the private `conf/clever.properties`; restart if Clever is already running:

   ```properties
   clever.upstream.allowed.private.hosts=127.0.0.1
   ```

   This trusts **all services** on that loopback address. Use a disposable local
   installation, keep authentication enabled, and bind Clever to `127.0.0.1`.
2. With Python 3 and port 18083 free, run this from a checkout of the repository:

   ```sh
   python3 examples/openapi-to-mcp/demo.py
   ```

   Enter the local bootstrap admin password at the prompt. The script imports the
   OpenAPI schema defined in [`demo.py`](demo.py), then waits for and calls the tool.
   The password and session token remain in memory and are not printed.

## Expected result

```text
OpenAPI imported; MCP tool discovered: demo_inventory
tools/call: {"item": "notebook", "available": true}
```

The fixture stops on exit but the imported `demo_inventory` tool remains in the local
database. Delete it in the console before repeating, or use a fresh installation.
Stop Clever and remove the disposable data when done. If retaining the installation,
remove the loopback allowlist and restart. This is a local demonstration, not a
production security configuration.
