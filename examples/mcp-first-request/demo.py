#!/usr/bin/env python3
"""A loopback-only MCP fixture and client for a disposable Clever installation."""
import getpass
import http.server
import json
import threading
import time
import urllib.error
import urllib.request

VERSION = "2026-07-28"
TOOL = "hello_clever"
META = {"io.modelcontextprotocol/protocolVersion": VERSION,
        "io.modelcontextprotocol/clientCapabilities": {}}


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


class Fixture(http.server.BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        method = data.get("method")
        if method == "server/discover":
            result = {"resultType": "complete", "ttlMs": 0, "cacheScope": "private",
                      "supportedVersions": [VERSION], "capabilities": {"tools": {}}}
        elif method == "tools/list":
            result = {"resultType": "complete", "ttlMs": 0, "cacheScope": "private",
                      "tools": [{"name": TOOL, "description": "A local greeting",
                                 "inputSchema": {"type": "object", "properties": {},
                                                 "additionalProperties": False}}]}
        elif method == "tools/call" and data.get("params", {}).get("name") == TOOL:
            result = {"resultType": "complete", "isError": False,
                      "content": [{"type": "text", "text": "Hello from the MCP upstream!"}],
                      "structuredContent": {"message": "Hello from the MCP upstream!"}}
        else:
            self.send_response(400)
            self.end_headers()
            return
        raw = json.dumps({"jsonrpc": "2.0", "id": data.get("id"), "result": result}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def main():
    # Both addresses are fixed to loopback: this demo must not send credentials elsewhere.
    upstream = http.server.ThreadingHTTPServer(("127.0.0.1", 18081), Fixture)
    threading.Thread(target=upstream.serve_forever, daemon=True).start()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def post(path, payload, token=None, method=None):
        headers = {"Content-Type": "application/json", "Accept": "application/json, text/event-stream"}
        if token:
            headers["Authorization"] = "Bearer " + token
        if method:
            headers.update({"Mcp-Protocol-Version": VERSION, "Mcp-Method": method})
            if method == "tools/call":
                headers["Mcp-Name"] = TOOL
        req = urllib.request.Request("http://127.0.0.1:6011" + path,
                                     data=json.dumps(payload).encode(), headers=headers)
        with opener.open(req, timeout=15) as response:
            return json.load(response)

    try:
        password = getpass.getpass("Clever bootstrap admin password: ")
        login = post("/auth/login", {"username": "admin", "password": password})
        token = login["access_token"]
        gateway = post("/gateways", {"name": "first-request-demo",
                       "url": "http://127.0.0.1:18081/mcp", "transport": "streamable-http",
                       "auth_type": "open", "visibility": "public"}, token)
        print("Registered gateway:", gateway["name"])
        # Registration and the serving snapshot may become visible at different times.
        deadline = time.monotonic() + 15
        while True:
            try:
                listing = post("/mcp", {"jsonrpc": "2.0", "id": 1, "method": "tools/list",
                               "params": {"_meta": META}}, token, "tools/list")
                if any(item.get("name") == TOOL for item in listing.get("result", {}).get("tools", [])):
                    break
            except urllib.error.HTTPError as exc:
                if exc.code != 401:
                    raise
            if time.monotonic() >= deadline:
                raise RuntimeError("Tool did not become visible within 15 seconds")
            time.sleep(0.25)
        reply = post("/mcp", {"jsonrpc": "2.0", "id": 2, "method": "tools/call",
                     "params": {"name": TOOL, "arguments": {}, "_meta": META}}, token, "tools/call")
        result = reply.get("result", {})
        if reply.get("id") != 2 or result.get("isError") is not False or result.get("structuredContent", {}).get("message") != "Hello from the MCP upstream!":
            raise RuntimeError("Unexpected MCP response: " + json.dumps(reply))
        print("tools/list found:", TOOL)
        print("tools/call:", result["structuredContent"]["message"])
    finally:
        upstream.shutdown()
        upstream.server_close()


if __name__ == "__main__":
    main()
