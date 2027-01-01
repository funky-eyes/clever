"""Exercise an unpacked JVM artifact, including real HTTP startup, on its native host."""
import argparse
import base64
import hashlib
import os
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request


def eventually(predicate, description, timeout=60):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.2)
    raise AssertionError(f"Timed out waiting for {description}")


def check(archive, dest):
    name = archive.name.removesuffix(".tar.gz")
    with tarfile.open(archive) as tar:
        tar.extractall(dest, filter="data")
    root = dest / name
    launcher = root / "bin" / ("clever.cmd" if os.name == "nt" else "clever")
    state = root / "run/clever.pid"
    env = {k: v for k, v in os.environ.items() if not k.startswith("CLEVER_")}
    env.update(CLEVER_JVM_XMS="128m", CLEVER_JVM_XMX="512m", CLEVER_LOG_HOME=str(dest / "log files"),
               CLEVER_JWT_SECRET=secrets.token_hex(32), CLEVER_BOOTSTRAP_ADMIN_PASSWORD=secrets.token_hex(20),
               CLEVER_ENCRYPTION_KEY=base64.b64encode(os.urandom(32)).decode(), CLEVER_MCP_WARMUP_REQUESTS="0")
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    (root / "conf/clever.properties").write_text(
        f"clever.host=127.0.0.1\nclever.port={port}\nclever.auth.required=true\n"
        "clever.bootstrap.admin.username=admin\nclever.tcp.tls.enabled=false\nclever.http3.enabled=false\n"
        "clever.db.dialect=h2\nclever.db.url=jdbc:h2:file:./data/clever;MODE=MySQL;DATABASE_TO_LOWER=TRUE\n"
        "clever.db.user=sa\nclever.db.password=\n", encoding="utf-8")
    endpoint = f"http://127.0.0.1:{port}"

    def invoke(command, expected=0, **changes):
        proc = subprocess.run([str(launcher), command], env={**env, **changes}, cwd=dest, timeout=45,
                              text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        if proc.returncode != expected:
            raise AssertionError(f"{command} returned {proc.returncode}, expected {expected}: {proc.stdout}")
        return proc.stdout

    def healthy():
        try:
            with urllib.request.urlopen(endpoint + "/health", timeout=2) as response:
                return response.status == 200
        except OSError:
            return False

    def ready():
        eventually(healthy, "/health")
        try:
            with urllib.request.urlopen(endpoint + "/gateways", timeout=5):
                raise AssertionError("anonymous gateway request unexpectedly succeeded")
        except urllib.error.HTTPError as error:
            if error.code != 401:
                raise
        print(f"{sys.platform}: health 200, anonymous /gateways 401", flush=True)

    invoke("status", 3)
    invoke("run", 2, CLEVER_JVM_XSS="0")
    invoke("start", 2, CLEVER_JAVA=str(dest / "missing java"))
    if state.exists():
        raise AssertionError("Rejected launch wrote PID state")

    # The Windows foreground command owns a cmd.exe / PowerShell / JVM tree.
    windows = os.name == "nt"
    with subprocess.Popen([str(launcher), "run"], env=env, cwd=dest,
                          creationflags=subprocess.CREATE_NEW_PROCESS_GROUP if windows else 0) as child:
        try:
            ready()
        finally:
            if windows:
                subprocess.run(["taskkill", "/PID", str(child.pid), "/T", "/F"], timeout=20, check=True)
            else:
                child.terminate()
            child.wait(timeout=35)
    eventually(lambda: not healthy(), "foreground shutdown", 15)

    try:
        invoke("start")
        ready()
        first = state.read_text()
        invoke("start")
        invoke("status")
        if state.read_text() != first:
            raise AssertionError("Duplicate start replaced PID state")
        try:
            state.write_text(f"{os.getpid()} 0\n")
            invoke("stop", 3)
            invoke("status", 3)
        finally:
            state.write_text(first)
        invoke("status")
        invoke("restart")
        if state.read_text().split()[0] == first.split()[0]:
            raise AssertionError("Restart did not replace the JVM")
        ready()
        invoke("stop")
        invoke("status", 3)
        eventually(lambda: not healthy(), "managed shutdown", 15)
        if state.exists() or not (dest / "log files/clever.log").is_file():
            raise AssertionError("Unexpected PID or log state after stop")
        print(f"{sys.platform}: run, start, status, restart, stop passed for {archive.name}", flush=True)
    finally:
        if state.exists():
            subprocess.run([str(launcher), "stop"], env=env, timeout=40, cwd=dest)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("sha256")
    args = parser.parse_args()
    archives = [p for p in args.directory.resolve().rglob("clever-*-jvm*.tar.gz")]
    if len(archives) != 1:
        raise SystemExit("Expected one JVM installation archive")
    archive = archives[0]
    if hashlib.sha256(archive.read_bytes()).hexdigest() != args.sha256:
        raise SystemExit("JVM archive differs from the verified build")
    print(f"Testing {archive.name} ({args.sha256}) on {sys.platform}", flush=True)
    with tempfile.TemporaryDirectory(prefix="Clever test ") as tmp:
        check(archive, Path(tmp).resolve())


if __name__ == "__main__":
    main()
