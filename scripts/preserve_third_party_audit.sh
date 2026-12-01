#!/usr/bin/env bash
# Store license-review inputs without using exhausted Actions artifact storage
# or modifying the strict four/six-file GA candidate Release asset inventory.
set -euo pipefail

if [ "$#" -ne 4 ]; then
  echo "usage: bash scripts/preserve_third_party_audit.sh SHA VERSION jvm|aot RUNNER_TEMP" >&2
  exit 2
fi
sha=$1
version=$2
mode=$3
audit_dir=$4

[[ "$sha" =~ ^[0-9a-f]{40}$ ]] || { echo "expected exact lowercase Git SHA" >&2; exit 1; }
[[ "$mode" == jvm || "$mode" == aot ]] || { echo "invalid RC mode" >&2; exit 1; }
if [[ ! "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ &&
      ! ( "$mode" == jvm && "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+-RC[1-9][0-9]*$ ) ]]; then
  echo "expected frozen release version" >&2
  exit 1
fi
: "${GH_TOKEN:?GH_TOKEN is required for Draft Release access}"
: "${GITHUB_REPOSITORY:?GitHub repository is required}"
: "${GITHUB_STEP_SUMMARY:?Actions summary path is required}"
[[ "$GITHUB_REPOSITORY" == "funky-eyes/clever" ]] || { echo "wrong release repository" >&2; exit 1; }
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
verify_manifest() {
  python3 - "$1" <<'PY'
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
}
verify_manifest "$audit_dir"
(
  cd "$audit_dir"
  sha256sum --status -c clever-third-party-inventory.sha256
)

# Verify semantic identity across independently generated audit reports BEFORE
# creating the immutable-SHA tag. Matching checksums alone do not prove that
# the reports refer to the same candidate JAR or release inventory.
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

tag="candidate-audit-$mode-$version-$sha"
ref="repos/$GITHUB_REPOSITORY/git/ref/tags/$tag"
if gh api "$ref" >/dev/null 2>&1; then
  echo "audit tag already exists; refusing mutable re-upload: $tag" >&2
  exit 1
fi

# Same exact-SHA lightweight-tag convention as the deployable RC. Both audit
# tag prefixes avoid the rc-* / jvm-rc-* build triggers.
gh api --method POST "repos/$GITHUB_REPOSITORY/git/refs" \
  --field "ref=refs/tags/$tag" --field "sha=$sha" >/dev/null
gh release create "$tag" --repo "$GITHUB_REPOSITORY" \
  --verify-tag --draft --prerelease \
  --title "Clever $version $mode third-party audit $sha" \
  --notes "UNPUBLISHED DEPENDENCY METADATA ONLY. NOT A LEGAL APPROVAL OR GA ASSET. Candidate SHA: $sha." \
  "$audit_dir/clever-runtime-dependencies.json" \
  "$audit_dir/clever-third-party-inventory.json" \
  "$audit_dir/clever-packaged-jvm-contents.json" \
  "$audit_dir/clever-shade-overlaps.json" \
  "$audit_dir/clever-third-party-inventory.sha256"

# Verify the published tag, Draft status, exact five names and re-downloaded
# bytes before granting this RC workflow its evidence-retention gate.
[[ "$(gh api "$ref" --jq '.object.sha')" == "$sha" ]] || {
  echo "audit tag no longer references the exact candidate SHA" >&2
  exit 1
}
download="$audit_dir/third-party-audit-downloaded"
[[ ! -e "$download" && ! -L "$download" ]] || {
  echo "refusing to overwrite downloaded audit evidence" >&2
  exit 1
}
mkdir "$download"
gh release download "$tag" --repo "$GITHUB_REPOSITORY" --dir "$download"
release_id=$(gh release view "$tag" --repo "$GITHUB_REPOSITORY" --json databaseId --jq '.databaseId')
[[ "$release_id" =~ ^[1-9][0-9]*$ ]] || {
  echo "audit Draft Release identity is missing" >&2
  exit 1
}
gh api "repos/$GITHUB_REPOSITORY/releases/$release_id" |
  jq -e --arg tag "$tag" '
    (.tag_name == $tag) and (.draft == true) and (.prerelease == true)
    and (([.assets[].name] | sort) ==
         (["clever-runtime-dependencies.json",
           "clever-third-party-inventory.json",
           "clever-packaged-jvm-contents.json",
           "clever-shade-overlaps.json",
           "clever-third-party-inventory.sha256"] | sort))
  ' >/dev/null
[[ "$(find "$download" -mindepth 1 -maxdepth 1 -type f | wc -l)" -eq 5 ]] || {
  echo "unexpected downloaded audit file inventory" >&2
  exit 1
}
for name in "${files[@]}"; do
  [[ ! -L "$download/$name" && -f "$download/$name" ]] || exit 1
  cmp -s "$audit_dir/$name" "$download/$name" || {
    echo "audit download bytes mismatch: $name" >&2
    exit 1
  }
done
verify_manifest "$download"
(
  cd "$download"
  sha256sum --status -c clever-third-party-inventory.sha256
)
{
  echo "Third-party audit Draft: https://github.com/$GITHUB_REPOSITORY/releases/tag/$tag"
  echo "Third-party audit candidate SHA: $sha"
  echo "Third-party audit inventory SHA-256: $(sha256sum "$download/clever-third-party-inventory.json" | cut -d ' ' -f 1)"
  echo "Shipped JVM resource evidence SHA-256: $(sha256sum "$download/clever-packaged-jvm-contents.json" | cut -d ' ' -f 1)"
  echo "Maven Shade collision evidence SHA-256: $(sha256sum "$download/clever-shade-overlaps.json" | cut -d ' ' -f 1)"
  echo "Audit is NOT a GA candidate asset or legal sign-off; retain reviewer-approved evidence separately."
} >> "$GITHUB_STEP_SUMMARY"
