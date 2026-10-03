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

PORT=${CLEVER_PORT:-8080}
BASE_URL=${CLEVER_SMOKE_BASE_URL:-http://127.0.0.1:$PORT}
LOG=${CLEVER_SMOKE_LOG:-/tmp/clever-native-startup.txt}
HEALTH=/tmp/clever-native-health.json
ROOT_HEADERS=/tmp/clever-native-root.headers
CONSOLE=/tmp/clever-native-console.html
rm -f "$LOG" "$HEALTH" "$ROOT_HEADERS" "$CONSOLE"

# Keep the prior liveness/shutdown contract: timeout must be the component that
# terminates a server which stayed healthy through the smoke window.
set +e
CLEVER_AUTH_REQUIRED=${CLEVER_SMOKE_AUTH_REQUIRED:-false} \
  timeout --kill-after=10s 12s "$EXE" >"$LOG" 2>&1 &
RUNNER=$!
set -e

cleanup() {
  if kill -0 "$RUNNER" 2>/dev/null; then
    kill "$RUNNER" 2>/dev/null || true
  fi
}
trap cleanup EXIT INT TERM

ready=0
attempt=0
while [ "$attempt" -lt 20 ]; do
  if ! kill -0 "$RUNNER" 2>/dev/null; then
    break
  fi
  if curl -fsS "$BASE_URL/health" >"$HEALTH" 2>/dev/null; then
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

curl -fsS -D "$ROOT_HEADERS" -o /dev/null "$BASE_URL/"
grep -Eiq '^location:[[:space:]]*/console/[[:space:]]*$' "$ROOT_HEADERS"

curl -fsS "$BASE_URL/console/" >"$CONSOLE"
test -s "$CONSOLE"
grep -Eiq '<!doctype html|<html' "$CONSOLE"

MCP_DISCOVERY=/tmp/clever-native-mcp-discovery.json
MCP_TOOLS=/tmp/clever-native-mcp-tools.json
MCP_META='"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}'

curl -fsS \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: server/discover' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp" >"$MCP_DISCOVERY"
grep -q '"resultType":"complete"' "$MCP_DISCOVERY"
grep -q '"supportedVersions":\["2026-07-28"\]' "$MCP_DISCOVERY"

curl -fsS \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: tools/list' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp" >"$MCP_TOOLS"
grep -q '"resultType":"complete"' "$MCP_TOOLS"
grep -q '"tools":\[' "$MCP_TOOLS"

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
