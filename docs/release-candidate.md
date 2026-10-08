# Release Candidate Runbook

This runbook defines the release path for Clever. The validation pull request is evidence only and is not merged.
Promotion uses a canonical single-parent commit whose tree is byte-for-byte identical to the final validated tree.

## 1. Freeze the release version

For the current release target, replace the development version with `0.3.41` in all four Maven reactor POMs:

- `pom.xml`
- `dependencies/pom.xml` parent version
- `console/pom.xml` parent version
- `core/pom.xml` parent version

Update the README release-status/version examples in the same commit. Do not change the independent frontend package version merely to match the Maven reactor.

The final release tree must contain no `-SNAPSHOT` Maven version.

## 2. Validate the final development tree

The final development HEAD must pass both automatic gates on the exact SHA:

- **Storage Matrix** — real PostgreSQL and MySQL acceptance/migration coverage.
- **Native Image** — one full JVM suite on GraalVM JDK 25.4, followed by the Native Image build on the *same* toolchain and strict Native smoke with missing-registration failures fatal. JDK 21 is unsupported.

Do not normalize history or create an RC tag while either gate is red.

## 3. Create the canonical commit

Record the validated development tree and the current `main` SHA:

```bash
DEV_SHA=<validated-development-sha>
BASE_SHA=$(git rev-parse origin/main)
DEV_TREE=$(git rev-parse "$DEV_SHA^{tree}")
```

Create one canonical commit with:

- tree = `DEV_TREE`
- exactly one parent = `BASE_SHA`
- release preparation message for the frozen version

After creation, verify the tree identity explicitly:

```bash
test "$(git rev-parse "$DEV_SHA^{tree}")" = "$(git rev-parse "$CANONICAL_SHA^{tree}")"
test "$(git rev-parse "$CANONICAL_SHA^")" = "$BASE_SHA"
```

A tree mismatch is a release blocker. Do not rebuild the tree while normalizing commit history.

Force-update only the validation branch to the canonical commit, then require Storage Matrix and Native Image to pass again on the canonical SHA. The validation PR remains draft and must not be merged.

## 4. Trigger the exact-candidate gate

Pre-promotion validation is triggered by an RC tag because `workflow_dispatch` requires the workflow file to exist on the default branch.

Use an annotated tag whose name binds the frozen Maven version:

```bash
VERSION=0.3.41
CANONICAL_SHA=<canonical-sha>
TAG="rc-$VERSION-$CANONICAL_SHA"

git tag -a "$TAG" "$CANONICAL_SHA" -m "Clever $VERSION release candidate $CANONICAL_SHA"
git push origin "refs/tags/$TAG"
```

The **Release Candidate** workflow resolves the checked-out tag to the exact commit and rejects:

- tag/version/SHA identity mismatches
- Maven reactor version mismatches
- any remaining `SNAPSHOT` POM
- tracked-source mutations during the build
- GraalVM JDK 25 JVM/real-database acceptance failures
- packaged shaded-JAR startup failures
- Native Image build/smoke failures
- missing Native reachability metadata

The workflow produces:

- shaded `clever-core-<version>.jar`
- `clever-<version>-linux-amd64.tar.gz` containing the executable Native binary
- `release-candidate.txt` with SHA, tree, version, platform, and toolchain provenance
- `release-checksums.sha256`

Verify the uploaded manifest SHA/tree/version against the canonical commit before promotion.

## 5. Promote

Only after the exact-candidate workflow is green may `main` move to `CANONICAL_SHA`. Promotion must be a fast-forward from the recorded base.

Do not rebuild or rewrite the release tree between the successful RC run and promotion. Any source/tree change requires a new canonical SHA, new RC tag, and a complete exact-candidate run.

## 6. Publish the GA artifacts without rebuilding

Create the final version tag on the same canonical SHA that passed the RC workflow:

```bash
VERSION=0.3.41
CANONICAL_SHA=<canonical-sha>
git tag -a "v$VERSION" "$CANONICAL_SHA" -m "Clever $VERSION"
git push origin "refs/tags/v$VERSION"
```

Publish the exact JAR, Native tarball, candidate manifest, and checksum file produced by the successful RC workflow. Verify `release-checksums.sha256` before publication.

Do not run a second package/native-image build to create GA binaries. A rebuilt artifact is a different candidate and must go through the full RC gate again.
