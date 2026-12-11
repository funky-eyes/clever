# Try Clever locally with Docker

Run the published Clever **0.3.42 JVM** distribution with a temporary in-memory
database, a generated administrator password and a local MCP fixture. This is a
disposable demonstration: no model provider account, external database or Java
installation is required on the host.

## Prerequisites

- Docker Engine **28 or newer**, running locally through a Unix-socket Docker
  context; `curl`, `sha256sum` or `shasum`, and a POSIX shell.
- A checkout of this repository, an Internet connection, and a free host TCP port
  6011. The first run downloads the published 0.3.42 archive and builds a local
  image; no prepublished Clever image is assumed.

Docker documents that versions before 28 can expose a localhost-published port
to other hosts on the same network segment. The script refuses older versions and
remote Docker contexts. See [Docker port publishing](https://docs.docker.com/engine/network/port-publishing/).

## Start

From the repository root:

```sh
./examples/docker-quickstart/run.sh
```

The script verifies the exact release archive's SHA-256, builds the local image
`clever-local-demo:0.3.42`, and starts it in the foreground. The first image build
can take time. Wait for `Clever local demo ready` before continuing. The command
publishes **only** `127.0.0.1:6011` on the Docker host; Clever listens on the
container interface so Docker can forward that port. Other processes with access
to the Docker daemon or the container's network can still reach the container.
Use this only on a trusted local machine, not on a shared or production host.

## Health, login and an MCP call

In a second terminal:

```sh
curl -fsS http://127.0.0.1:6011/health
docker exec clever-local-demo cat /tmp/clever-local-demo/admin-password
```

Open [the local console](http://127.0.0.1:6011/console/) and sign in as `admin`
with the printed password. The password is generated per container start, stored
in a mode-0600 file inside the container and **not printed to container logs**.
Docker administrators can read it; do not share it or use it elsewhere.

To make an authenticated MCP request through Clever to the fixture:

```sh
docker exec clever-local-demo python3 /opt/clever-demo/demo.py --call
```

Expected output:

```text
MCP tools/call: {"message": "Hello from Clever!"}
```

The container health check remains unhealthy until Clever starts, the demo
upstream is registered, and an initial authenticated `tools/call` succeeds.
The fixture is fictional and does not prove compatibility with an external MCP
server. For a two-upstream example see [MCP first request](../mcp-first-request/README.md).

## Stop and production use

Press Ctrl-C in the first terminal, or run `docker stop clever-local-demo`. The
container is removed by `--rm`; the in-memory database, temporary password and
credentials are lost. Your Docker logging driver may retain forwarded logs. The locally built image remains cached;
remove it with `docker image rm clever-local-demo:0.3.42` if desired.

The demo uses cleartext HTTP, an ephemeral H2 database, a loopback upstream
allowlist and a non-default warmup setting. It ignores inherited `CLEVER_*`
settings to avoid using production configuration accidentally. It is not a
production image or deployment guide. For persistent storage, TLS and operator
settings use [deployment configuration](../../docs/CONFIGURATION.md) and the
[distribution guide](../../distribution/README.md).
