# Reproducing the AISIX reference

The [review](../../docs/llm-aisix-matrix/README.md) compares two frozen source trees. Later pull requests and CI runs have a separate [evidence log](../../docs/llm-aisix-matrix/evidence.md). The current Clever checkout supplies the renderer, and the pinned Clever tree supplies the facts in the original comparison. No gateway runs during generation. All commands use Python 3.10 or later and the standard library.

## Verify the published files

From the root of this repository run

```sh
python3 docs/llm-aisix-matrix/verify.py
python3 -m unittest discover -s scripts/tests -p 'test_llm_aisix_matrix.py'
```

The smoke tests validate the published references, reject damaged rows and links, and check how the source reader handles incomplete or duplicated files. The default check reads the committed files only. To also check the cited Git blobs, use the optional local repositories or Git tree listings described in [the source guide](../../docs/llm-aisix-matrix/README.md).

## Rebuild from local sources

Use trusted clones containing the fixed revisions, including the later PR heads cited in [the change log](changes.psv). Git object IDs record the reviewed bytes. They do not authenticate a clone or a supplied archive. The repository named `api7/aisix` contains the Rust implementation under review. The Apache APISIX project has a separate source tree and plugin set.

Set `AISIX_REPO` to the local AISIX clone. Run these commands in a shell at the Clever root. The source archives and the full Git tree listings stay in a temporary directory. The commands below disable lazy fetching and object replacement. If a commit is absent, obtain it through the project's normal source review process first.

```sh
set -eu
export GIT_NO_LAZY_FETCH=1 GIT_NO_REPLACE_OBJECTS=1 GIT_ALLOW_PROTOCOL=
work=$(mktemp -d)
mkdir "$work/trees" "$work/clever"
aisix=3061a56f4bd1bdd81d026d8065b777a2e18deec3
clever=af56118ea7a54a755a61e9b55a198e7df5c5da14
git -C "$AISIX_REPO" ls-tree -rz "$aisix" > "$work/trees/$aisix.ls-tree"
git -C "$AISIX_REPO" archive --format=tar.gz "$aisix" -- \
    crates/aisix-proxy/src/lib.rs crates/aisix-core/src/models/provider_key.rs \
    schemas/resources schemas/resources-lenient > "$work/aisix.tar.gz"
git archive --format=tar "$clever" -- \
    core/src console/src/main/frontend/src docs scripts .github/workflows > "$work/clever.tar"
tar xf "$work/clever.tar" -C "$work/clever"
while IFS='|' read -r revision rest; do
    case "$revision" in ''|'#'*) continue ;; esac
    git ls-tree -rz "$revision" > "$work/trees/$revision.ls-tree"
done < scripts/llm_aisix_matrix/runs.psv
python3 -B scripts/llm_aisix_matrix/build.py \
    --trees "$work/trees" --aisix-archive "$work/aisix.tar.gz" --clever "$work/clever"
```

The default mode compares every generated file byte-for-byte against the committed reference. A mismatch, invalid link, missing fixture or unrelated source revision fails the check. Use `--output "$work/proposed"` to write a separate candidate for review. The destination must be new. Keep the source snapshots and temporary output outside the repository.

## Review a change

- [checks.psv](checks.psv) defines source, configuration, fixture and scope per row. [routes.psv](routes.psv) provides corresponding references for the typed routes. The renderer extracts their registrations from the pinned AISIX router and checks the matching Clever registrations.
- [advice.psv](advice.psv) maps each documented difference to a reason and next step. Product decisions and release exemptions require separate approval.
- [discovery.psv](discovery.psv) accounts for the remaining end-to-end case files. Inspectors, passthrough routes, commercial features and other protocols have distinct boundaries.
- [runs.psv](runs.psv) records the exact revision, workflow and coverage numerator and denominator. [changes.psv](changes.psv) links the affected IDs to an exact Git blob and the revised claim. Describe controlled, real-database and unverified live behavior separately.
- Update the pinned versions only after reviewing the corresponding route list, files, schemas, fixture mapping and individual claims. Treat any change in deployment assumptions as a separate acceptance decision.

Review the complete generated change before replacing the published files. Rerun both checks above and the default build on the resulting tree. The links to CI, PRs and issues are verified against the declared identifiers only. Verify remote job outcomes independently before recording new evidence.
