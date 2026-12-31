# Let an agent check stock without reserving it

English · [简体中文](INVENTORY.zh-CN.md)

A support agent needs to answer “How many notebooks are left?” The inventory API
also accepts reservations. If the agent knows the name of the reservation tool,
can it place an order anyway?

## Try the two operations

[Start the disposable Docker demo](README.md#start). By default the launcher downloads
a pinned, published JVM package. To preview 0.4.0, pass the local candidate archive
and its reviewed SHA-256 digest to `--candidate`.

Both options use a local inventory service and a short-lived workload credential.
No model account is needed. In another terminal, repeat the check at any time
during the first hour.

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

| Request with the reader credential | What to look for |
| --- | --- |
| List tools on the assigned virtual server | Only `check_inventory` |
| Call `check_inventory` | 12 notebooks, zero writes |
| Call `reserve_item` by name on that server | JSON-RPC error `-32602`, unknown tool |
| Try the same reservation at the root `/mcp` | HTTP 403 |
| Read stock again | 12 notebooks, zero writes |

The two denials answer different questions. The virtual server leaves the write
tool out of its catalog. The workload's server scope also prevents that caller
from using the broader root endpoint. Counting writes at the REST service
lets us check what actually reached it.

## How the example is wired

[The fixture and its OpenAPI document](inventory.py) define two operations on
`/inventory`. GET reads a counter. POST increments the write count and reduces
available stock. Both operations are imported as enabled, public tools in the
disposable gateway. A privileged caller can still use the write tool.

The setup selects the GET tool **by its returned ID** for the
`inventory-reader` virtual server. It gives the workload `servers.use`,
`tools.read` and `tools.execute` on that server scope. The reader receives
a one-hour credential. Only setup uses the administrator session.

## Connect MCP Inspector from the host

Use the same trusted local Docker context from [the quickstart](README.md).
The following subshell copies the demo's private configuration to a temporary
file, uses the Inspector CLI, and removes the file on exit. Keep the file
private. It contains a bearer token. Use a Node.js version supported by
[Inspector 2.19.0](https://github.com/modelcontextprotocol/inspector/releases/tag/2.19.0).
Select `modern` for the demo’s MCP `2026-07-28` protocol.

```sh
(
  set -eu
  umask 077
  cfg=$(mktemp)
  trap 'rm -f "$cfg"' EXIT
  docker exec clever-local-demo cat /tmp/clever-local-demo/inventory.json > "$cfg"
  export MCP_INSPECTOR_SECRET_STORE=memory
  inspect_inventory() {
    npx --yes @modelcontextprotocol/inspector@2.19.0 --cli \
      --config "$cfg" --server inventory --protocol-era modern "$@"
  }
  inspect_inventory --method tools/list
  inspect_inventory --method tools/call --tool-name check_inventory
)
```

Look for `structuredContent` with `item` set to `notebook`, `available` set to
12 and `writes` set to 0. Inspector can reject a tool missing from the list
before sending the call. The Python check above deliberately sends the raw
JSON-RPC call to verify the gateway's answer independently.

This is a local, fictional API. In a deployment, make separate decisions about
tool visibility, credentials, server associations and backend authorization.
A server association does not remove the write operation from the original API.
Stop the demo with `docker stop clever-local-demo` and start it again for a fresh credential.
