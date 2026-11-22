import http.server, socket, sys, signal
signal.signal(signal.SIGTERM, lambda *_: sys.exit(0))
class Handler(http.server.BaseHTTPRequestHandler):
 protocol_version=sys.argv[1]
 def setup(self):
  super().setup(); self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
 def do_GET(self):
  body=b"{\"source\":\"ha-fixture\",\"ok\":true}"
  self.send_response(200); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(body))); self.end_headers(); self.wfile.write(body)
 def log_message(self, *_): pass
class Server(http.server.ThreadingHTTPServer):
 request_queue_size=128
 def __init__(self,*a): self.connections=0; super().__init__(*a)
 def get_request(self):
  conn=super().get_request(); self.connections += 1; return conn
 def handle_error(self,*a): pass
with Server(("192.0.2.1", int(sys.argv[2])),Handler) as server:
 print("READY",flush=True)
 try: server.serve_forever()
 except KeyboardInterrupt: pass
 finally: print("connections",server.connections,flush=True)
