# First MCP request through Clever

This local demonstration registers a small Python MCP fixture with Clever, discovers its
`hello_clever` tool, and calls it through Clever's `/mcp` endpoint. The fixture is a
minimal test server, not a production MCP implementation. No model provider or API key
is needed. The procedure is for the published **0.3.42 JVM** package, using the root
[Quick start](../../README.md#quick-start), a fresh local H2 database and Python 3.

1. Follow the Quick start to download and verify the release and create the local
   `conf/clever.properties`. Before starting Clever, append this line to that file
   (if Clever is already running, restart it after making the change):

   ```properties
   clever.upstream.allowed.private.hosts=127.0.0.1
   ```

   This explicitly trusts **all services on that loopback address**, not just this
   fixture. Use it only for a disposable local installation; remove it and restart
   Clever after the demo if you keep the installation.
   Keep Clever bound to `127.0.0.1` and leave authentication enabled.

2. Start `./bin/clever run` from the unpacked installation and check `/health` as in
   the Quick start. Leave it running. Make sure ports 6011 and 18081 are free before
   starting. The fixture binds only to `127.0.0.1:18081`.
3. Download or clone this repository at the revision containing this example. In a
   second terminal, from its root, run:

   ```sh
   python3 examples/mcp-first-request/demo.py
   ```

   Enter the bootstrap `admin` password from the local `conf/clever.properties` when
   prompted. The password and resulting session token are held in memory only. The
   script registers `first-request-demo`, waits for the serving snapshot, and prints:

   ```text
   Registered gateway: first-request-demo
   tools/list found: hello_clever
   tools/call: Hello from the MCP upstream!
   ```

The fixture stops when the script exits, but the Gateway registration remains in the
local database. Delete `first-request-demo` in the console before repeating, or use a
fresh disposable installation. Stop Clever and remove the temporary installation and
its data when finished. This demo uses loopback HTTP and is not a production deployment
recipe. For production, configure TLS, durable storage, and narrowly trusted upstreams.
