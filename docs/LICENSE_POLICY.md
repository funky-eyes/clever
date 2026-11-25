# Clever licensing policy

**Current repository state:** private development repository, not a declared GA
release. This file defines the project-owned work's intended cumulative license
terms; it does **not** claim a publicly released GA package.

## License expression

`Apache-2.0 AND LicenseRef-Anti-996-1.0`

For project-owned Clever material, users must satisfy **both** sets of license
conditions; this is **not** `Apache-2.0 OR LicenseRef-Anti-996-1.0` or a menu
of alternative licenses. The root [LICENSE](../LICENSE) is the declaration.
Both full license texts are part of it:

- [Apache License 2.0](../LICENSES/Apache-2.0.txt) — complete standard text.
- [Anti 996 License Version 1.0 (Draft)](../LICENSES/Anti-996-1.0.txt) —
  official [996.ICU](https://github.com/996icu/996.ICU/blob/master/LICENSE)
  text with the Clever contributors copyright notice.

The non-standard SPDX `LicenseRef-Anti-996-1.0` denotes the second text; it
is **not** represented as an OSI-approved SPDX-listed license. The AND
expression is also stated in [NOTICE](../NOTICE) and project Maven metadata.
If any downstream license scanner cannot represent the AND expression,
the root declaration and both complete texts are authoritative.

## What Anti-996 means

The Anti-996 draft adds conditions related to compliance with applicable
employment and labor law and respect for employee/contractor rights. It does
**not** automatically block a company name, detect employment practices, or
guarantee that any specific 996 employer cannot use Clever. Application and
enforceability depend on actual conduct and governing law.

Because Anti-996 imposes user-conduct-related restrictions, a release under
this combined expression should **not** be advertised as OSI open source or as
an unqualified Apache-2.0-only project.

## Scope and existing permissions

- The AND declaration concerns only Clever material that its relevant
  copyright holders are authorized to license under these terms.
- Third-party dependencies, copied code and vendored assets keep their
  independent licenses, copyrights and attribution obligations. The AND
  declaration cannot override third-party rights or automatically relicense
  work whose copyright owner did not grant those rights.
- No public GA release is claimed. If an older version or other material was
  **actually supplied** with an Apache-2.0 grant to a recipient, that prior
  grant is not withdrawn by editing this repository. Being private and
  not yet GA does not by itself prove whether such grants were made.

Project maintainers should establish ownership/licensing authority for any
incorporated contribution. No ASF vote or invented external approval workflow
is needed to make an authorized project's licensing decision.

## Independent third-party notices

The root POM, embedded JAR resources, release archives and legal regression tests now bind to Netty `4.2.21.Final`. The exact upstream 4.2.21-tagged NOTICE, Quiche and BoringSSL files have the same Git blob IDs as their 4.2.19 predecessors: `21367472ae93ec2e7e2fc2998589023498b0ef18`, `c044775c1d9e6065434d079e852e1a4865dfdf0b` and `37a5b7439bf6d245179326da069fa561e20067ef`. Tests bind those original bytes and verify the embedded and packaged copies. This confirms these three files are unchanged upstream inputs; it does not establish which optional native components ship or complete the broader third-party license audit.

The PostgreSQL JDBC Driver 42.7.13 retains its own PostgreSQL License. Its
binary copyright/conditions/disclaimer are included as
`LICENSES/third-party/postgresql-42.7.13.txt` in both the shaded JVM JAR
and distribution archives. The independent MIT attribution conditions for
Checker Qual 3.55.1 and SLF4J API 2.0.17 are similarly preserved verbatim at
`LICENSES/third-party/checker-qual-3.55.1.txt` and
`LICENSES/third-party/slf4j-api-2.0.17.txt`, including the upstream copyright
notices. The independently versioned upstream attribution NOTICES for
gRPC Java 1.83.1 and Netty 4.2.21.Final are also retained verbatim in
`LICENSES/third-party/grpc-java-1.83.1-NOTICE.txt` and
`LICENSES/third-party/netty-4.2.21.Final-NOTICE.txt`, including the
upstream Netty native/third-party component inventory. Netty's QUIC
native components are statically linked against Quiche and BoringSSL;
the specific original binary-linked license and disclaimer files are
independently preserved as
`LICENSES/third-party/netty-4.2.21.Final-quiche-LICENSE.txt` and
`LICENSES/third-party/netty-4.2.21.Final-boringssl-LICENSE.txt`.
In particular Quiche's BSD-2-Clause license requires reproduction of
copyright, conditions and disclaimer with binary redistribution.
The original Apache License 2.0 grant for gRPC/Netty is distinct from Clever's
cumulative project-owned terms. These files are not part of Clever's
AND expression. Other transitive, native and frontend obligations remain
separate, including MySQL Connector/J GPLv2/Universal FOSS Exception
redistribution compatibility. For the JVM-first distribution, Connector/J
9.7.0 is explicitly **excluded from the Maven shaded JAR** and can instead be
installed by operators independently under the JVM distribution's
`libs/` directory, which is **empty in immutable release artifacts**.
The `bin/clever` launcher enumerates approved local JARs and builds
the runtime classpath automatically. The older `CLEVER_MYSQL_DRIVER_JAR`
option remains for legacy CI/deployments but is not required for normal
`libs/` installation. This avoids shipping Oracle's GPLv2 driver with Clever's cumulative
project-owned license; it does not confer any rights to use or redistribute
Connector/J. Integration CI uses the driver solely as an independently resolved
test dependency. Native Image excludes Connector/J and H2 and supports PostgreSQL
only; its other third-party dependencies still require independent review.

## Build and distribution invariants

The repository carries `LICENSE`, `NOTICE`, and both full texts in
`LICENSES/`. The shaded JVM JAR embeds all four under `META-INF/clever/`.
The JVM and AOT distribution archives carry the root files and both license
texts. The deterministic package verifier and release legal-byte verifier
reject missing, extra or altered required terms; they cannot certify
labor-law compliance, copyright ownership or enforceability.

Any change to these license documents changes the release candidate source
tree and requires newly built **exact-SHA** JVM/Native artifacts. Do not
reuse prior Draft assets as evidence for a new license.
