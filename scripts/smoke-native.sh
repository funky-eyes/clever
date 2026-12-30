#!/usr/bin/env sh
set -eu

EXE=${1:-core/target/clever}
# At exact release-candidate time, exercise the *installed* distribution.
# It must launch the same shaded JAR or Native binary that was independently
# verified. This replaces rather than duplicates the full protocol suite.
case "${CLEVER_SMOKE_DISTRIBUTION:-false}" in
  true)
    case "$EXE" in
      */bin/clever) ;;
      *) echo "Distribution smoke requires the extracted bin/clever launcher" >&2; exit 2 ;;
    esac
    if [ ! -x "$EXE" ]; then
      echo "Distribution launcher is missing or not executable: $EXE" >&2
      exit 2
    fi
    base=$(CDPATH= cd -- "$(dirname -- "$EXE")/.." && pwd -P)
    if [ ! -r "$base/meta/runtime" ]; then
      echo "Distribution runtime metadata is missing" >&2
      exit 2
    fi
    read -r package_kind < "$base/meta/runtime"
    case "${CLEVER_SMOKE_RUNTIME:-native}" in
      jvm)
        if [ "$package_kind" != jvm ] || [ ! -s "$base/lib/clever-core.jar" ]; then
          echo "Distribution JVM runtime/payload mismatch" >&2
          exit 2
        fi
        set -- "$EXE" run
        ;;
      native)
        if [ "$package_kind" != aot ] || [ ! -x "$base/bin/clever-server" ]; then
          echo "Distribution Native runtime/payload mismatch" >&2
          exit 2
        fi
        # Never drop strict Native metadata error reporting in the package path.
        set -- "$EXE" run -XX:MissingRegistrationReportingMode=Exit
        ;;
      *) echo "CLEVER_SMOKE_RUNTIME must be native or jvm" >&2; exit 2 ;;
    esac
    ;;
  false)
    # Historical raw-payload diagnostics remain available. JVM tests require a
    # .jar and strict Native diagnostics require a runnable executable.
    case "${CLEVER_SMOKE_RUNTIME:-native}" in
      native)
        if [ ! -x "$EXE" ]; then
          echo "Native executable is missing or not executable: $EXE" >&2
          exit 2
        fi
        set -- "$EXE" -XX:MissingRegistrationReportingMode=Exit
        ;;
      jvm)
        case "$EXE" in
          *.jar) ;;
          *) echo "JVM runtime smoke requires a .jar artifact: $EXE" >&2; exit 2 ;;
        esac
        if [ ! -f "$EXE" ] || [ ! -r "$EXE" ]; then
          echo "JVM runtime JAR is missing or unreadable: $EXE" >&2
          exit 2
        fi
        if ! command -v java >/dev/null 2>&1; then
          echo "java is required for the packaged JVM runtime smoke" >&2
          exit 2
        fi
        if [ -n "${CLEVER_MYSQL_DRIVER_JAR:-}" ]; then
          case "$CLEVER_MYSQL_DRIVER_JAR" in
            /*) ;;
            *) echo "CLEVER_MYSQL_DRIVER_JAR must be absolute" >&2; exit 2 ;;
          esac
          case "$CLEVER_MYSQL_DRIVER_JAR" in
            *:*) echo "CLEVER_MYSQL_DRIVER_JAR cannot contain classpath separator" >&2; exit 2 ;;
            *.jar) ;;
            *) echo "CLEVER_MYSQL_DRIVER_JAR must be a .jar" >&2; exit 2 ;;
          esac
          if [ -L "$CLEVER_MYSQL_DRIVER_JAR" ] ||
             [ ! -f "$CLEVER_MYSQL_DRIVER_JAR" ] ||
             [ ! -r "$CLEVER_MYSQL_DRIVER_JAR" ] ||
             [ ! -s "$CLEVER_MYSQL_DRIVER_JAR" ]; then
            echo "CLEVER_MYSQL_DRIVER_JAR must be a readable regular non-symlink JAR" >&2
            exit 2
          fi
          set -- java -cp "$EXE:$CLEVER_MYSQL_DRIVER_JAR" icu.funkye.clever.CleverApplication
        else
          set -- java -jar "$EXE"
        fi
        ;;
      *) echo "CLEVER_SMOKE_RUNTIME must be native or jvm" >&2; exit 2 ;;
    esac
    ;;
  *)
    echo "CLEVER_SMOKE_DISTRIBUTION must be true or false" >&2
    exit 2
    ;;
esac
if ! command -v curl >/dev/null 2>&1; then
  echo "curl is required for the native smoke gate" >&2
  exit 2
fi
if ! command -v python3 >/dev/null 2>&1; then
  echo "python3 is required for the Native Logback startup gate" >&2
  exit 2
fi

smoke_curl() {
  # Never send exact-candidate loopback probes through ambient proxies.
  # Bound each TCP connection and response; callers may override --max-time.
  set -- --noproxy '*' --connect-timeout 2 --max-time 5 "$@"
  case "$BASE_URL" in
    https://*) command curl --cacert "$CLEVER_TLS_CERT" "$@" ;;
    http://*) command curl "$@" ;;
  esac
}

SMOKE_TOKEN=${CLEVER_SMOKE_AUTH_TOKEN:-${CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN:-}}
if [ -z "$SMOKE_TOKEN" ]; then
  echo "CLEVER_MANAGEMENT_BOOTSTRAP_TOKEN or CLEVER_SMOKE_AUTH_TOKEN is required for native protocol smoke" >&2
  exit 2
fi
if [ "${CLEVER_AUTH_REQUIRED:-true}" != "true" ]; then
  echo "Native release smoke requires CLEVER_AUTH_REQUIRED=true" >&2
  exit 2
fi

PORT=${CLEVER_PORT:-6011}
BASE_URL=${CLEVER_SMOKE_BASE_URL:-http://127.0.0.1:$PORT}
# A release smoke must verify the real TCP TLS peer, never curl -k.
if [ "${CLEVER_SMOKE_INSECURE_TLS:-false}" = "true" ]; then
  echo "Insecure TLS bypass is forbidden in release smoke" >&2
  exit 2
fi
case "$BASE_URL" in
  https://*)
    if [ -z "${CLEVER_TLS_CERT:-}" ] || [ ! -r "$CLEVER_TLS_CERT" ]; then
      echo "HTTPS smoke requires a readable CLEVER_TLS_CERT trust anchor" >&2
      exit 2
    fi
    ;;
  http://*)
    if [ -n "${CLEVER_TLS_CERT:-}" ] && [ -n "${CLEVER_TLS_KEY:-}" ]; then
      echo "TLS is configured but CLEVER_SMOKE_BASE_URL uses HTTP" >&2
      exit 2
    fi
    ;;
  *)
    echo "CLEVER_SMOKE_BASE_URL must use http:// or https://" >&2
    exit 2
    ;;
esac
# A release probe must exercise the server launched by this script, not a
# different HTTP listener selected through a misconfigured base URL.
case "$BASE_URL" in
  "https://127.0.0.1:$PORT"|"https://localhost:$PORT"|"http://127.0.0.1:$PORT"|"http://localhost:$PORT") ;;
  *)
    echo "Native smoke base URL must use the configured loopback TCP port $PORT" >&2
    exit 2
    ;;
esac
if [ "${CLEVER_SMOKE_SESSION_LOGIN:-false}" = "true" ]; then
  if [ -z "${CLEVER_JWT_SECRET:-}" ] || [ -z "${CLEVER_BOOTSTRAP_ADMIN_USERNAME:-}" ] ||
     [ -z "${CLEVER_BOOTSTRAP_ADMIN_PASSWORD:-}" ]; then
    echo "Native session smoke requires configured JWT and bootstrap admin credentials" >&2
    exit 2
  fi
  case "$BASE_URL" in
    https://*) ;;
    *) echo "Native session smoke requires loopback HTTPS" >&2; exit 2 ;;
  esac
fi
LOG=${CLEVER_SMOKE_LOG:-/tmp/clever-native-startup.txt}
LOG_CHECK=$LOG
SMOKE_LOG_DIRECTORY=""
HEALTH=/tmp/clever-native-health.json
ROOT_HEADERS=/tmp/clever-native-root.headers
CONSOLE=/tmp/clever-native-console.html
rm -f "$LOG" "$HEALTH" "$ROOT_HEADERS" "$CONSOLE"

# Fail closed if HTTP/3 is enabled without a real HTTP/3 probe.
if [ "${CLEVER_HTTP3_ENABLED:-false}" = "true" ] && [ -z "${CLEVER_SMOKE_HTTP3_PORT:-}" ]; then
  echo "HTTP/3 enabled but CLEVER_SMOKE_HTTP3_PORT was not configured" >&2
  exit 2
fi
if [ -n "${CLEVER_SMOKE_HTTP3_PORT:-}" ]; then
  # Probe the exact configured Native QUIC listener, never a different host.
  expected_http3_port=${CLEVER_HTTP3_PORT:-$PORT}
  case "$expected_http3_port" in
    *[!0-9]*|'')
      echo "Invalid CLEVER_HTTP3_PORT for Native release smoke" >&2
      exit 2
      ;;
  esac
  if [ "${#expected_http3_port}" -gt 5 ] ||
     [ "$expected_http3_port" -lt 1 ] ||
     [ "$expected_http3_port" -gt 65535 ]; then
    echo "Invalid CLEVER_HTTP3_PORT for Native release smoke" >&2
    exit 2
  fi
  if [ "$CLEVER_SMOKE_HTTP3_PORT" != "$expected_http3_port" ]; then
    echo "Native HTTP/3 probe port must match CLEVER_HTTP3_PORT=$expected_http3_port" >&2
    exit 2
  fi
  # Pin the tested listener even if an installation properties file specifies a different port.
  CLEVER_HTTP3_PORT=$expected_http3_port
  export CLEVER_HTTP3_PORT
  if [ "${CLEVER_SMOKE_HTTP3_HOST:-127.0.0.1}" != "127.0.0.1" ]; then
    echo "Native HTTP/3 probe must target the loopback host 127.0.0.1" >&2
    exit 2
  fi
  HTTP3_PYTHON=${CLEVER_SMOKE_PYTHON:-python3}
  if ! "$HTTP3_PYTHON" -c 'import aioquic' >/dev/null 2>&1; then
    echo "The HTTP/3 release smoke requires aioquic in CLEVER_SMOKE_PYTHON" >&2
    exit 2
  fi
  # The signed localhost certificate is pinned as the trust anchor for QUIC.
  # A successful encrypted handshake without peer identity verification is
  # not sufficient release evidence.
  if [ -z "${CLEVER_TLS_CERT:-}" ] || [ ! -r "$CLEVER_TLS_CERT" ]; then
    echo "The HTTP/3 release smoke requires a readable CLEVER_TLS_CERT trust anchor" >&2
    exit 2
  fi
fi

# Keep the liveness/shutdown contract: timeout must terminate a healthy server
# only after the entire protocol/tool suite has exercised the running process.
# JVM integration can need a longer bound than the default Native 30s window.
SMOKE_DURATION=${CLEVER_SMOKE_DURATION_SECONDS-30}
case "$SMOKE_DURATION" in
  ''|*[!0-9]*) echo "Invalid CLEVER_SMOKE_DURATION_SECONDS" >&2; exit 2 ;;
esac
if [ "${#SMOKE_DURATION}" -gt 3 ] || [ "$SMOKE_DURATION" -lt 15 ] || [ "$SMOKE_DURATION" -gt 180 ]; then
  echo "CLEVER_SMOKE_DURATION_SECONDS must be between 15 and 180" >&2
  exit 2
fi
if [ "${CLEVER_SMOKE_DISTRIBUTION:-false}" = "true" ]; then
  SMOKE_LOG_DIRECTORY=$(mktemp -d "${TMPDIR:-/tmp}/clever-smoke-logs.XXXXXX")
  CLEVER_LOG_HOME=$SMOKE_LOG_DIRECTORY
  export CLEVER_LOG_HOME
  LOG_CHECK="$SMOKE_LOG_DIRECTORY/clever.log"
fi
set +e
if command -v timeout >/dev/null 2>&1; then
  timeout --kill-after=10s "${SMOKE_DURATION}s" "$@" >"$LOG" 2>&1 &
elif command -v gtimeout >/dev/null 2>&1; then
  gtimeout --kill-after=10s "${SMOKE_DURATION}s" "$@" >"$LOG" 2>&1 &
else
  python3 scripts/smoke_timeout.py "$SMOKE_DURATION" 10 "$@" >"$LOG" 2>&1 &
fi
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
  if [ -n "$SMOKE_LOG_DIRECTORY" ]; then
    rm -rf "$SMOKE_LOG_DIRECTORY"
  fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

ready=0
attempt=0
# GraalVM 25 JAR startup includes fresh MySQL migrations; allow a bounded
# longer readiness window without weakening the default Native smoke.
ready_attempts=20
if [ "${CLEVER_SMOKE_RUNTIME:-native}" = "jvm" ]; then
  ready_attempts=60
fi
while [ "$attempt" -lt "$ready_attempts" ]; do
  if ! kill -0 "$RUNNER" 2>/dev/null; then
    break
  fi
  # Curl -f accepts redirects as success. Require the actual HTTP 200 and
  # ignore incomplete/timed-out transfers, not just a valid-looking body.
  health_status=$(smoke_curl -sS -o "$HEALTH" -w '%{http_code}' "$BASE_URL/health" 2>/dev/null) || health_status=""
  if [ "$health_status" = "200" ]; then
    ready=1
    break
  fi
  attempt=$((attempt + 1))
  sleep 0.5
done

if [ "$ready" -ne 1 ]; then
  echo "Native server did not become healthy" >&2
  cat "$LOG" >&2 || true
  if [ "$LOG_CHECK" != "$LOG" ]; then cat "$LOG_CHECK" >&2 || true; fi
  # The EXIT trap terminates the running server; waiting here would stall
  # until the full timeout after the readiness budget is exhausted.
  exit 1
fi

# A grep hit inside error text or duplicated JSON members is not health evidence.
python3 scripts/verify_native_smoke_response.py --file "$HEALTH" --kind health --http-status 200
# The HTTP listener may be healthy even if GraalVM failed to configure Logback.
python3 scripts/verify_logback_startup.py --log "$LOG_CHECK" --tcp-port "$PORT"

# A Native binary that only accepts the bootstrap token has not proven JWT,
# PBKDF2, durable session lookup or immediate revocation compatibility.
if [ "${CLEVER_SMOKE_SESSION_LOGIN:-false}" = "true" ]; then
  python3 scripts/smoke_session_auth.py
fi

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
  # UDP bind is only a preflight. Prove QUIC/TLS, h3 ALPN, and HTTP/3 MCP routing.
  "$HTTP3_PYTHON" scripts/smoke_http3.py \
    --host "${CLEVER_SMOKE_HTTP3_HOST:-127.0.0.1}" \
    --port "$CLEVER_SMOKE_HTTP3_PORT" \
    --ca-cert "$CLEVER_TLS_CERT"
fi

smoke_curl -fsS -D "$ROOT_HEADERS" -o /dev/null "$BASE_URL/"
grep -Eiq '^location:[[:space:]]*/console/[[:space:]]*$' "$ROOT_HEADERS"

smoke_curl -fsS "$BASE_URL/console/" >"$CONSOLE"
test -s "$CONSOLE"
grep -Eiq '<!doctype html|<html' "$CONSOLE"
# A 200 HTML shell is insufficient if its built Vite assets return 404 or
# an HTML fallback. Probe the real candidate JVM/Native HTTPS listener.
console_assets=$(python3 scripts/verify_console_assets.py --html "$CONSOLE") || exit 1
while IFS= read -r asset_path; do
  asset_metrics=$(smoke_curl -sS -o /dev/null \
    -w '%{http_code}|%{content_type}|%{size_download}' \
    "$BASE_URL$asset_path") || {
      echo "Console asset request failed: $asset_path" >&2
      exit 1
    }
  asset_status=${asset_metrics%%|*}
  asset_rest=${asset_metrics#*|}
  asset_type=${asset_rest%%|*}
  asset_bytes=${asset_rest#*|}
  if [ "$asset_status" != "200" ]; then
    echo "Console asset HTTP status is not 200: $asset_path $asset_status" >&2
    exit 1
  fi
  case "$asset_bytes" in
    ''|*[!0-9]*) echo "Invalid console asset size: $asset_path" >&2; exit 1 ;;
  esac
  if [ "$asset_bytes" -lt 1 ]; then
    echo "Console asset is empty: $asset_path" >&2
    exit 1
  fi
  case "$asset_path" in
    *.js)
      case "$asset_type" in
        application/javascript*|text/javascript*) ;;
        *) echo "Console JavaScript MIME mismatch: $asset_path $asset_type" >&2; exit 1 ;;
      esac
      ;;
    *.css)
      case "$asset_type" in
        text/css*) ;;
        *) echo "Console CSS MIME mismatch: $asset_path $asset_type" >&2; exit 1 ;;
      esac
      ;;
    *) echo "Unrecognized console asset: $asset_path" >&2; exit 1 ;;
  esac
done <<EOF
$console_assets
EOF

# Every positive Native smoke response must have its actual HTTP status
# checked before parsing its untrusted JSON body. Never infer success from grep.
smoke_response() {
  response_file=$1
  expected_status=$2
  shift 2
  actual_status=$(smoke_curl -sS --max-time 8 -o "$response_file" -w '%{http_code}' "$@")
  if [ "$actual_status" != "$expected_status" ]; then
    echo "Native response: expected HTTP $expected_status for $response_file, got $actual_status" >&2
    return 1
  fi
}

MCP_DISCOVERY=/tmp/clever-native-mcp-discovery.json
MCP_TOOLS=/tmp/clever-native-mcp-tools.json
MCP_META='"_meta":{"io.modelcontextprotocol/protocolVersion":"2026-07-28","io.modelcontextprotocol/clientCapabilities":{}}'

expect_unauthorized() {
  if [ "$2" != "401" ]; then
    echo "$1: expected HTTP 401, got $2" >&2
    exit 1
  fi
}
MCP_AUTH_PROBE="{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"server/discover\",\"params\":{${MCP_META}}}"
unauth_mcp=$(smoke_curl -sS --max-time 8 -o /dev/null -w '%{http_code}' \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: server/discover' \
  --data "$MCP_AUTH_PROBE" "$BASE_URL/mcp")
expect_unauthorized "MCP without Bearer" "$unauth_mcp"
invalid_mcp=$(smoke_curl -sS --max-time 8 -o /dev/null -w '%{http_code}' \
  -H 'authorization: Bearer clever-smoke-invalid-token' \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: server/discover' \
  --data "$MCP_AUTH_PROBE" "$BASE_URL/mcp")
expect_unauthorized "MCP with invalid Bearer" "$invalid_mcp"
unauth_management=$(smoke_curl -sS --max-time 8 -o /dev/null -w '%{http_code}' "$BASE_URL/tools")
expect_unauthorized "Management without Bearer" "$unauth_management"

smoke_response "$MCP_DISCOVERY" 200 \
  -H "authorization: Bearer $SMOKE_TOKEN" \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: server/discover' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp"
python3 scripts/verify_native_smoke_response.py --file "$MCP_DISCOVERY" --kind mcp-discover --id 1 --http-status 200

smoke_response "$MCP_TOOLS" 200 \
  -H "authorization: Bearer $SMOKE_TOKEN" \
  -H 'content-type: application/json; charset=utf-8' \
  -H 'accept: application/json, text/event-stream' \
  -H 'mcp-protocol-version: 2026-07-28' \
  -H 'mcp-method: tools/list' \
  --data "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
  "$BASE_URL/mcp"
python3 scripts/verify_native_smoke_response.py --file "$MCP_TOOLS" --kind mcp-list --id 2 --http-status 200

smoke_monotonic_ns() {
  python3 -c 'import time; print(time.monotonic_ns())'
}

smoke_wait_for_tool() {
  list_file=$1
  list_id=$2
  tool_name=$3
  # Management writes commit before the serving MCP snapshot refreshes.
  # Allow the read-only probe to retry if the serving generation changes mid-list.
  list_start=$(smoke_monotonic_ns) || return 1
  list_deadline=$((list_start + 5000000000))
  while :; do
    list_status=$(smoke_curl -sS --max-time 2 -o "$list_file" -w '%{http_code}' \
      -H "authorization: Bearer $SMOKE_TOKEN" \
      -H 'content-type: application/json; charset=utf-8' \
      -H 'accept: application/json, text/event-stream' \
      -H 'mcp-protocol-version: 2026-07-28' \
      -H 'mcp-method: tools/list' \
      --data "{\"jsonrpc\":\"2.0\",\"id\":$list_id,\"method\":\"tools/list\",\"params\":{${MCP_META}}}" \
      "$BASE_URL/mcp") || return 1
    if python3 scripts/verify_native_smoke_response.py --file "$list_file" --kind mcp-list \
      --id "$list_id" --http-status "$list_status" --expected-name "$tool_name" --wait-for-tool; then
      return 0
    else
      [ "$?" -eq 3 ] || return 1
    fi
    list_now=$(smoke_monotonic_ns) || return 1
    list_remaining=$((list_deadline - list_now))
    if [ "$list_remaining" -le 0 ]; then
      echo "Native response smoke FAILED: tools/list did not surface $tool_name within the snapshot window" >&2
      return 1
    fi
    # Shorten the last 250 ms pause to sample the end of the full five-second window.
    if [ "$list_remaining" -gt 250000000 ]; then
      list_remaining=250000000
    fi
    sleep "$(printf '0.%09d' "$list_remaining")" || return 1
  done
}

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
  smoke_response "$TOOL_CREATE" 201 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"name\":\"native_smoke_local\",\"url\":\"http://127.0.0.1:$MOCK_PORT/payload.json\",\"request_type\":\"GET\",\"visibility\":\"public\",\"input_schema\":{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}}" \
    "$BASE_URL/tools"
  python3 scripts/verify_native_smoke_response.py --file "$TOOL_CREATE" --kind tool-create --http-status 201 --expected-name native_smoke_local

  smoke_wait_for_tool "$TOOL_LIST" 3 native_smoke_local

  smoke_response "$TOOL_CALL" 200 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: native_smoke_local' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"native_smoke_local\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp"
  python3 scripts/verify_native_smoke_response.py --file "$TOOL_CALL" --kind mcp-call --id 4 --http-status 200 --expected-source native-smoke

  # Verify the locally-registered fixture via an independent QUIC connection.
  # This must cross HTTP/3 -> MCP routing -> Local Tool upstream -> response.
  if [ -n "${CLEVER_SMOKE_HTTP3_PORT:-}" ]; then
    "$HTTP3_PYTHON" scripts/smoke_http3.py \
      --host "${CLEVER_SMOKE_HTTP3_HOST:-127.0.0.1}" \
      --port "$CLEVER_SMOKE_HTTP3_PORT" \
      --ca-cert "$CLEVER_TLS_CERT" \
      --expect-tool native_smoke_local \
      --expect-source native-smoke
  fi

  GATEWAY_CREATE=/tmp/clever-native-gateway-create.json
  FEDERATED_LIST=/tmp/clever-native-federated-list.json
  FEDERATED_CALL=/tmp/clever-native-federated-call.json
  smoke_response "$GATEWAY_CREATE" 200 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"name\":\"native_smoke_gateway\",\"url\":\"http://127.0.0.1:$MOCK_PORT/mcp\",\"transport\":\"streamable-http\",\"auth_type\":\"open\",\"visibility\":\"public\"}" \
    "$BASE_URL/gateways"
  python3 scripts/verify_native_smoke_response.py --file "$GATEWAY_CREATE" --kind gateway-create --http-status 200 --expected-name native_smoke_gateway

  smoke_wait_for_tool "$FEDERATED_LIST" 5 remote_smoke

  smoke_response "$FEDERATED_CALL" 200 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: remote_smoke' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"remote_smoke\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp"
  python3 scripts/verify_native_smoke_response.py --file "$FEDERATED_CALL" --kind mcp-call --id 6 --http-status 200 --expected-source federated-native-smoke

  OPENAPI_IMPORT=/tmp/clever-native-openapi-import.json
  OPENAPI_LIST=/tmp/clever-native-openapi-list.json
  OPENAPI_CALL=/tmp/clever-native-openapi-call.json
  smoke_response "$OPENAPI_IMPORT" 201 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    --data "{\"openapi\":\"3.0.3\",\"info\":{\"title\":\"Native Smoke\",\"version\":\"1\"},\"servers\":[{\"url\":\"http://127.0.0.1:$MOCK_PORT\"}],\"paths\":{\"/openapi-payload.json\":{\"get\":{\"operationId\":\"openapi_smoke\",\"responses\":{\"200\":{\"description\":\"ok\",\"content\":{\"application/json\":{\"schema\":{\"type\":\"object\",\"properties\":{\"source\":{\"type\":\"string\"},\"ok\":{\"type\":\"boolean\"}},\"required\":[\"source\",\"ok\"]}}}}}}}}}" \
    "$BASE_URL/tools/import-openapi"
  python3 scripts/verify_native_smoke_response.py --file "$OPENAPI_IMPORT" --kind openapi-import --http-status 201 --expected-name openapi_smoke

  smoke_wait_for_tool "$OPENAPI_LIST" 8 openapi_smoke

  smoke_response "$OPENAPI_CALL" 200 \
    -H "authorization: Bearer $SMOKE_TOKEN" \
    -H 'content-type: application/json; charset=utf-8' \
    -H 'accept: application/json, text/event-stream' \
    -H 'mcp-protocol-version: 2026-07-28' \
    -H 'mcp-method: tools/call' \
    -H 'mcp-name: openapi_smoke' \
    --data "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"openapi_smoke\",\"arguments\":{},${MCP_META}}}" \
    "$BASE_URL/mcp"
  python3 scripts/verify_native_smoke_response.py --file "$OPENAPI_CALL" --kind mcp-call --id 7 --http-status 200 --expected-source openapi-native-smoke --require-output-schema
fi

set +e
wait "$RUNNER"
status=$?
set -e
# Preserve the EXIT trap after a successful timeout: the mock upstream
# process and its temporary fixture must be cleaned on every exit path.
# GNU timeout returns 124 when the server remained alive for the full window and
# then handled TERM before the hard-kill deadline. Any earlier exit or forced
# kill is a release blocker.
if [ "$status" -ne 124 ]; then
  cat "$LOG" >&2 || true
  exit 1
fi
