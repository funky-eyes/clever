#!/usr/bin/env sh
set -eu

EXE=${1:-core/target/clever}
if [ ! -x "$EXE" ]; then
  echo "Native executable is missing or not executable: $EXE" >&2
  exit 2
fi
if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required for the native smoke gate" >&2
  exit 2
fi
if ! command -v timeout >/dev/null 2>&1; then
  echo "timeout is required for the native smoke gate" >&2
  exit 2
fi

smoke_curl() {
  if [ "${CLEVER_SMOKE_INSECURE_TLS:-false}" = "true" ]; then
    command curl -k "$@"
  else
    command curl "$@"
  fi
}

SMOKE_TOKEN=${CLEVER_SMOKE_AUTH_TOKEN:-${CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN:-}}
if [ -z "$SMOKE_TOKEN" ]; then
  echo "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN or CLEVER_SMOKE_AUTH_TOKEN is required for native protocol smoke" >&2
  exit 2
fi

PORT=${CLEVER_PORT:-8080}
BASE_URL=${CLEVER_SMOKE_BASE_URL:-http://127.0.0.1:$PORT}
LOG=${CLEVER_SMOKE_LOG:-/tmp/clever-native-startup.txt}
HEALTH=/tmp/clever-native-health.json
ROOT_HEADERS=/tmp/clever-native-root.headers
CONSOLE=/tmp/clever-native-console.html
rm -f "$LOG" "$HEALTH" "$ROOT_HEADERS" "$CONSOLE"

# Keep the liveness/shutdown contract: timeout must be the component that
# terminates a server which stayed healthy through the full protocol/tool smoke window.
set +e
timeout --kill-after=10s 30s "$EXE" -XX:MissingRegistrationReportingMode=Exit >"$LOG" 2>&1 &
RUNNER=$!
set -e

MOCK_PID=""
MOCK_DIR=""

cleanup() {
  if [ -n "$MOCK_PID" ] && kill -0 "$MOCK_PID" 2>/dev/null; then
    kill "$MOCK_PID" 2>/dev/null || true
  fi
  if kill -0 "$RUNNER" 2>/dev/null; then
    kill "$RUNNER" 2>/dev/null || true
  fi
  if [ -n "$MOCK_DIR" ]; then
    rm -rf "$MOCK_DIR"
  fi
}
trap cleanup EXIT INT TERM

ready=0
attempt=0
while [ "$attempt" -lt 20 ]; do
  if ! kill -0 "$RUNNER" 2>/dev/null; then
    break
  fi
  if smoke_curl -fsS "$BASE_URL/health" >"$HEALTH" 2>/dev/null; then
    ready=1
    break
  fi
  attempt=$((attempt + 1))
  sleep 0.5
done

if [ "$ready" -ne 1 ]; then
  echo "Native server did not become healthy" >&2
  cat "$LOG" >&2 || true
  wait "$RUNNER" 2>/dev/null || true
  exit 1
fi

grep -q '"status":"UP"' "$HEALTH"
grep -q '"protocol":"2026-07-28"' "$HEALTH"

if [ -n "${CLEVER_SMOKE_HTTP3_PORT:-}" ]; then
  if ! command -v python3 >/dev/null 2>&1; then
    echo "python3 is required to verify the HTTP/3 UDP listener" >&2
    exit 2
  fi
  python3 - "$CLEVER_SMOKE_HTTP3_PORT" <<'PY'
import pathlib
import sys

port = int(sys.argv[1])
if port < 1 or port > 65535:
    raise SystemExit(f"invalid HTTP/3 port: {port}")

def bound(path):
    try:
        lines = pathlib.Path(path).read_text().splitlines()[1:]
    except FileNotFoundError:
        return False
    for line in lines:
        fields = line.split()
        if len(fields) < 2:
            continue
        try:
            _, port_hex = fields[1].rsplit(":", 1)
            if int(port_hex, 16) == port:
                return True
        except ValueError:
            continue
    return False

if not (bound("/proc/net/udp") or bound("/proc/net/udp6")):
    raise SystemExit(f"HTTP/3 UDP listener is not bound on port {port}")
PY
fi

smoke_curl -fsS -D "$ROOT_HEADERS" -o /dev/null "$BASE_URL/"
grep -Eiq '^location:[[:space:]]*/console/[[:space:]]*$' "$ROOT_HEADERS"

smoke_curl -fsS "$BASE_URL/console/" >"$CONSOLE"
test -s "$CONSOLE"
grep -Eiq '<!doctype html|<html' "$CONSOLE"

MCP_DISCOVERY=/tmp/clever-native-mcp-discovery.json
MCP_TOOLS=/tmp/clever-native-mcp-tools.json
MCP_META='"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}'

smoke_curl -fsS \
  -H "authorization: Bearer $SMOKE_TOKEN" \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: server/discover' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp" >"$MCP_DISCOVERY"
grep -q '"resultType":"complete"' "$MCP_DISCOVERY"
grep -q '"supportedVersions":\["2026-07-28"\]' "$MCP_DISCOVERY"

smoke_curl -fsS \
  -H "authorization: Bearer $SMOKE_TOKEN" \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: tools/list' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp" >"$MCP_TOOLS"
grep -q '"resultType":"complete"' "$MCP_TOOLS"
grep -q '"tools":\[' "$MCP_TOOLS"

if [ "${CLEVER_SMOKE_LOCAL_TOOL:-false}" = "true" ]; then
  if ! command -v python3 >/dev/null 2>&1; then
    echo "python3 is required for the Local Tool native smoke" >&2
    exit 2
  fi
  MOCK_PORT=${CLEVER_SMOKE_UPSTREAM_PORT:-18081}
  MOCK_DIR=$(mktemp -d)
  cat >"$MOCK_DIR/mock_server.py" <<'PY'
import json
import sys
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

port = int(sys.argv[1])

class Handler(BaseHTTPRequestHandler):
    def log_message(self, format, *args):
        pass

    def write_json(self, status, payload):
        data = json.dumps(payload, separators=(",", ":")).encode()
        self.send_response(status)
        self.send_header("content-type", "application/json")
        self.send_header("content-length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self):
        if self.path == "/payload.json":
            self.write_json(200, {"source": "native-smoke", "ok": True})
        elif self.path == "/openapi-payload.json":
            self.write_json(200, {"source": "openapi-native-smoke", "ok": True})
        else:
            self.write_json(404, {"error": "not found"})

    def do_POST(self):
        length = int(self.headers.get("content-length", "0"))
        try:
            request = json.loads(self.rfile.read(length) or b"{}")
        except Exception:
            self.write_json(400, {"error": "invalid json"})
            return

        request_id = request.get("id")
        method = request.get("method")
        if method == "server/discover":
            result = {
                "resultType": "complete",
                "ttlMs": 0,
                "cacheScope": "private",
                "supportedVersions": ["2026-07-28"],
                "capabilities": {"tools": {}},
            }
        elif method == "tools/list":
            result = {
                "resultType": "complete",
                "ttlMs": 0,
                "cacheScope": "private",
                "tools": [{
                    "name": "remote_smoke",
                    "description": "Native federated smoke tool",
                    "inputSchema": {
                        "type": "object",
                        "properties": {},
                        "additionalProperties": False,
                    },
                }],
            }
        elif method == "tools/call":
            if request.get("params", {}).get("name") != "remote_smoke":
                self.write_json(200, {
                    "jsonrpc": "2.0",
                    "id": request_id,
                    "error": {"code": -32601, "message": "unknown tool"},
                })
                return
            result = {
                "resultType": "complete",
                "content": [{"type": "text", "text": "federated-native-smoke"}],
                "structuredContent": {"source": "federated-native-smoke"},
                "isError": False,
            }
        else:
            self.write_json(200, {
                "jsonrpc": "2.0",
                "id": request_id,
                "error": {"code": -32601, "message": "method not found"},
            })
            return

        self.write_json(200, {"jsonrpc": "2.0", "id": request_id, "result": result})

ThreadingHTTPServer(("127.0.0.1", port), Handler).serve_forever()
PY
  python3 "$MOCK_DIR/mock_server.py" "$MOCK_PORT" >/tmp/clever-native-upstream.txt 2>&1 &
  MOCK_PID=$!

  mock_ready=0
  mock_attempt=0
  while [ "$mock_attempt" -lt 20 ]; do
    if ! kill -0 "$MOCK_PID" 2>/dev/null; then
      break
    fi
    if smoke_curl -fsS "http://127.0.0.1:$MOCK_PORT/payload.json" >/dev/null 2>&1; then
      mock_ready=1
      break
    fi
    mock_attempt=$((mock_attempt + 1))
    sleep 0.25
  done
  if [ "$mock_ready" -ne 1 ]; then
    echo "Local Tool smoke upstream did not become healthy" >&2
    cat /tmp/clever-native-upstream.txt >&2 || true
    exit 1
  fi

  TOOL_CREATE=/tmp/clever-native-tool-create.json
  TOOL_LIST=/tmp/clever-native-tool-list.json
  TOOL_CALL=/tmp/clever-native-tool-call.json
  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"name\":\"native_smoke_local\",\"url\":\"http://127.0.0.1:$MOCK_PORT/payload.json\",\"request_type\":\"GET\",\"visibility\":\"public\",\"input_schema\":{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}}" \
    "$BASE_URL/tools" >"$TOOL_CREATE"
  grep -q '"name":"native_smoke_local"' "$TOOL_CREATE"

  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/list' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
    "$BASE_URL/mcp" >"$TOOL_LIST"
  grep -q '"name":"native_smoke_local"' "$TOOL_LIST"

  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: native_smoke_local' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"native_smoke_local\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp" >"$TOOL_CALL"
  grep -q '"resultType":"complete"' "$TOOL_CALL"
  grep -q '"isError":false' "$TOOL_CALL"
  grep -q '"source":"native-smoke"' "$TOOL_CALL"

  GATEWAY_CREATE=/tmp/clever-native-gateway-create.json
  FEDERATED_LIST=/tmp/clever-native-federated-list.json
  FEDERATED_CALL=/tmp/clever-native-federated-call.json
  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"name\":\"native_smoke_gateway\",\"url\":\"http://127.0.0.1:$MOCK_PORT/mcp\",\"transport\":\"streamable-http\",\"auth_type\":\"open\",\"visibility\":\"public\"}" \
    "$BASE_URL/gateways" >"$GATEWAY_CREATE"
  grep -q '"name":"native_smoke_gateway"' "$GATEWAY_CREATE"
  grep -q '"tool_count":1' "$GATEWAY_CREATE"

  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/list' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
    "$BASE_URL/mcp" >"$FEDERATED_LIST"
  grep -q '"name":"remote_smoke"' "$FEDERATED_LIST"

  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: remote_smoke' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"remote_smoke\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp" >"$FEDERATED_CALL"
  grep -q '"resultType":"complete"' "$FEDERATED_CALL"
  grep -q '"isError":false' "$FEDERATED_CALL"
  grep -q '"source":"federated-native-smoke"' "$FEDERATED_CALL"

  OPENAPI_IMPORT=/tmp/clever-native-openapi-import.json
  OPENAPI_CALL=/tmp/clever-native-openapi-call.json
  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"Native Smoke\",\"version\":\"1\"},\"servers\":[{\"url\":\"http://127.0.0.1:$MOCK_PORT\"}],\"paths\":{\"/openapi-payload.json\":{\"get\":{\"operationId\":\"openapi_smoke\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{\"source\":{\"type\":\"string\"},\"ok\":{\"type\":\"boolean\"}},\"required\":[\"source\",\"ok\"]}}}}}}}}}}" \
    "$BASE_URL/tools/import-openapi" >"$OPENAPI_IMPORT"
  grep -q '"openapi_smoke"' "$OPENAPI_IMPORT"

  smoke_curl -fsS \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: openapi_smoke' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"openapi_smoke\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp" >"$OPENAPI_CALL"
  grep -q '"resultType":"complete"' "$OPENAPI_CALL"
  grep -q '"isError":false' "$OPENAPI_CALL"
  grep -q '"outputSchemaValid":true' "$OPENAPI_CALL"
  grep -q '"source":"openapi-native-smoke"' "$OPENAPI_CALL"
fi

set +e
wait "$RUNNER"
status=$?
set -e
trap - EXIT INT TERM

# GNU timeout returns 124 when the server remained alive for the full window and
# then handled TERM before the hard-kill deadline. Any earlier exit or forced
# kill is a release blocker.
if [ "$status" -ne 124 ]; then
  cat "$LOG" >&2 || true
  exit 1
fi
