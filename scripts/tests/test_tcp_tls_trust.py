"""Real loopback HTTPS pinning regressions; never starts Clever or Native Image.

The release workflow creates a fresh self-signed certificate and the smoke
client must trust that exact certificate while still rejecting other peers.
"""

import http.server
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading
import unittest


class TcpTlsPinningTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory()
        cls.addClassCleanup(cls.directory.cleanup)
        root = Path(cls.directory.name)

        def create_cert(prefix):
            cert = root / (prefix + ".pem")
            key = root / (prefix + ".key")
            subprocess.run(
                [
                    "openssl", "req", "-x509", "-newkey", "rsa:2048",
                    "-sha256", "-days", "1", "-nodes",
                    "-keyout", str(key), "-out", str(cert),
                    "-subj", "/CN=localhost",
                    "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
                ],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                check=True, timeout=10,
            )
            return cert, key

        cls.trusted_cert, key = create_cert("trusted")
        cls.untrusted_cert, _ = create_cert("untrusted")

        class Handler(http.server.BaseHTTPRequestHandler):
            protocol_version = "HTTP/1.1"

            def do_GET(self):
                body = b'{"status":"UP"}'
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def log_message(self, *_args):
                pass

        cls.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        cls.addClassCleanup(cls.server.server_close)
        cls.addClassCleanup(cls.server.shutdown)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(certfile=cls.trusted_cert, keyfile=key)
        cls.server.socket = ctx.wrap_socket(cls.server.socket, server_side=True)
        thread = threading.Thread(target=cls.server.serve_forever, daemon=True)
        thread.start()
        cls.url = f"https://127.0.0.1:{cls.server.server_port}/health"

    def curl(self, trust_anchor, *, hostname=None):
        args = ["curl", "--noproxy", "*", "--cacert", str(trust_anchor)]
        url = self.url
        if hostname is not None:
            port = self.server.server_port
            args.extend(["--resolve", f"{hostname}:{port}:127.0.0.1"])
            url = f"https://{hostname}:{port}/health"
        return subprocess.run(
            args + ["-fsS", url],
            capture_output=True, text=True, timeout=5,
        )

    def test_exact_localhost_certificate_is_trusted(self):
        result = self.curl(self.trusted_cert)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('"status":"UP"', result.stdout)

    def test_trusted_certificate_validates_its_dns_san(self):
        result = self.curl(self.trusted_cert, hostname="localhost")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('"status":"UP"', result.stdout)

    def test_trusted_certificate_with_wrong_hostname_is_rejected(self):
        result = self.curl(self.trusted_cert, hostname="other.example")
        self.assertNotEqual(0, result.returncode,
                            "CA trust alone must not bypass hostname validation")

    def test_different_self_signed_certificate_is_rejected(self):
        result = self.curl(self.untrusted_cert)
        self.assertNotEqual(0, result.returncode, "wrong certificate must fail")

    def test_no_ca_pin_does_not_implicitly_trust_self_signed_peer(self):
        result = subprocess.run(
            ["curl", "--noproxy", "*", "-fsS", self.url],
            capture_output=True, text=True, timeout=5,
        )
        self.assertNotEqual(0, result.returncode,
                            "release smoke must not trust arbitrary self-signed peers")


if __name__ == "__main__":
    unittest.main()
