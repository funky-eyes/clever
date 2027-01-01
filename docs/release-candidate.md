# Release Candidate Runbook

**Scope: Native Image GA.** JVM GA is independently gated and can ship first without native compilation. See [JVM GA Runbook](jvm-ga.md) for the JVM-only release process; this document retains the later Native binary gate.

This runbook defines the release path for Clever. The validation pull request is evidence only and is not merged.
Promotion uses a canonical single-parent commit whose tree is byte-for-byte identical to the final validated tree.

Use [Context Forge](COMPATIBILITY.md) only as a functional reference. The published [benchmark comparison](benchmarks/README.md#java-comparison-500k) is historical evidence. Evaluate the Native candidate against the supported Clever scope and the runtime, durability and artifact checks in this runbook.

## 1. Freeze the release version

For a separately approved Native release, set the root `pom.xml` `<revision>` property and `CleverVersion.VERSION` to its frozen three-part version. The root project and all reactor modules resolve the version through `${revision}`. Keep the MCP version contract test synchronized with the frozen value.

Update the README version examples, configuration and distribution guides, and benchmark server JAR references in the same commit. Do not change the independent frontend package version merely to match the Maven reactor.

The final release tree must contain no `-SNAPSHOT` Maven version.

## 2. Validate the final development tree

The final development HEAD must pass both **automatic, Native-build-free** gates on the exact SHA:

- **GraalVM 25 JVM and Native Static Checks** — full JVM/JUnit reactor once on GraalVM JDK 25.4, plus checked Native Image metadata and dynamic-feature inventory. No `native-image` compilation.
- **Storage Matrix** — focused real PostgreSQL/MySQL acceptance and migration coverage, without repeating the JVM full suite. This also validates the legacy unscoped core migration-history bridge (versions 1–8) on both actual databases, preserving existing Gateway/Resource data through two idempotent migrator runs. This is migration **history-format** evidence, not evidence that a historical executable/schema pair upgraded successfully. It injects a newer migration version **and** a historical module absent from the current distribution, asserting the JDBC preflight rejects either condition before further DDL; this is a **downgrade refusal gate**, not proof that reverting the application or database is safe.

The **Native Image (Manual Diagnostics)** workflow is `workflow_dispatch` only. Do not run it on routine commits, on `pull_request` or on `main` pushes. It is optional for targeted release investigations, not a prerequisite to ordinary development. Full Native Image build and runtime smoke are reserved for the exact release candidate gate.

Do not normalize history or create an RC tag while either automatic gate is red.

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

Force-update only the validation branch to the canonical commit, then require both automatic gates (**GraalVM 25 JVM and Native Static Checks** and **Storage Matrix**) to pass again on the canonical SHA. No automatic Native Image build runs on this branch update. The validation PR remains draft and must not be merged.

## 4. Trigger the exact-candidate gate

Pre-promotion validation is triggered by an RC tag because `workflow_dispatch` requires the workflow file to exist on the default branch.

Use an annotated tag whose name binds the frozen Maven version:

```bash
: "${VERSION:?Set VERSION to the approved Native release version}"
CANONICAL_SHA=<canonical-sha>
TAG="rc-$VERSION-$CANONICAL_SHA"

git tag -a "$TAG" "$CANONICAL_SHA" -m "Clever $VERSION release candidate $CANONICAL_SHA"
git push origin "refs/tags/$TAG"
```

The **Release Candidate** workflow is the **sole source of GA Native binaries**: the `rc-*` tag is created only when ready for GA validation, not during iterative PR development. Do not also manually dispatch the RC workflow for the same candidate, or invoke manual Native diagnostics unless diagnosing a real issue.

Native/AOT supports PostgreSQL only; its build excludes the MySQL and H2 JDBC drivers. The JVM continues to support PostgreSQL, MySQL with an operator-supplied driver, and H2 for development.

The release workflow runs full JVM and cross-database acceptance, packaged JVM smoke, including a real JVM QUIC/HTTP/3 protocol probe and an interactive JWT session round trip, then a single GraalVM 25 Native build and strict runtime smoke on the exact candidate. The manual Native diagnostic workflow and the exact-candidate workflow generate a fresh JWT signing secret and bootstrap admin password with `openssl rand` at runtime; credentials are never stored in artifacts. The JVM JAR smoke runs before the Native compilation to catch session-signing, persistence, and authentication regressions early. An additional **release-only** pre-Native acceptance launches the exact same JVM candidate against the populated MySQL, verifies Gateway/Tool persistence and anonymous HTTP 401, forces the verified JVM to exit via `SIGKILL`, then restarts it and repeats those checks. This is one lightweight restart/recovery gate, not a repeated full HTTP/3/QUIC/MCP suite or a second Maven/Native build. It proves abrupt JVM process-loss recovery on the same schema; a cross-version database downgrade/rollback remains separately unverified. A distinct release-only MySQL logical backup/restore gate then snapshots the populated source schema and imports it to a separate temporary database before starting the **same** JVM candidate once; it requires the persisted Gateway/Tool and anonymous 401 checks again and prints only the snapshot SHA-256. This does **not** prove an older binary can upgrade or a database can be downgraded; the transient dump may contain credentials and must never be uploaded as an artifact. Older prereleases provide change history. A supported cross-version upgrade requires an immutable released baseline and a representative source schema. Both JVM and Native session smoke must demonstrate successful login, registered JTI retrieval, management permission via a session Bearer token, logout, and immediate HTTP 401 responses when reusing the revoked token. It resolves the checked-out tag to the exact commit and rejects:

- tag/version/SHA identity mismatches
- Maven reactor version mismatches
- any remaining `SNAPSHOT` POM
- tracked-source mutations during the build
- GraalVM JDK 25 JVM/real-database acceptance failures
- packaged shaded-JAR startup failures
- Native Image build/smoke failures
- missing Native reachability metadata

The exact-candidate Native smoke must also perform a genuine QUIC TLS handshake with ALPN `h3`, followed by `GET /health` and authenticated MCP `POST /mcp` `server/discover` and `tools/list` over HTTP/3. Before accepting those positive responses, both TCP and HTTP/3 probes must demonstrate that missing and invalid Bearer tokens are rejected with HTTP 401; the TCP probe must also reject anonymous management `GET /tools`. Manual and RC Native smoke require `CLEVER_AUTH_REQUIRED=true`, and the packaged JVM RC gate independently checks anonymous management rejection. A successful authenticated call alone is not evidence that authentication remains enforced. After registration of the local smoke Tool, the Native binary must also pass authenticated HTTP/3 `tools/call` and verify the fixture result (not just a UDP port-bind check). Both TCP curl and the HTTP/3 client verify the generated `CLEVER_TLS_CERT` as their explicit local trust anchor and require hostname verification. The RC packaged JVM TLS probe likewise uses `curl --cacert`, and `CLEVER_SMOKE_INSECURE_TLS=true` is rejected before starting a Native smoke. An isolated `aioquic==1.3.0` probe is installed before native compilation only in the manual Native diagnostics and RC workflows; the RC tests its packaged JVM HTTP/3 route before building Native. The probe's version is written to release provenance. A missing HTTP/3 client, missing configured probe port when HTTP/3 is enabled, failed handshake, unexpected version, or failed HTTP/3 response must block GA. This is independent of the TCP/TLS and native JNI gates.

The workflow produces six exact-candidate assets: the four raw evidence files below, plus
`clever-<version>-jvm.tar.gz` and
`clever-<version>-aot-linux-amd64.tar.gz` assembled without rebuilding either runtime.

- shaded `clever-core-<version>.jar`
- `clever-<version>-linux-amd64.tar.gz` containing the executable Native binary
- `release-candidate.txt` with SHA, tree, version, platform, and toolchain provenance
- `release-checksums.sha256` — portable SHA-256 manifest covering the raw JAR,
  raw Native archive, provenance, **JVM deployment tarball and AOT deployment tarball**.
  Its five entries use basenames, so users can verify all payloads after downloading
  the six candidate files together with `sha256sum -c release-checksums.sha256`.

Before uploading the candidate, the workflow runs `scripts/verify_release_artifacts.py` and fails if any checksum, SHA/tree/version, pinned HTTP/3 probe identity, shaded JAR entry point, archive filename/path/mode or Linux-amd64 ELF architecture disagrees. The workflow uploads all six files as the GitHub Actions artifact `clever-jvm-aot-rc-<VERSION>-<CANONICAL_SHA>-<ATTEMPT>`, downloads it by ID and reruns the checks for both the raw evidence and JVM/AOT deployment tarballs. The release-artifacts directory must contain **exactly four regular files** (JAR, Native tar.gz, provenance manifest and checksum file). Extra files/directories, symbolic links and SNAPSHOT version identities fail closed, even if checksums otherwise match. This prevents unverified files from entering the single artifact upload. These offline structural checks supplement, rather than replace, the earlier executable JVM/Native smoke. The verifier reads the JAR's actual main manifest section (including folded attributes) instead of searching for a `Main-Class` byte substring. Duplicate or case-ambiguous manifest entries, duplicate attributes, or a `Main-Class` found only in a named sub-section fail closed. Native archives must contain one executable regular-file member with a valid ELF64 little-endian x86-64 header, a bounded program-header table, and a completely readable member. This is **structural evidence only**: passing it is not a substitute for exact-candidate Native startup, Logback reflection, QUIC JNI and HTTP/3 protocol smoke.

The candidate artifact has a 14-day retention period. Download **all six**
files from **Artifacts** on the successful workflow run, or use the run ID
to download them into a clean local directory. Set `VERSION` and
`CANONICAL_SHA` to match the verified run. Set `ATTEMPT` to its numeric GitHub Actions run
attempt, such as `1`.

```bash
gh run download "$RUN_ID" \
  --name "clever-jvm-aot-rc-$VERSION-$CANONICAL_SHA-$ATTEMPT" --dir candidate-files
(cd candidate-files && sha256sum -c release-checksums.sha256)
```

For the stricter independent provenance/ELF/JAR verifier, keep the four
raw assets in `release-artifacts/` and reference both deployable archives
from the downloaded candidate directory:

```bash
python3 scripts/verify_release_artifacts.py \
  --artifacts release-artifacts \
  --distributions-dir candidate-files \
  --sha "$CANONICAL_SHA" \
  --tree "$CANONICAL_TREE" \
  --version "$VERSION" \
  --netty-version "$NETTY_VERSION"
```

Here `CANONICAL_SHA`, `CANONICAL_TREE`, `VERSION` and `NETTY_VERSION`
must be taken from the verified exact RC provenance and source tree. The
four raw files are the JAR, Native archive, provenance and the checksum manifest.
This verifier requires **exactly** those four files under `release-artifacts/`
but additionally requires the two matching distribution tarballs and their
checksums when `--distributions-dir` is supplied.

Compare `CANONICAL_TREE` with `git rev-parse "$CANONICAL_SHA^{tree}"` and verify the SHA-256 digests for the six files from the successful run. Manual diagnostic artifacts are deliberately prefixed `diagnostic-only-` and must never be promoted as GA artifacts.

Verify the uploaded manifest SHA/tree/version against the canonical commit before promotion.

## Two deployment formats

The exact-candidate JVM and Native Image binaries are inputs to
`distribution/package.py`, which creates one deterministic JVM tarball and a separate
tarball for each verified AOT target. Both RC workflows exercise the installed JVM package before any Native build. The Linux, macOS and Windows jobs verify the JVM archive digest and exercise startup using the same artifact without rebuilding. The release workflow unpacks the AOT
tarball before its existing full native runtime protocol smoke, so the
strict JNI/QUIC/HTTP3/PostgreSQL/MCP gate exercises the exact installed package
rather than an unpackaged binary. The JVM RC similarly exercises the
unpacked JVM tarball and restarts that installed package. Both contain `bin/clever`, configuration
templates and the same operational directories. The JVM variant needs Java 25;
the AOT variant needs a compatible Linux amd64 system but no Java runtime.
Independent `distribution/package.py verify` compares every tar entry and
payload checksum with the original candidate; assembling or verifying a
distribution is **not** permission to bypass either runtime acceptance gate.

Publication requires the project's own approved LICENSE and third-party
attributions; `--release-grade` blocks an unlicensed public package. Keep raw
candidate evidence alongside deployable tarballs to preserve reproducibility
and traceability. The 0.3.41 historical JVM-only candidate does not
automatically acquire Native GA evidence through this change.

The workflow uploads the five-file third-party audit separately as `clever-third-party-audit-aot-<VERSION>-<CANONICAL_SHA>-<ATTEMPT>`. It verifies canonical filenames, checksums and cross-report candidate SHA, version, dependency-input and JAR digests before upload and after downloading the artifact by ID. The Shade report covers one completed `clever-core` execution, checks visible collision survivors against the actual JAR and flags truncated paths as unknown. Download the audit artifact before its 14-day retention period ends and verify and retain it independently. [GA legal release gate](GA_RELEASE_LEGAL_GATE.md)

## 5. Promote

Only after the exact-candidate workflow is green and the applicable release acceptance has been signed off may `main` move to `CANONICAL_SHA` for GA promotion. Promotion must be a fast-forward from the recorded base.

Do not rebuild or rewrite the release tree between the successful RC run and promotion. Any source/tree change requires a new canonical SHA, new RC tag, and a complete exact-candidate run.

## 6. Publish the two GA deployment formats without rebuilding

Manually create the final version tag on the same canonical SHA that passed the RC workflow.

```bash
: "${VERSION:?Set VERSION to the approved Native release version}"
CANONICAL_SHA=<canonical-sha>
git tag -a "v$VERSION" "$CANONICAL_SHA" -m "Clever $VERSION"
git push origin "refs/tags/v$VERSION"
```

Manually create the GitHub Release with both deployment tarballs (JVM and
AOT), the exact raw JAR and Native binary tarball, and the candidate manifest
and checksum evidence from the successful RC workflow.
Only publish with the project's **reviewed** LICENSE and NOTICE included
in the exact canonical source tree and **both** deployment archives. Before
publication, independently verify the six downloaded candidate files against
`release-checksums.sha256`, run `scripts/verify_release_legal.py` with
`--release-grade --expected-archive-count 2` to compare the archives with the
canonical source bytes, and retain the JSON evidence. When independent review
digests are configured, both LICENSE and NOTICE pins must match. Third-party
redistribution requirements remain separate. [GA legal release gate](GA_RELEASE_LEGAL_GATE.md)

A successful candidate run alone does not establish public GA readiness or satisfy
third-party redistribution requirements. Adding LICENSE/NOTICE
after building an RC changes the exact source tree/archive identity and
requires a **fresh exact-SHA candidate run**, not a post-hoc GA promotion.

Do not run a second package/native-image build to create GA binaries. A rebuilt artifact is a different candidate and must go through the full RC gate again.
