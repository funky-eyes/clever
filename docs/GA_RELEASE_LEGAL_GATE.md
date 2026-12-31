# Project license, NOTICE and exact-archive integrity checks

Clever is an independent project, not an ASF project. Project-owned
material uses the conjunctive expression `Apache-2.0 AND
LicenseRef-Anti-996-1.0`, declared in [LICENSE](../LICENSE) and
[NOTICE](../NOTICE). **Both terms apply together.** See
[licensing policy](LICENSE_POLICY.md) and the complete
[Apache-2.0](../LICENSES/Apache-2.0.txt) /
[Anti-996](../LICENSES/Anti-996-1.0.txt) texts.

No ASF PMC vote, ASF trademark approval or external legal-department
sign-off is a technical requirement. Distribution still requires
license authority and preservation of third-party notices.

## Release archive byte-integrity gate

The checked-out source is authoritative: the final canonical Git tree
contains `LICENSE`, `NOTICE` and both complete license texts under
`LICENSES/`. The JVM/AOT packager includes all four files, and the
release-byte verifier checks both root files **and**, for an AND-declared
source tree, the two complete texts. It rejects missing or changed
terms but cannot resolve copyright ownership or third-party licensing.
JVM and Native RC workflows invoke
`scripts/verify_release_legal.py --release-grade`. The verifier requires each
archived LICENSE/NOTICE to match the checked-out source byte-for-byte and emits
SHA-256 digests for source and archives. Repository release policy additionally
requires both `CLEVER_APPROVED_LICENSE_SHA256` and
`CLEVER_APPROVED_NOTICE_SHA256` when review digests are configured, and matching
archive bytes. Both RC workflows pass the optional repository variables to
the verifier. When either is configured, the workflow requires both and the
verifier checks the exact archived LICENSE and NOTICE bytes against them. If
neither is set, the workflows can still retain candidate artifacts. The release
maintainer authorizes and performs publication after functional, dependency
and artifact checks.

Example for a JVM-only release candidate:

```sh
python3 scripts/verify_release_legal.py --root . --release-grade \
  --expected-archive-count 1 \
  --archive "candidate-files/clever-$VERSION-jvm-linux-amd64.tar.gz"
```

The dual-runtime candidate uses `--expected-archive-count 2` with both
JVM and AOT archives. For an additional independent byte pin, operators
may supply both `--approved-license-sha256` and
`--approved-notice-sha256`. They provide independent byte pins, not proof of
licensing authority or compliance. The CLI options are optional, but repository
release policy requires both configured review pins to match. The RC workflows enforce this conditional pairing before uploading any candidate artifact.

The verifier rejects missing/placeholder/non-regular legal files, incorrect
archive counts, unsafe or duplicate archive entries, and mismatching bytes.
Matching root files **does not establish** third-party licensing completeness,
and does not automatically authorize public GA. A new license/notice commit
changes the tree and requires a fresh exact-SHA candidate.

## Third-party dependency inventory (auditor input, not a legal verdict)

Netty now uses version `4.2.22.Final` consistently in the root POM, embedded JAR resources, release archives and legal regression tests. The upstream 4.2.22-tagged NOTICE, Quiche and BoringSSL files have the same Git blob IDs as in 4.2.21: `21367472ae93ec2e7e2fc2998589023498b0ef18`, `c044775c1d9e6065434d079e852e1a4865dfdf0b` and `37a5b7439bf6d245179326da069fa561e20067ef`. The three texts were also verified byte-for-byte against the 4.2.22 native QUIC JARs for Linux and macOS, on x86-64 and AArch64. Tests bind those exact source bytes and verify the Clever packaged copies. This checks these three texts only; it does not establish the shipped native-component inventory or complete the wider third-party license audit.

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

For each resolved Maven runtime artifact, the release inventory also fingerprints
its original local-repository POM and JAR, records directly declared POM
license metadata, and hashes original LICENSE/NOTICE/COPYING-like JAR resources.
These are **source-input fingerprints**, not automatically inherited Maven
license declarations or evidence the particular dependency bytes survived
shading. Review them alongside the shipped-JAR resource hashes and Shade
collision report. Missing original runtime POM/JAR bytes fail the release
inventory step rather than silently becoming a license approval.

The CLI fails closed for missing/duplicate npm metadata, lock/POM drift,
incomplete or mismatched Maven direct dependencies, missing classifiers,
invalid provenance and unsafe output replacement. Both RC workflows
write a SHA-256 manifest for the complete Maven runtime tree and dependency
inventory. After independently verifying the exact JVM or JVM+AOT candidate,
they upload a separate GitHub Actions artifact named
`clever-third-party-audit-jvm-<VERSION>-<CANONICAL_SHA>-<ATTEMPT>` or
`clever-third-party-audit-aot-<VERSION>-<CANONICAL_SHA>-<ATTEMPT>`.
It contains exactly five files: the resolved Maven runtime tree, the npm/Maven
dependency inventory, **shipped JVM binary content evidence**, **Maven Shade
resource-collision evidence**, and a SHA-256 manifest covering all four data
files.

`scripts/verify_third_party_audit_artifact.sh` requires the SHA-256 manifest to
list each expected data file exactly once, using canonical checksums and
filenames. It also checks candidate SHA, version, dependency-input and JAR
digests across the reports. Mismatched reports fail the RC even when the
checksum manifest passes. The workflow checks the audit before upload and
repeats verification after downloading the artifact by ID.

Download the audit artifact under **Artifacts** on the successful run, or use
its run ID. Set `KIND` to `jvm` for the JVM gate or `aot` for the dual-runtime
gate, and set `VERSION` and `CANONICAL_SHA` from the verified run. Set
`ATTEMPT` to its numeric GitHub Actions run attempt, such as `1`.

```bash
gh run download "$RUN_ID" \
  --name "clever-third-party-audit-$KIND-$VERSION-$CANONICAL_SHA-$ATTEMPT" --dir candidate-audit
bash scripts/verify_third_party_audit_artifact.sh "$CANONICAL_SHA" "$VERSION" candidate-audit
```

The audit artifact has a 14-day retention period. Download it before expiry,
verify the checksum manifest against the exact candidate and retain a copy
under the organization's records policy. Metadata capture does not confer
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
The Shade audit also consumes the exact resolved original-Maven evidence and
compares each **visible LICENSE/NOTICE collision separately for every input
JAR** against the surviving shaded resource SHA-256. Its per-source results
distinguish identical retained bytes, different surviving bytes, missing
survivors and unmapped/ambiguous inputs. The comparison is bound to the input
inventory SHA-256; the audit artifact verifier rejects mismatched provenance.
An exact match means equal bytes, **not** that all original notices are retained
or that any redistribution obligation is satisfied. Truncated warning paths
remain unknown, and collisions may involve multiple legally distinct texts.

It now reconciles each **visible** collided resource path against the *actual*
shaded JVM JAR: reviewers can distinguish retained versus missing paths,
inspect surviving LICENSE/NOTICE SHA-256 digests, and prioritize groups with
missing legal-like resources. The report never attributes a surviving file to
a specific input JAR; identical names can refer to different legal text.
Truncated resource paths remain **unknown**, not automatically safe.
Counts of survivors are per collision-group listing, not unique paths.
An overlap warning or a successful report is not a complete license inventory
or license-compliance review. This report reuses the staged JAR and Maven package log,
without a second build or any Native Image invocation.

**Confirmed binary notice retention:** PostgreSQL JDBC Driver 42.7.13
publishes a binary-redistribution condition requiring the upstream copyright
notice, conditions and disclaimer. The original upstream
[REL42.7.13 LICENSE](https://github.com/pgjdbc/pgjdbc/blob/REL42.7.13/LICENSE)
is retained verbatim as
`LICENSES/third-party/postgresql-42.7.13.txt`, embedded in the shaded JAR
under `META-INF/clever/` and included in both JVM and AOT distribution
archives. Tests bind its upstream Git blob and the exact source/JAR/archive
bytes to the frozen dependency version. This independent third-party license
is **not** relicensed under Clever's Apache-2.0 AND Anti-996 terms, and this
limited curated-license retention does not clear all other dependency
obligations. Checker Qual 3.55.1 and SLF4J API 2.0.17 also require retention
of their independent MIT copyright and license conditions; exact upstream
Git-tag texts are kept at `LICENSES/third-party/checker-qual-3.55.1.txt`
and `LICENSES/third-party/slf4j-api-2.0.17.txt`, embedded into the JVM JAR
and included in both distribution formats. The upstream root NOTICE texts for
gRPC Java 1.83.1 (Git blob `f70c5620cf75a7c10de39134b889d4c4379b33d2`)
and Netty 4.2.22.Final (Git blob
`21367472ae93ec2e7e2fc2998589023498b0ef18`) are independently
preserved at `LICENSES/third-party/grpc-java-1.83.1-NOTICE.txt` and
`LICENSES/third-party/netty-4.2.22.Final-NOTICE.txt`, both in the shaded
JVM JAR and distribution archives. Their original Git-tag blobs are
checked by regression tests and the actual JAR/archive copies are verified
byte-for-byte. The Netty QUIC-linked original
[Quiche BSD-2-Clause terms](https://github.com/netty/netty/blob/netty-4.2.22.Final/license/LICENSE.quiche.txt),
Git blob `c044775c1d9e6065434d079e852e1a4865dfdf0b`,
and [BoringSSL notices](https://github.com/netty/netty/blob/netty-4.2.22.Final/license/LICENSE.boringssl.txt),
Git blob `37a5b7439bf6d245179326da069fa561e20067ef`,
are also preserved independently in
`LICENSES/third-party/netty-4.2.22.Final-quiche-LICENSE.txt` and
`LICENSES/third-party/netty-4.2.22.Final-boringssl-LICENSE.txt`
and verified in the JAR/archive. Quiche expressly requires copyright,
conditions and disclaimer retention in binary redistribution.
This fixes concrete source-JAR collision/linked-native attribution
retention risks; **it is not a finding that every optional Netty NOTICE
component is shipped**. Continue checking the *actual* emitted JNI,
native QUIC license resources (including whether Apple dnsinfo applies),
Jackson, and frontend Vite/Ant Design assets against their original
licenses before declaring this gate complete. It does not establish that
all gRPC/Jackson/native/GUI components or GPL/MySQL grants are satisfied.

**Rust in the Netty QUIC binaries.** The
[Rust notices](../LICENSES/third-party/netty-4.2.22.Final-quic-rust.txt)
preserve the MIT option and any additional notices in the listed files.
The five Netty 4.2.22.Final QUIC libraries in the reviewed JVM JAR contained
source paths for 14 registry crate versions and 11 Rust library dependency
versions across platforms. These include bytes 1.12.2, slab 0.4.12,
libm 0.2.16 and zmij 1.0.23. Build paths are attribution leads. They do
not prove reachability or provide a complete list of linked code.

[Netty's native build](https://github.com/netty/netty/blob/netty-4.2.22.Final/codec-native-quic/pom.xml)
pins [Quiche](https://github.com/cloudflare/quiche/tree/7ccccc7b7f4bd4ec6bc70219fdbe491024f5cb0b)
but the upstream tree does not pin a Cargo.lock for this build. Separate
symbol evidence adds adler2 and object versions matched to the Rust library
lockfiles. For serde and either, the notice labels reference sources without
asserting exact linked versions. The 13 inspected either releases from
1.8.0 through 1.19.0 share the same LICENSE-MIT bytes.

For a new build, inspect every emitted QUIC library, including non-Linux
classifiers. Match registry archives to the crates.io index checksum and
Rust library dependencies to the relevant Rust revision's `library/Cargo.lock`.
For each URL in the notices, extract the named member without normalizing
its bytes and compare its SHA-256 with the following text digest. Identical
texts share one copy. Compare Rust's COPYRIGHT, LICENSE-MIT and
LICENSES/Unicode-3.0.txt with each of the three recorded revisions. Check
REUSE.toml for file-level terms, including Unicode tables and the backtrace
and mpmc credits in the standard library. Revisit newly linked components
and any additional file-level terms before updating the regression digest.
Verify the resulting notice in the shaded JAR and both archive formats.

**JVM MySQL redistribution boundary:** The Maven Shade configuration excludes
`com.mysql:mysql-connector-j` from `clever-core.jar`. Runtime MySQL support
instead uses an independently obtained Connector/J 9.7.0 JAR placed by the
operator under `libs/`. The JVM launcher validates that directory and each
listed JAR and adds only those approved local paths to its classpath.
The release archive contains **an empty `libs/`**; the older
`CLEVER_MYSQL_DRIVER_JAR` setting is a compatibility/CI override, not the
normal installation procedure. Real MySQL CI resolves its own driver outside
the generated JAR and verifies actual installed-launcher `libs/` startup,
while failing if `com/mysql/cj/` or Connector/J Maven metadata survives the shaded
output. The Native build excludes both Connector/J and H2 and supports PostgreSQL only;
verify the actual Native build classpath and executable as well as the JVM archive.
Neither the JVM release archive nor Clever-owned licensing may
redistribute that test driver, and no presumed Universal FOSS Exception
coverage is asserted. Native's other third-party components still require their own review.

**Still required:** maintainers must inspect actual Maven POM license
files and binary/resource attributions, the real frontend Vite bundle and any
vendored/native/JNI components, transitive notices, copyright ownership,
redistribution terms and final LICENSE/NOTICE completeness. A lockfile's
`license` string or a Maven coordinate is never sufficient license-compliance review.
A green inventory check therefore does **not** unblock public GA.

## Runtime components and generated browser helpers

Keep attribution files separate from Maven Shade's shared resource names.
The JVM verifier checks a single byte-identical entry under
`META-INF/clever/LICENSES/third-party/` for each of the files below.
The package contract also checks the original bytes in both installer
layouts. Distribution tests use synthetic payloads. The release job
checks the actual JAR and archive.

Check the resolved version and original bytes before accepting an update.
The tests pin SHA-256 over each stored text, including original whitespace.
These links identify the source files. For text extracted from a larger
file the digest covers the excerpt in Clever.

| Upstream file | SHA-256 of retained text |
| --- | --- |
| [joni-2.2.6-LICENSE.txt](https://github.com/jruby/joni/blob/c607318fef3b7d709c75201f309f6c938c24a16a/LICENSE) | `cd6c90a4a6f514d1e797f090839d0fc553b61ff032037ec1cd94ab437ba68159` |
| [jcodings-1.0.63-LICENSE.txt](https://github.com/jruby/jcodings/blob/536fd52a82c98e83973900d0d7d5d30c31880323/LICENSE.txt) | `5d3d477f7450dc6abb60ede67707f3365836cb4caf914f63d0c2baa3a5e7764e` |
| [animal-sniffer-annotations-1.27-LICENSE.txt](https://github.com/mojohaus/animal-sniffer/blob/5adf3aad06658c44de48ba2fddf9819685230e5f/LICENSE) | `0d17e86dbd1f3504cfa311e67827e1569ad27bbfff29cc405194e4a2549e9df8` |
| [protobuf-java-3.25.9-LICENSE.txt](https://github.com/protocolbuffers/protobuf/blob/081fbf471d9ee13a1d95c652796655e62d599c07/LICENSE) | `6e5e117324afd944dcf67f36cf329843bc1a92229a8cd9bb573d7a83130fea7d` |
| [h2-2.4.240-LICENSE.txt](https://github.com/h2database/h2database/blob/c8eb81be7a30786b7534377a7e475bdaa08aeeb8/LICENSE.txt) | `827b84bb8f84dbd60d1a8955cefab142d65cc17d267e32996db400138a1e0fcf` |
| [logback-1.5.18-LICENSE.txt](https://github.com/qos-ch/logback/blob/b2a02f065379a9b1ba5ff837fc08913b744774bc/LICENSE.txt) | `39a40e634ad63b550cc3e9e20d5a8dd740bed89f22650150b55fc298b9be736e` |
| [lgpl-2.1.txt](https://github.com/spdx/license-list-data/blob/8a04f0303d95c4f932210b118588c662665bd383/text/LGPL-2.1-only.txt) | `5749785c8bdefafcb5d798270ed0a967036fe2ca63dcedade1627565dfef81d2` |
| [rolldown-1.2.13-LICENSE.txt](https://github.com/rolldown/rolldown/blob/v1.2.13/LICENSE) | `23ecfff35a5a2e80d92142f75228912c3b1abc4b5a8337a821ff4397e2f9f734` |
| [rolldown-1.2.13-THIRD-PARTY-LICENSE.txt](https://github.com/rolldown/rolldown/blob/v1.2.13/THIRD-PARTY-LICENSE) | `a877291d800ed43692f3f9ae09d8e01cc6f7293ad39d43896059c188ffbb8b7c` |
| [vite-8.2.2-LICENSE.txt](https://github.com/vitejs/vite/blob/v8.2.2/LICENSE) | `692057af3d664cbb79ac38293eb50aa3c4987f8182e2a440136e59e08f1b4a54` |
| [rolldown-1.2.13-es-module-shims-LICENSE.txt](https://github.com/guybedford/es-module-shims/blob/1.2.0/LICENSE) | `13dc18f97f767475f7ad48fdd12a2e45be30fb309c604730f406f625cf7d8f7f` |
| [animal-sniffer-annotations-1.27-IgnoreJRERequirement.txt](https://repo.maven.apache.org/maven2/org/codehaus/mojo/animal-sniffer-annotations/1.27/animal-sniffer-annotations-1.27-sources.jar) | `406e252a6601b0a9d873d32d413b02fe2fa953d790e42a65dcde6ead022f82e5` |
| [jackson-jq-2.0.0-alpha1-COPYING.txt](https://github.com/eiiches/jackson-jq/blob/2.0.0-alpha1/COPYING) | `aeab55d12e9b037333d65f970599616b400f0eca8b4ffd29d6a0c1d7adbe2c14` |
| [netty-4.2.22.Final-Utf8Validator.txt](https://repo.maven.apache.org/maven2/io/netty/netty-codec-http/4.2.22.Final/netty-codec-http-4.2.22.Final-sources.jar) | `e7c19078eb786ef817fcecf8a234f564e00de11791d1b4ff46197770b103ae9d` |
| [netty-4.2.22.Final-io_uring.txt](https://repo.maven.apache.org/maven2/io/netty/netty-transport-native-io_uring/4.2.22.Final/netty-transport-native-io_uring-4.2.22.Final-sources.jar) | `f0031584ec81ca479fdcb1d8cc99a62a81f37ff1b67f875f9123eb5c039a89f7` |
| [netty-4.2.22.Final-logging.txt](https://repo.maven.apache.org/maven2/io/netty/netty-common/4.2.22.Final/netty-common-4.2.22.Final-sources.jar) | `4729a2a32a6d67c09673092e9f503fb6d636fb3c3f7d14cd212de9bc969128d1` |
| [h2-2.4.240-CompressLZF.txt](https://repo.maven.apache.org/maven2/com/h2database/h2/2.4.240/h2-2.4.240-sources.jar) | `6778943157b9452f3940184357e293228522a207345f150c0497a0e61367e591` |
| [h2-2.4.240-JdbcConnectionPool.txt](https://repo.maven.apache.org/maven2/com/h2database/h2/2.4.240/h2-2.4.240-sources.jar) | `4ceef5443126315580b1e0217b2f12f3ecf94c3a6b8f1f44dcc22efd43263258` |
| [rc-async-validator-6.0.0-url-regex-LICENSE.txt](https://github.com/kevva/url-regex/blob/v5.0.0/license) | `b66429f3556ed500da908cf21c2e7f648ac1e0ec52274f0f49453ed3ee8f4369` |
| [rc-async-validator-6.0.0-ip-regex-LICENSE.txt](https://github.com/sindresorhus/ip-regex/blob/v4.3.0/license) | `48da2f39e100d4085767e94966b43f4fa95ff6a0698fba57ed460914e35f94a0` |
| [rc-input-1.3.1-react-textarea-autosize-LICENSE.txt](https://github.com/Andarist/react-textarea-autosize/blob/v3.3.0/LICENSE) | `2c2a938456c54cab1c4ecd38ea08230c063d9f1a478fc30ec5b172682f9fb1b1` |
| [rc-util-1.14.1-mui-LICENSE.txt](https://github.com/mui/material-ui/blob/v6.4.12/LICENSE) | `f776953f07d3086635fd33953bcde47ba66fedaeb9a7cbc6ece2d4cb03cc56f8` |
| [emotion-hash-0.8.0-murmurhash-js-LICENSE.txt](https://github.com/garycourt/murmurhash-js/blob/0197ce38bedac0e05f40b9d7152095d06db8292c/README.md) | `00309875dc165cf120f89b6d04ff97b9958bbc7b9db1a26457a602dcf4e35937` |

Jackson-jq's COPYING lists the [generated runtime resource](https://github.com/eiiches/jackson-jq/blob/2.0.0-alpha1/jackson-jq/src/main/resources/net/thisptr/jackson/jq/jq.json)
alongside test fixtures. Check the shipped `net/thisptr/jackson/jq/jq.json`
against SHA-256 `f0d1574d030a06330d0b8ef02f0190ad5823bb5099587fc40a8b5d7da335a664`.
Retain the complete upstream file, including its attribution to Stephen Dolan.
The references to test fixtures and documentation describe upstream materials.

The [PerfMark 0.27.0 NOTICE](https://github.com/perfmark/perfmark/blob/v0.27.0/NOTICE)
identifies Google LLC. Preserve that credit for `perfmark-api` in the root
NOTICE. If the agent or trace viewer enters the distribution, review the
separate ASM, Catapult and Polymer entries before accepting the candidate.

For JSR305 3.0.2, compare the first six lines of the four
`javax/annotation/concurrent` source files named in NOTICE with the
[released source JAR](https://repo.maven.apache.org/maven2/com/google/code/findbugs/jsr305/3.0.2/jsr305-3.0.2-sources.jar).
They carry Brian Goetz's [Creative Commons Attribution 2.5](https://creativecommons.org/licenses/by/2.5/legalcode.en)
credit. Check those class entries separately from the Maven artifact license.

The Netty Common logging notice is identical at lines 16–39 of
`MessageFormatter.java`, `FormattingTuple.java`, `InternalLogger.java`,
`JdkLogger.java`, `Log4JLogger.java` and `CommonsLogger.java` under
`io/netty/util/internal/logging/`. Keep the dates in this copy separate
from those in the SLF4J API artifact.

For Netty 4.2.22.Final retain lines 1–35 of
`io/netty/handler/codec/http/websocketx/Utf8Validator.java` and lines
1–22 of `io_uring.h` from the respective source archives. Check the
ordinary and gRPC-relocated validator classes. Inspect the Linux JNI
libraries separately. Header inclusion alone cannot establish how much
code a native binary incorporates or select a license option.

The Protocol Buffers notice covers both Java and Java Util. Logback Classic
and Core share the upstream Logback declaration. The H2 file includes the
complete EPL 1.0 text as well as the MPL 2.0 text. The separate LGPL 2.1
copy comes from SPDX. See [NOTICE](../NOTICE) for the corresponding source
archives. Preserve each component's license options when reviewing a
release. Shading may alter manifests, service registries, metadata and
module descriptors even when class bytes match.

The three source excerpts are original comment blocks from the linked
source JARs. Animal Sniffer's `IgnoreJRERequirement.java` lines 3–26
credit Kohsuke Kawaguchi and codehaus.org independently of the project
license. H2's `CompressLZF.java` lines 1–47 retain the LZF attribution
and disclaimer. Its `JdbcConnectionPool.java` lines 1–19 document the
additional option specific to that class. Neither class changes the
license declaration for all of H2.

Several mapped modules reference other projects. The five files prefixed
with `rc-` or `emotion-` name the **containing** package version. The
links identify comparison sources for URL and IP patterns, textarea
measurement, a React ref selection expression and a JavaScript hash
implementation. The last two credits are precautionary. The hash notice
starts at the copyright line in the linked README (byte offset 472)
and runs through EOF. These upstream tags identify the texts used for
comparison. Do not add them to the installed package count. The email
example linked in NOTICE had no separate license text identified during
review. No license is inferred for that example.

The source map does not describe all JavaScript emitted before the first
mapped module. For the pinned console build, the generated module-loading
and interop helpers have separate credits in the browser license report.
The Vite file retains the core MIT section. The Rolldown entry combines
its license, Rollup and esbuild notices, and the es-module-shims credit
for the module preload helper. The latter preserves the full upstream
permission and disclaimer. The reference identifies the notice text and
does not imply the inclusion of an entire es-module-shims distribution.
This coverage is separate from the licenses of source-mapped modules.

Recheck the generated preamble on bundler upgrades, including the npm
integrity values, module sources, affected output and corresponding
license text. Rebuild with the pinned lockfile. Verify the report in
the final JAR independently of the npm dependency inventory.

## Exact-SHA release safety

Build the RC only after committing the final LICENSE and NOTICE. Changes to those files
alter the source tree and deployable archive bytes. Commit the final project
files before canonical freeze, rerun the exact-SHA candidate and download
its assets, then complete the archive integrity and third-party attribution
checks before public promotion. Retain source SHA, license hashes, inventory
and verification JSON as immutable release evidence.

The workflows retain candidate and audit artifacts in GitHub Actions using
`contents: read`. A release maintainer creates the final tag and GitHub Release
only after this gate and all other GA criteria pass.

## Fast developer regression

```sh
python3 -m unittest discover -s scripts/tests -p 'test_release_legal*.py' -v
```

The tests run within existing stdlib CI discovery. No extra Native Image
build, workflow or placeholder legal document is required.

## Bundled console JavaScript license texts

The Vite build emits `assets/third-party-licenses.json` from the dependencies
in its emitted JavaScript chunks. The existing console resource copy places
that report at `static/assets/third-party-licenses.json` in the shaded JVM
JAR; the JVM tarball carries that same JAR. Its independent license texts are
also available at `/console/assets/third-party-licenses.json`.

Vite reads only the first matching license file from each package. The build
hook also retains every distinct regular `LICENSE`, `LICENCE`, `COPYING`,
`NOTICE`, or `COPYRIGHT` file (including suffixes such as `.md` and `.txt`)
in each emitted dependency's package root. It resolves exact names and
versions through the npm lockfile, checks installed package identity, sorts
file names, and deduplicates identical texts. This preserves both author
statements when a package ships different `LICENSE` and `LICENSE.md` texts.
Similarly named source files such as `CopyrightCircle.js` are excluded.

Two exact npm versions omit a standalone license file. A build hook supplies
their original text only when Vite cannot read it, without replacing an
already present license or allowing an unreviewed version fallback:

- `@ant-design/icons-svg@4.6.0`: source
  [LICENSE](https://github.com/ant-design/ant-design-icons/blob/7f2516ac91226d2b41f93b35cb5197c8d94f7189/LICENSE),
  at the npm `gitHead`, retained verbatim in
  `LICENSES/third-party/ant-design-icons-svg-4.6.0-LICENSE.txt`.
- `is-mobile@5.0.0`: the complete
  [README License section](https://github.com/juliangruber/is-mobile/blob/2708dd8f07d91f354a46b8dff3053abb6b840067/README.md#license),
  at its npm `gitHead`, retained verbatim in
  `LICENSES/third-party/is-mobile-5.0.0-LICENSE.txt`. This is an excerpt of
  upstream README blob `74b3b263d598ae96df0bce9cbc477cdd99fb8acd`, not a
  claim that upstream ships a separate LICENSE file.

Tests pin both source texts by SHA-256. The build fails if any emitted
dependency still lacks its license text. The existing JVM PR packaging step
and exact JVM RC verifier both require one bounded report in the actual
JAR, complete entries, npm lockfile version/license agreement, the required
React/React DOM/Ant Design entries, and exact retained fallback text.
PR packaging also compares the embedded report byte-for-byte with the Vite
build output to detect resource-copy or shading loss.
Vite selects dependencies from emitted JS module owners; this does not
automatically audit legal files outside package roots, copied fonts/images,
or JNI terms.
Build-only dependencies are not presented as shipped browser libraries.
