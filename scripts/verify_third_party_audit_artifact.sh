#!/usr/bin/env bash
# Verify the license-review evidence before upload and after download.
set -euo pipefail

if [ "$#" -ne 3 ]; then
  echo "usage: bash scripts/verify_third_party_audit_artifact.sh SHA VERSION AUDIT_DIR" >&2
  exit 2
fi
sha=$1
version=$2
audit_dir=$3

[[ "$sha" =~ ^[0-9a-f]{40}$ ]] || { echo "expected exact lowercase Git SHA" >&2; exit 1; }
[[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+(-RC[1-9][0-9]*)?$ ]] || { echo "expected frozen release version" >&2; exit 1; }
[[ -d "$audit_dir" && ! -L "$audit_dir" ]] || { echo "invalid private audit directory" >&2; exit 1; }
[[ "$(git rev-parse HEAD)" == "$sha" ]] || { echo "audit does not match checked-out SHA" >&2; exit 1; }

files=(
  clever-runtime-dependencies.json
  clever-third-party-inventory.json
  clever-packaged-jvm-contents.json
  clever-shade-overlaps.json
  clever-third-party-inventory.sha256
)
for name in "${files[@]}"; do
  [[ -f "$audit_dir/$name" && ! -L "$audit_dir/$name" && -s "$audit_dir/$name" ]] || {
    echo "missing or unsafe audit evidence: $name" >&2
    exit 1
  }
done

# sha256sum -c alone accepts incomplete manifests (e.g. missing the JNI or
# Shade evidence line). Require the exact expected set of four data inputs
# before verifying bytes. No paths, alternate modes or duplicate filenames.
python3 - "$audit_dir" <<'PY'
from pathlib import Path
import re
import sys

directory = Path(sys.argv[1])
manifest = directory / "clever-third-party-inventory.sha256"
expected = {
    "clever-runtime-dependencies.json",
    "clever-third-party-inventory.json",
    "clever-packaged-jvm-contents.json",
    "clever-shade-overlaps.json",
}
data = manifest.read_bytes()
if not data or len(data) > 4096 or not data.endswith(b"\n") or b"\r" in data:
    raise SystemExit("Invalid third-party audit checksum manifest framing")
try:
    lines = data.decode("ascii").splitlines()
except UnicodeError as error:
    raise SystemExit("Non-ASCII third-party audit checksum manifest") from error
found = set()
for line in lines:
    match = re.fullmatch(r"([0-9a-f]{64})  ([A-Za-z0-9_.-]+)", line)
    if match is None or match.group(2) not in expected or match.group(2) in found:
        raise SystemExit("Unexpected or duplicated third-party checksum entry")
    found.add(match.group(2))
if found != expected or len(lines) != len(expected):
    raise SystemExit("Missing third-party audit checksum entry")
PY
(
  cd "$audit_dir"
  sha256sum -c clever-third-party-inventory.sha256 >/dev/null
)

# Verify that the audit reports describe the same candidate JAR and dependency inventory.
inventory_sha=$(sha256sum "$audit_dir/clever-third-party-inventory.json" | cut -d ' ' -f 1)
jar_sha=$(jq -er '
  .shaded_jar.sha256
  | select(type == "string" and test("^[a-f0-9]{64}$"))
' "$audit_dir/clever-packaged-jvm-contents.json")
jq -e --arg version "$version" '
  .format_version == 1 and
  .project == ("icu.funkye.clever:clever-core:" + $version) and
  .verdict == "INVENTORY_ONLY_NOT_LEGAL_APPROVAL"
' "$audit_dir/clever-third-party-inventory.json" >/dev/null
jq -e --arg version "$version" --arg inventory_sha "$inventory_sha" '
  .format_version == 1 and
  .verdict == "BINARY_CONTENT_EVIDENCE_ONLY_NOT_LEGAL_APPROVAL" and
  .candidate_version == $version and
  .shaded_jar.filename == ("clever-core-" + $version + ".jar") and
  .frozen_maven_npm_inventory.sha256 == $inventory_sha
' "$audit_dir/clever-packaged-jvm-contents.json" >/dev/null
jq -e --arg sha "$sha" --arg version "$version" --arg jar_sha "$jar_sha" \
  --arg inventory_sha "$inventory_sha" '
  .format_version == 1 and
  .verdict == "SHADE_RESOURCE_COLLISIONS_REVIEW_REQUIRED_NOT_LEGAL_APPROVAL" and
  .candidate_sha == $sha and
  .shaded_jar.filename == ("clever-core-" + $version + ".jar") and
  .shaded_jar.sha256 == $jar_sha and
  .original_maven_inventory_sha256 == $inventory_sha
' "$audit_dir/clever-shade-overlaps.json" >/dev/null
