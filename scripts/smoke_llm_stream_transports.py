#!/usr/bin/env python3
"""Run real HTTP/2 and HTTP/3 chat stream checks (pip install openai h2 aioquic)."""
import argparse
import asyncio
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import socket
import subprocess
import tempfile
import threading
import time
from urllib.parse import urlsplit

from aioquic.asyncio.client import connect
from aioquic.asyncio.protocol import QuicConnectionProtocol
from aioquic.h3.connection import H3Connection
from aioquic.h3.events import DataReceived as H3Data, HeadersReceived as H3Headers
from aioquic.quic.configuration import QuicConfiguration
from h2.connection import H2Connection
from h2.events import DataReceived, ResponseReceived, StreamEnded
from h2.settings import SettingCodes

from smoke_llm_openai_sdk import Provider, gateway, setup, wait_caller_snapshots


class StreamProvider(Provider):
    def stream_reply(self, mode, body):
        if mode != "pressure":
            return super().stream_reply(mode, body)
        self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 32768)
        self.close_connection = True
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Connection", "close")
        self.end_headers()
        event = {"id": "r", "object": "chat.completion.chunk", "model": "vendor", "created": 0,
                 "choices": [{"index": 0, "delta": {"content": "x" * 8192}, "finish_reason": None}]}
        frame = b"data: " + json.dumps(event).encode() + b"\n\n"
        try:
            for _ in range(4096):
                self.wfile.write(frame)
                self.server.sent_bytes += len(frame)
        except (BrokenPipeError, ConnectionResetError):
            self.server.cancelled.set()


def verify_pressure(provider):
    deadline = time.monotonic() + 2
    previous = -1
    while time.monotonic() < deadline:
        current = provider.sent_bytes
        if 0 < current == previous:
            assert current < 32 * 1024 * 1024, "gateway drained the entire upstream with zero downstream credit"
            print("Provider stopped after", current, "socket bytes with HTTP/2 credit withheld", flush=True)
            return
        previous = current
        time.sleep(0.2)
    raise AssertionError("Provider kept writing while the downstream window was exhausted")


def request(port, token, mode, scheme):
    body = json.dumps({"model": "chat", "stream": True, "stream_options": {"include_usage": True},
                       "messages": [{"role": "user", "content": mode}]}).encode()
    headers = [(b":method", b"POST"), (b":scheme", scheme), (b":authority", f"localhost:{port}".encode()),
               (b":path", b"/v1/chat/completions"), (b"authorization", b"Bearer " + token.encode()),
               (b"content-type", b"application/json"), (b"content-length", str(len(body)).encode())]
    return headers, body


def check_complete(wire):
    data = [event.removeprefix(b"data: ") for event in wire.split(b"\n\n") if event]
    assert data.pop() == b"[DONE]"
    first, finish, usage = map(json.loads, data)
    assert first["choices"][0]["delta"]["content"] == "你好" and first["model"] == "chat"
    assert finish["choices"][0]["finish_reason"] == "stop" and usage["usage"]["total_tokens"] == 5


def h2_chat(port, token, provider, mode):
    headers, body = request(port, token, mode, b"http")
    with socket.create_connection(("127.0.0.1", port), timeout=5) as sock:
        h2 = H2Connection()
        h2.initiate_connection()
        if mode == "pressure":
            h2.update_settings({SettingCodes.INITIAL_WINDOW_SIZE: 1024})
        h2.send_headers(1, headers)
        h2.send_data(1, body, end_stream=True)
        sock.sendall(h2.data_to_send())
        wire = bytearray()
        while True:
            incoming = sock.recv(65535)
            assert incoming, "HTTP/2 connection closed before response ended"
            for event in h2.receive_data(incoming):
                if isinstance(event, ResponseReceived):
                    assert (b":status", b"200") in event.headers
                if isinstance(event, DataReceived):
                    wire.extend(event.data)
                    if mode == "pressure" or (mode == "abort" and b"\n\n" in wire):
                        if mode == "pressure":
                            verify_pressure(provider)
                        h2.reset_stream(1, error_code=8)
                        sock.sendall(h2.data_to_send())
                        assert provider.cancelled.wait(2), "HTTP/2 RST_STREAM did not cancel upstream"
                        return
                    h2.acknowledge_received_data(event.flow_controlled_length, 1)
                if isinstance(event, StreamEnded):
                    check_complete(wire)
                    return
            sock.sendall(h2.data_to_send())


class H3Chat(QuicConnectionProtocol):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.h3 = H3Connection(self._quic)
        self.events = asyncio.Queue()

    def quic_event_received(self, event):
        for frame in self.h3.handle_event(event):
            self.events.put_nowait(frame)


async def h3_chat(port, token, ca, provider, mode):
    config = QuicConfiguration(is_client=True, alpn_protocols=["h3"], server_name="localhost")
    config.load_verify_locations(str(ca))
    async with connect("127.0.0.1", port, configuration=config, create_protocol=H3Chat) as conn:
        headers, body = request(port, token, "abort" if mode == "close" else mode, b"https")
        stream = conn._quic.get_next_available_stream_id()
        conn.h3.send_headers(stream, headers)
        conn.h3.send_data(stream, body, end_stream=True)
        conn.transmit()
        wire = bytearray()
        async with asyncio.timeout(6):
            while True:
                event = await conn.events.get()
                if event.stream_id != stream:
                    continue
                if isinstance(event, H3Headers):
                    assert (b":status", b"200") in event.headers
                if isinstance(event, H3Data):
                    wire.extend(event.data)
                    if mode == "close" and b"\n\n" in wire:
                        conn.close()
                        conn.transmit()
                        assert await asyncio.to_thread(provider.cancelled.wait, 1), "QUIC close did not cancel upstream"
                        return
                    if mode == "abort" and b"\n\n" in wire:
                        conn._quic.stop_stream(stream, 0x10c)  # H3_REQUEST_CANCELLED
                        conn.transmit()
                        # Netty may leave a stopped QUIC output stream active while the connection is open.
                        # Its pending write must release the provider by the configured 4-second deadline.
                        assert await asyncio.to_thread(provider.cancelled.wait, 5), "stopped HTTP/3 stream retained upstream beyond the deadline"
                        return
                if event.stream_ended:
                    check_complete(wire)
                    return


def exercise(jar):
    with tempfile.TemporaryDirectory() as directory, ThreadingHTTPServer(("127.0.0.1", 0), StreamProvider) as provider:
        root = Path(directory)
        cert, key = root / "cert.pem", root / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
                        "-keyout", str(key), "-out", str(cert)], check=True, stderr=subprocess.DEVNULL)
        provider.calls = []
        provider.sent_bytes = 0
        provider.cancelled = threading.Event()
        worker = threading.Thread(target=provider.serve_forever, daemon=True)
        worker.start()
        try:
            settings = dict(CLEVER_HTTP3_ENABLED="true", CLEVER_TCP_TLS_ENABLED="false", CLEVER_UPSTREAM_REQUEST_TIMEOUT_MS="4000",
                            CLEVER_TLS_CERT=str(cert), CLEVER_TLS_KEY=str(key))
            with gateway(jar, root, settings) as (base, admin, _):
                port = urlsplit(base).port
                token = setup(base, admin, f"http://127.0.0.1:{provider.server_port}/v1", "fixture")["access_token"]
                wait_caller_snapshots((base,), token, ("chat",))
                for mode in ("ok", "abort"):
                    provider.cancelled.clear()
                    h2_chat(port, token, provider, mode)
                    print("HTTP/2", mode, "passed", flush=True)
                    provider.cancelled.clear()
                    asyncio.run(h3_chat(port, token, cert, provider, mode))
                    print("HTTP/3", mode, "passed", flush=True)
                provider.cancelled.clear()
                asyncio.run(h3_chat(port, token, cert, provider, "close"))
                print("HTTP/3 connection close passed", flush=True)
                provider.cancelled.clear()
                h2_chat(port, token, provider, "pressure")
                print("HTTP/2 flow control and provider cancellation passed", flush=True)
        finally:
            provider.shutdown()
            worker.join()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jar", type=Path)
    exercise(parser.parse_args().jar.resolve(strict=True))
