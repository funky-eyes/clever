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
