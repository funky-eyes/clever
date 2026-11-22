#!/usr/bin/env python3
"""Functional HTTP/3 stream-credit probe; not a throughput or latency benchmark.

Requires aioquic and httpx, an exact CA certificate and an authenticated Clever metrics endpoint.
Use an isolated test gateway: the probe opens request streams without finishing their bodies.
"""
import argparse
import asyncio
import os
import re
import ssl

import httpx
from aioquic.asyncio.client import connect
from aioquic.asyncio.protocol import QuicConnectionProtocol
from aioquic.h3.connection import H3Connection
from aioquic.quic.configuration import QuicConfiguration


class H3Probe(QuicConnectionProtocol):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, **kwargs)
        self.http = H3Connection(self._quic)

    def quic_event_received(self, event):
        self.http.handle_event(event)


def active_streams(host, port, ca_cert, token):
    with httpx.Client(verify=ca_cert, trust_env=False, timeout=5) as client:
        response = client.get(
            f"https://{host}:{port}/metrics", headers={"Authorization": "Bearer " + token}
        )
        response.raise_for_status()
        match = re.search(r'^clever_netty_channels_active\{kind="http3_stream"\} (\d+)', response.text, re.M)
        return int(match.group(1)) if match else 0


async def probe(host, port, ca_cert, token, streams, timeout):
    baseline = await asyncio.to_thread(active_streams, host, port, ca_cert, token)
    config = QuicConfiguration(is_client=True, alpn_protocols=["h3"], server_name=host)
    config.verify_mode = ssl.CERT_REQUIRED
    config.load_verify_locations(cafile=ca_cert)
    async with asyncio.timeout(timeout):
        async with connect(host, port, configuration=config, create_protocol=H3Probe) as client:
            quic = client._quic
            if quic.tls.alpn_negotiated != "h3":
                raise RuntimeError("QUIC did not negotiate h3")
            # aioquic currently exposes the peer's negotiated transport credit here.
            credit = quic._remote_max_streams_bidi
            if credit != 1 << 60:
                raise RuntimeError(f"Unexpected server bidirectional stream credit: {credit}")
            for _ in range(streams):
                stream = quic.get_next_available_stream_id()
                client.http.send_headers(
                    stream,
                    [(b":method", b"GET"), (b":scheme", b"https"),
                     (b":authority", f"{host}:{port}".encode()), (b":path", b"/health")],
                    end_stream=False,
                )
            client.transmit()
            while True:
                await asyncio.sleep(0.2)
                active = await asyncio.to_thread(active_streams, host, port, ca_cert, token)
                if active - baseline >= streams:
                    print(f"HTTP/3: h3 ALPN and {streams} simultaneous streams on one connection passed")
                    return


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", required=True)
    parser.add_argument("--port", type=int, required=True)
    parser.add_argument("--ca-cert", required=True)
    parser.add_argument("--streams", type=int, default=300)
    parser.add_argument("--timeout", type=float, default=20)
    args = parser.parse_args()
    token = os.environ.get("CLEVER_SMOKE_AUTH_TOKEN")
    if not token:
        parser.error("CLEVER_SMOKE_AUTH_TOKEN is required")
    if not (1 <= args.port <= 65535 and 257 <= args.streams <= 4096 and 0 < args.timeout <= 60):
        parser.error("port, streams or timeout is outside the probe's supported range")
    asyncio.run(probe(args.host, args.port, args.ca_cert, token, args.streams, args.timeout))


if __name__ == "__main__":
    main()
