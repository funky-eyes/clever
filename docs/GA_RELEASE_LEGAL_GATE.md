# GA legal-release gate (JVM and AOT)

This is an **integrity and packaging** gate, not legal advice, a license choice,
a third-party license scanner, or a substitute for authorized legal review.
Clever must **not** copy Apache Seata's LICENSE/NOTICE and assume it covers Clever.

## Required sign-off and source identity

Before public GA, an authorized reviewer must approve root `LICENSE` and
`NOTICE`, including required third-party attributions. Record the exact
reviewed SHA-256 digests as protected repository Actions variables:

- `CLEVER_APPROVED_LICENSE_SHA256`
- `CLEVER_APPROVED_NOTICE_SHA256`

Never fabricate placeholders or license terms. Matching a reviewed digest does
**not** establish that the document is legally sufficient. The final canonical
commit and both deployment archives must contain byte-identical approved docs.

Both RC workflows allow an **unpublished Draft** when neither approval digest
is configured, so JVM/Native runtime testing can precede legal sign-off.
When either digest is configured, both must be present and the release-grade
integrity check must pass. A green Draft workflow without approval is **not** GA.

## Independently check downloaded candidate archives

Run from the exact candidate source checkout with reviewed digests configured:

```sh
python3 scripts/verify_release_legal.py --root . --release-grade \
  --expected-archive-count 2 \
  --approved-license-sha256 "$CLEVER_APPROVED_LICENSE_SHA256" \
  --approved-notice-sha256 "$CLEVER_APPROVED_NOTICE_SHA256" \
  --archive "candidate-files/clever-$VERSION-jvm-linux-amd64.tar.gz" \
  --archive "candidate-files/clever-$VERSION-aot-linux-amd64.tar.gz"
```

For JVM-only GA pass just the JVM archive with `--expected-archive-count 1`.
Check the emitted `PACKAGE_CONSISTENCY_PASS` JSON, which records approved
source legal digests, archive SHA-256s, and whether legal bytes match exactly.

Missing/blank/placeholder files, wrong hashes, unsafe paths, duplicate archive
entries (including non-legal files), non-regular members (symlinks, devices or
FIFOs), missing packaged documents and archive-count mismatches fail closed.
The member-integrity checks cover **every ZIP/TAR entry**, not only LICENSE
and NOTICE; this is still not a substitute for the full distribution verifier.
Always also perform the existing independent checksum/provenance/JAR/ELF
checks, real runtime smoke and third-party legal/attribution audit.

## Third-party dependency inventory (auditor input, not a legal verdict)

The release-only JVM and JVM+AOT RC workflows collect a reproducible third-party
**dependency metadata** report after the full JVM test pass. It includes:

- All npm v3 lockfile packages (including tooling/optional packages), exact
  versions, the lockfile's **claimed** license metadata and integrity strings.
  This is a conservative inventory, **not** proof each package is in Vite output
  or that npm metadata is legally correct.
- Direct JVM dependencies declared by the frozen Maven POM/BOM, including
  Linux-native transport classifiers. Test and provided scopes are excluded.
- The resolved transitive Java dependency tree from
  maven-dependency-plugin 3.8.1 using the release's real Linux runtime profile.

To reproduce the inventory from the frozen checkout on GraalVM JDK 25:

```sh
review_dir=$(mktemp -d)
mvn -B -ntp -pl core -am \
  org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree \
  -Dscope=runtime -DoutputType=json \
  -DoutputFile="$review_dir/maven-runtime.json"
python3 scripts/build_third_party_inventory.py --root . \
  --maven-tree "$review_dir/maven-runtime.json" \
  --require-runtime-tree \
  --output "$review_dir/third-party-inventory.json"
sha256sum "$review_dir/third-party-inventory.json"
```

The CLI fails closed for missing/duplicate npm metadata, lock/POM drift,
incomplete or mismatched Maven direct dependencies, missing classifiers,
invalid provenance and unsafe output replacement. Both RC workflows
write a SHA-256 manifest for the complete Maven runtime tree and dependency
inventory. **After** independently verifying the exact JVM or JVM+AOT
candidate, they use `scripts/preserve_third_party_audit.sh` to create an
additional, unpublished **audit-only GitHub Draft Release**, with the tag
`candidate-audit-jvm-VERSION-SHA` or `candidate-audit-aot-VERSION-SHA`.
It contains exactly five files: the resolved Maven runtime tree, the npm/Maven
dependency inventory, **shipped JVM binary content evidence**, **Maven Shade
resource-collision evidence**, and a SHA-256 manifest covering all four data
files. The script requires the SHA-256 manifest to contain exactly the four expected
data files, once each, using canonical checksums and filenames. It rejects
missing, duplicated, unexpected, absolute or traversal entries before creating
the audit tag, and repeats this validation after downloading the Draft.
It also checks the lightweight tag's commit SHA, Draft state, expected asset
names and re-downloaded bytes/checksums. Before creating the audit tag, the publisher additionally cross-checks the
Maven/npm inventory version, the shipped-JAR evidence's inventory SHA-256, and
the Shade overlap report's exact candidate SHA and JAR SHA-256. Mismatched
reports fail the RC even when their newly generated checksum manifest passes.
The GitHub Actions job summary links to this independent Draft Release and
records the inventory hash. It never uses GitHub Actions artifact storage, which the
project intentionally avoids, and never modifies the four/six independently
verified deployable candidate assets.

Draft Releases are **not immutable**, and the project does not apply an
automatic retention policy to this audit-only Draft. Reviewers must download
and verify the checksum manifest against the exact candidate, retain a
reviewer-approved copy under the organization's records policy, and restrict
any later mutation/deletion of the Draft. Metadata capture does not confer
license or GA approval.

The binary content audit (`scripts/audit_jvm_binary_contents.py`) fingerprints
the exact released shaded JAR, records embedded LICENSE/NOTICE-like resources,
Maven POM metadata, native/JNI libraries and **all** packaged frontend static
assets (including HTML, fonts and images). It now stores size and independent
SHA-256 for each of those resources, bounded by per-file and aggregate ZIP
expansion limits to avoid processing unexpectedly large or compressed-bomb
review inputs.
It does **not** inspect original dependency license grants or establish which
overlapping resources were discarded during shading. The separate
`scripts/audit_maven_shade_overlaps.py` report captures conflicting source
JAR names and the visible resource paths from the *same* Maven packaging run.
The collision parser is scoped to exactly one completed `clever-core` Maven
Shade execution. Warnings from unrelated Maven reactor modules before or
after that window are excluded; missing or ambiguous core execution fails
closed. Maven Shade can truncate long resource lists (`- N more...`), so its
report records the number of unlisted entries and expressly flags incomplete groups.
It now reconciles each **visible** collided resource path against the *actual*
shaded JVM JAR: reviewers can distinguish retained versus missing paths,
inspect surviving LICENSE/NOTICE SHA-256 digests, and prioritize groups with
missing legal-like resources. The report never attributes a surviving file to
a specific input JAR; identical names can refer to different legal text.
Truncated resource paths remain **unknown**, not automatically safe.
Counts of survivors are per collision-group listing, not unique paths.
An overlap warning or a successful report is not a complete license inventory
or legal approval. This report reuses the staged JAR and Maven package log,
without a second build or any Native Image invocation.

**Still required:** authorized reviewers must inspect actual Maven POM license
files and binary/resource attributions, the real frontend Vite bundle and any
vendored/native/JNI components, transitive notices, copyright ownership,
redistribution terms and final LICENSE/NOTICE completeness. A lockfile's
`license` string or a Maven coordinate is never sufficient legal approval.
A green inventory check therefore does **not** unblock public GA.

## Exact-SHA release safety

**Never** take a Draft RC built without LICENSE/NOTICE, add those documents
later, and publish the old Draft bytes as GA. Legal additions change the
source tree and deployable archive bytes. Commit the *approved* legal files
before canonical freeze, rerun the exact-SHA candidate and download its
assets, then complete this gate before public promotion. Retain approval
records and verification JSON as immutable release evidence.

The workflows create Draft Releases only. A human publisher must not
publish them without this gate and all other GA criteria satisfied.

## Fast developer regression

```sh
python3 -m unittest discover -s scripts/tests -p 'test_release_legal*.py' -v
```

The tests run within existing stdlib CI discovery. No extra Native Image
build, workflow or placeholder legal document is required.
