# One gateway, two MCP endpoints

Register two fictional MCP endpoints with Clever, discover both tools at `/mcp`, and
call each tool through that single entrance. Two separate local Python fixture servers provide the endpoints; they are not
third-party MCP servers. No API key is needed.

## Run it

1. Follow the [JVM Quick Start](../../README.md#quick-start) for the published
   **0.3.42** distribution and a fresh, disposable local H2 database. Before starting
   Clever, add the following to its private `conf/clever.properties` (restart Clever
   if it is already running):

   ```properties
   clever.upstream.allowed.private.hosts=127.0.0.1
   ```

   This trusts **every service** on that loopback address, not just this fixture.
   Use it only for a disposable local installation. Keep authentication enabled and
   bind Clever to `127.0.0.1`.
2. Start `./bin/clever run` and check `/health`. The example needs Python 3 and free local ports 18081 and 18084. From a checkout of this repository in a second terminal:

   ```sh
   python3 examples/mcp-first-request/demo.py
   ```

   Enter the `admin` password from your local `conf/clever.properties` at the prompt.
   Passwords and session tokens are held in memory and are not printed.

## Expected result

```text
tools/list found: demo_weather, demo_inventory_remote
tools/call: demo_weather
tools/call: demo_inventory_remote
```

The fixture stops on exit. Gateway records named `demo_weather` and
`demo_inventory_remote` remain in the local database; delete them in the console before
repeating, or use a fresh installation. Stop Clever and remove the disposable data when
finished. If retaining the installation, remove the loopback allowlist and restart it.
Loopback HTTP and this fixture are for local demonstration, not production.
