# Native Image engineering contract

Clever treats GraalVM Native Image compatibility as a design constraint, not as a release-time metadata patch.

## Rules for production code

1. Prefer direct calls, explicit registries, generated code, and `ServiceLoader` over runtime classpath scanning.
2. Do not add unconstrained `Class.forName`, reflection over arbitrary application classes, runtime bytecode generation, or dynamic class loading in core request paths.
3. If JDK dynamic proxies are unavoidable, keep the interface set closed and register it in `META-INF/native-image/icu.funkye/clever/reachability-metadata.json` in the same change.
4. Runtime resources required by the executable must be explicitly reachable. Service descriptors, SQL resources, Logback configuration, and Console static assets are covered by the resource metadata.
5. Storage/provider SPI implementations remain discoverable through normal service descriptors; do not replace the SPI with class-name strings in configuration.
6. New authentication, serialization, plugin, or transport code must be reviewed for reflection, proxy, resource, JNI, serialization, and class-initialization requirements.
7. Dependency-specific reachability metadata belongs to the dependency/tooling layer. Clever-owned metadata stays limited to Clever-owned runtime behavior.
8. Native-only workarounds may not change protocol or security semantics relative to the JVM build.

`scripts/check-native-image-dynamic-features.py` compares runtime-dynamic call sites against the reviewed baseline in `scripts/native-image-dynamic-features.expected`. A new call site must be reviewed together with the required metadata or code redesign.

## Current explicit metadata

The JDBC observability layer uses JDK proxies around exactly `Connection`, `Statement`, `PreparedStatement`, and `CallableStatement`. These proxy interface lists are registered in the unified GraalVM `reachability-metadata.json`. Runtime resources include service descriptors, `logback.xml`, and packaged Console static assets. H2's JCA-backed secure-random provider constructor is registered conditionally when `org.h2.util.MathUtils` is reachable. HTTP and HTTPS URL protocols are enabled for outbound MCP/OAuth/A2A/OTLP traffic.

## Canonical build

Clever compiles Java sources exclusively for Java 25 (`--release 25`); JDK 21 bytecode/runtime compatibility is no longer a release objective. JVM tests, real-database acceptance, and strict Native Image builds all use GraalVM JDK 25. The release toolchain is the GraalVM 25.4 innovation line; exact patch/build identifiers are recorded as release provenance.

```bash
./scripts/build-native.sh
```

The script requires Maven 3.6+, GraalVM JDK 25 with `native-image`, and refuses other Java major versions. It runs metadata/inventory checks and builds the Maven `native` profile. Native Build Tools uses the GraalVM Reachability Metadata Repository and exact reachability mode. **Do not run this script during ordinary development.**

## Oracle GraalVM Skill and development preflight

Development agents should follow the [official Oracle GraalVM Skill](https://github.com/oracle/skills/blob/6c57a52588c2a68e261ff0542b8fde80fd2b9c42/graal/SKILL.md), selecting the linked Maven Native Build Tools, Reachability Metadata, or Troubleshooting guidance as needed. The skill is an external source; `AGENTS.md` pins its reviewed upstream revision.

The automatic **GraalVM 25 JVM and Native Static Checks** workflow runs on development PRs and `main`:

```sh
./scripts/check-native-image-metadata.sh
./scripts/check-native-image-dynamic-features.py
mvn -B -ntp test
```

These checks are inexpensive preflight evidence and do **not** create or execute a Native Image binary. **Storage Matrix** independently runs focused PostgreSQL/MySQL acceptance tests. Do not restore a Native compilation trigger to development PRs or `main` pushes.

The **Native Image (Manual Diagnostics)** workflow can be manually invoked for GA investigations and does not rerun the JVM full suite. The **Release Candidate** workflow performs the final complete JVM/real-database acceptance once, JVM artifact smoke, Native Image build and strict binary smoke against the canonical release candidate. Only the RC artifacts can be published as GA; manual diagnostic artifacts are not release artifacts.


### Netty class initialization on GraalVM 25

Clever initializes `io.netty` at runtime. Netty 4.2 creates `InternalLogger` singletons from static initializers; allowing those initializers to run while the image is built can capture the SLF4J/Logback backend in the image heap even though Logback is runtime-initialized. Keeping Netty runtime-initialized preserves the same logger binding and environment-sensitive runtime behavior as the JVM build.

Do not override `CleanerJava25` back to build-time merely because older Netty native-image metadata did so. Netty 4.2.17's Java 25 cleaner path relies on runtime probing, and upstream is tracking the build-time-initialization incompatibility in [netty/netty#17172](https://github.com/netty/netty/issues/17172). Any future narrowing of `--initialize-at-run-time=io.netty` must pass the complete exact-reachability Native Image build and startup smoke gate.

## Release gate and unresolved QUIC evidence

Recent Native evidence is **not GA green**. Under GraalVM 25.0 the strict smoke failed in Netty 4.2.18.Final QUIC JNI lookup (`java.net.Inet4Address.getByAddress(byte[])`); the workaround has not been proven by a complete passing smoke. Under GraalVM 25.4, workflow run `37736439726` passed the Java 25 full suite and Native compilation, but strict smoke failed at Logback `ch.qos.logback.core.encoder.Encoder#valueOf(String)` with a missing reflection registration. Both remain release-time investigation points; fixing the first observed failure does not prove the later HTTP/3 path. Do not disable HTTP/3 or suppress reflection/JNI failure checks to force a green result.

A release is not native-image ready until a clean environment runs the complete Maven/JUnit reactor and a GraalVM Native Image build, starts the produced executable under `-XX:MissingRegistrationReportingMode=Exit`, and exercises at least storage provider discovery + real MySQL, local/federated MCP list/call, OAuth, REST/OpenAPI Tool execution, HTTP/1.1 plus configured Netty native transports, TLS, OTLP HTTP and Console resource serving.

Tracing-agent output is discovery input, never an unreviewed blanket reflection configuration.
