#!/usr/bin/env bash
# Install the same Playwright dependencies using only the runner's Ubuntu source.
set -euo pipefail

: "${CLEVER_PLAYWRIGHT_MODULE:?Missing Playwright module path}"
: "${PLAYWRIGHT_BROWSERS_PATH:?Missing browser installation path}"
source_file="${CLEVER_UBUNTU_APT_SOURCE:-/etc/apt/sources.list.d/ubuntu.sources}"
if [[ ! -f "$source_file" ]] || grep -qi 'packages\.microsoft\.com' "$source_file"; then
  echo 'Ubuntu APT source missing or contains an unrelated Microsoft repository' >&2
  exit 1
fi

apt_dir="$(mktemp -d "${TMPDIR:-/tmp}/clever-playwright-apt.XXXXXX")"
trap 'rm -rf "$apt_dir"' EXIT
mkdir "$apt_dir/sources"
cp "$source_file" "$apt_dir/sources/ubuntu.sources"
printf 'Dir::Etc::sourcelist "/dev/null";\nDir::Etc::sourceparts "%s/sources";\n' "$apt_dir" > "$apt_dir/apt.conf"
node_bin="$(command -v node)"
sudo env APT_CONFIG="$apt_dir/apt.conf" "$node_bin" "$CLEVER_PLAYWRIGHT_MODULE/cli.js" install-deps chromium
"$node_bin" "$CLEVER_PLAYWRIGHT_MODULE/cli.js" install chromium
