# Try Clever locally with Docker

> **Clever 0.4.0 JVM** · The launcher switches to the 0.4.0 archive after publication and checksum verification. Before that switch, the default demo uses the pinned public build.

[English](README.md) · [简体中文](README.zh-CN.md) · [日本語](README.ja-JP.md) · [한국어](README.ko-KR.md)

Run the Clever **JVM** distribution with a temporary in-memory
database, a generated administrator password and a local MCP fixture. This is a
disposable demonstration: no model provider account, external database or Java
installation is required on the host.

## Prerequisites

- Docker Engine **28 or newer**, running locally through a Unix-socket Docker
  context. Use a POSIX shell and either `sha256sum` or `shasum`.
- A checkout of this repository, an Internet connection, and a free host TCP port
  6011. Both launch options build the image locally.
- For `--candidate`, install `tar` with gzip support and `awk` to read the local
  archive manifest. The default launch uses `curl` to download the pinned public
  build. The port check below also uses `curl`.
- Optional: Python 3 on the host for the automated check below. It uses only the
  standard library.

Docker documents that versions before 28 can expose a localhost-published port
to other hosts on the same network segment. The script refuses older versions and
remote Docker contexts. See [Docker port publishing](https://docs.docker.com/engine/network/port-publishing/).

## Start

To try a reviewed **0.4.0 JVM candidate** on Linux x86-64, set `REVIEWED_SHA256` to the archive digest from the approved candidate evidence. Use the following command in place of the default launch. It checks the local archive and its manifest before building `clever-local-demo:0.4.0`. Obtain the archive and digest through trusted channels.

```sh
./examples/docker-quickstart/run.sh --candidate ./clever-0.4.0-jvm-linux-amd64.tar.gz "$REVIEWED_SHA256"
```

Use the following command for the pinned public build.

```sh
./examples/docker-quickstart/run.sh
```

The default launch verifies the downloaded archive’s SHA-256, builds the local image
`clever-local-demo:published`, and starts it in the foreground. The first image build
can take time. Wait for `Clever local demo ready` before continuing. The command
publishes **only** `127.0.0.1:6011` on the Docker host; Clever listens on the
container interface so Docker can forward that port. Other processes with access
to the Docker daemon or the container's network can still reach the container.
Use this only on a trusted local machine, not on a shared or production host.

## Read the inventory as an agent

In a second terminal, run the following command after the ready message. The demo imports two REST operations, then issues a one-hour workload credential for a virtual MCP server that exposes only the query.

```sh
docker exec clever-local-demo python3 /opt/clever-demo/inventory.py
```

```text
Reader tools/list: check_inventory
check_inventory: {"item": "notebook", "available": 12, "writes": 0}
reserve_item: excluded (-32602) | root /mcp: HTTP 403 | inventory writes: 0
```

The script checks stock before and after both denied requests. The local service counts actual writes. Only this workload is restricted. An administrator can still reserve stock through the root endpoint. Restart the demo to renew the credential. [Reproduce this with MCP Inspector](INVENTORY.md).

## Check the published port and sign in

In a second terminal:

```sh
curl -fsS http://127.0.0.1:6011/health
docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password
```

Open [the local console](http://127.0.0.1:6011/console/) and sign in as `admin`
with the printed password. The password is generated per container start, stored
in a mode-0600 file inside the container and **not printed to container logs**.
Docker administrators can read it; do not share it or use it elsewhere.

## Make an MCP call from the host

With the demo still running, run this in the second terminal **on the Docker
host** from the repository root, with the same Docker context used to start the
demo:

```sh
python3 examples/docker-quickstart/smoke.py
```

The smoke check reads the disposable password with `docker exec` without printing
it. The login and MCP tool call are HTTP requests from the host through
`127.0.0.1:6011`, not requests inside the container. The tool result should contain
`Hello from Clever!`.

If Python 3 is unavailable on the host, or to help distinguish a port forwarding
problem from a gateway problem, you can run this **inside the container**:

```sh
docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call
```

This fallback checks the fixture and gateway inside Docker; it does not verify
that a host-side MCP client can use the published port.

The container health check remains unhealthy until Clever starts, the demo
upstream is registered, and an initial authenticated `tools/call` succeeds.
The fixture is fictional and does not prove compatibility with an external MCP
server. For a two-upstream example see [MCP first request](../mcp-first-request/README.md).

## Stop and production use

Press Ctrl-C in the first terminal, or run `docker stop clever-local-demo`. The
container is removed by `--rm`; the in-memory database, temporary password and
credentials are lost. Your Docker logging driver may retain forwarded logs. The
locally built image remains cached. To remove it, run `docker image rm clever-local-demo:0.4.0` for the candidate or `docker image rm clever-local-demo:published` for the default build.

The demo uses cleartext HTTP, an ephemeral H2 database, a loopback upstream
allowlist and a non-default warmup setting. It ignores inherited `CLEVER_*`
settings to avoid using production configuration accidentally. It is not a
production image or deployment guide. For persistent storage, TLS and operator
settings use [deployment configuration](../../docs/CONFIGURATION.md) and the
[distribution guide](../../distribution/README.md).
