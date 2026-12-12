#!/bin/sh
# Build a local-only demonstration from the already-released JVM distribution.
set -eu

command -v docker >/dev/null 2>&1 || { echo 'Docker is required.' >&2; exit 1; }
command -v curl >/dev/null 2>&1 || { echo 'curl is required.' >&2; exit 1; }
# Docker < 28 can expose loopback-published ports to other hosts on the same L2
# network. Remote Docker contexts would bind the port on another machine.
[ -z "${DOCKER_HOST:-}" ] || { echo 'Use a local Docker context; DOCKER_HOST is not supported.' >&2; exit 1; }
docker_context=$(docker context show)
docker_endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}' "$docker_context")
case "$docker_endpoint" in
  unix:///*) ;;
  *) echo 'A local Unix-socket Docker context is required.' >&2; exit 1 ;;
esac
# Keep using the verified socket even if another terminal changes the active
# context during download; do not send the build to a user-selected builder.
unset DOCKER_CONTEXT BUILDX_BUILDER
docker_version=$(docker --host "$docker_endpoint" version --format '{{.Server.Version}}')
docker_major=${docker_version%%.*}
case "$docker_major" in ''|*[!0-9]*) echo 'Cannot determine Docker Engine version.' >&2; exit 1 ;; esac
[ "$docker_major" -ge 28 ] || { echo 'Docker Engine 28 or newer is required for loopback port isolation.' >&2; exit 1; }
if command -v sha256sum >/dev/null 2>&1; then
  sha_tool=sha256sum
elif command -v shasum >/dev/null 2>&1; then
  sha_tool=shasum
else
  echo 'sha256sum or shasum is required.' >&2; exit 1
fi

demo_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
tmp_dir=$(mktemp -d "${TMPDIR:-/tmp}/clever-docker-demo.XXXXXXXX")
trap 'rm -rf "$tmp_dir"' EXIT HUP INT TERM
archive="$tmp_dir/clever-0.3.42-jvm.tar.gz"
printf 'Downloading Clever 0.3.42 JVM release (SHA-256 will be checked)...\n'
curl --fail --location --progress-bar --show-error --retry 2 \
  'https://github.com/funky-eyes/clever/releases/download/0.3.42/clever-0.3.42-jvm.tar.gz' \
  --output "$archive"
expected=ec99d0c8ec34e99df8fd90872f14100a7d0d41ff9ec2b8cd3866b194c1e2352c
if [ "$sha_tool" = sha256sum ]; then
  actual=$(sha256sum "$archive")
else
  actual=$(shasum -a 256 "$archive")
fi
actual=${actual%% *}
[ "$actual" = "$expected" ] || { echo 'Release checksum mismatch.' >&2; exit 1; }
cp "$demo_dir/Dockerfile" "$demo_dir/demo.py" "$demo_dir/inventory.py" "$tmp_dir/"
docker --host "$docker_endpoint" build --tag clever-local-demo:0.3.42 "$tmp_dir"
rm -rf "$tmp_dir"
trap - EXIT HUP INT TERM
exec docker --host "$docker_endpoint" run --rm --stop-timeout 20 --name clever-local-demo \
  --publish 127.0.0.1:6011:6011 clever-local-demo:0.3.42
