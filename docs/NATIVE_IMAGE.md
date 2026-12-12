# GraalVM Native Image engineering contract

**This is an engineering and release contract, not evidence of Native GA.** Source compatibility is Java **25** with GraalVM 25.4 CI. Follow [CURRENT_STATE.md](CURRENT_STATE.md) for the explicitly reviewed source and [Native GA](release-candidate.md) for exact-candidate promotion.

## Code and dependency rules

1. Prefer direct calls, explicit registries, generated code and Java `ServiceLoader` over unrestricted runtime reflection/scanning. Review all new reflection, dynamic proxies, resources, serialization, JNI, dynamic loading and class initialization.
2. Keep JVM/Native transport, authentication and security behavior identical, and preserve PostgreSQL storage behavior across both. Native supports PostgreSQL only; MySQL and H2 remain JVM-only. **Do not disable HTTP/3 or relax runtime checks to turn the Native gate green.**
3. Review `core/src/main/resources/META-INF/native-image/icu.funkye/clever/reachability-metadata.json` and JNI resources for Clever-owned dynamic behavior. Keep third-party fixes in narrowly scoped dependency metadata; tracing-agent output is discovery input, not blanket registration.
4. Every new runtime-dynamic call site must be reviewed against `scripts/native-image-dynamic-features.expected` and the inventory script. Runtime resource metadata covers service descriptors, SQL, Logback and bundled Console assets.
5. Netty **4.2.22.Final** is the reviewed minimum in this release line. All Netty dependencies and platform-native QUIC classifiers must resolve consistently through the root `netty.version`. Maven profile activation must not silently omit the Linux/macOS QUIC artifacts.
6. Netty initializes at runtime on GraalVM 25. Do not narrow `--initialize-at-run-time=io.netty` without strict Native build and startup evidence. A narrowly scoped conditional Logback metadata entry covers the `Encoder#valueOf(String)` reflection probe (an expected missing method, **not** a method to invent).
7. `OAuthCacheMaintenance` initializes at runtime so its daemon cleanup scheduler is created by the running application, not during image construction.

## Routine developer checks (no native binary)

```bash
./scripts/check-native-image-metadata.sh
./scripts/check-native-image-dynamic-features.py
python3 scripts/check-native-transport-dependencies.py
mvn -B -ntp test
```

These run in [GraalVM JVM/static workflow](../.github/workflows/graalvm-jvm.yml). [Storage Matrix](../.github/workflows/storage-matrix.yml) separately validates real MySQL/PostgreSQL and the packaged JVM runtime, including TLS and QUIC/HTTP/3 smoke. **Neither compiles or executes a Native binary.** The independent [Manual Native Diagnostics](../.github/workflows/native-image.yml) is opt-in, not a routine PR gate.

## Native build / exact release candidate

```bash
./scripts/build-native.sh
```

Requires GraalVM JDK 25 with `native-image` and Maven. This is for targeted diagnosis and release preparation, not every development iteration. The [exact-candidate Native workflow](../.github/workflows/release-candidate.yml) must:

- Verify frozen POM versions, source/tree/SHA, dependency policy, provenance and checksums.
- Run real MySQL/JVM acceptance, exercise the **packaged JAR** with `scripts/smoke-native.sh` in JVM mode, then compile Native once from the exact candidate.
- Start the **produced executable** under `-XX:MissingRegistrationReportingMode=Exit` with a fresh PostgreSQL database and ephemeral JWT/bootstrap/QUIC credentials; validate actual formatted Logback startup.
- Test TLS peer/hostname verification, QUIC handshake with ALPN `h3`, anonymous/invalid Bearer **401**, authenticated health/MCP discovery/list/call, real local/federated/OpenAPI tools, session login/JTI/logout/revocation and Console assets.
- Use pinned `aioquic==1.3.0` as the independent HTTP/3 client. A UDP bind, a static metadata pass or a packaged-JVM handshake is **not** sufficient Native runtime proof.
- Independently verify shaded-JAR Java 25 entry point, expected Linux-amd64 ELF executable and artifact provenance; publish **identical validated bytes**, with no rebuild after acceptance.

For the version/tag/branch and promotion sequence, use the [Native RC runbook](release-candidate.md) rather than duplicating it here.

## Historical blockers and verification boundary

Earlier strict Native runs exposed Netty QUIC JNI lookup and Logback exact-reachability faults; source/metadata fixes targeted these failures. Their historical run details are in Git history of this document at the [pre-cleanup commit](https://github.com/funky-eyes/clever/blob/c0760b5c05993bbd44355d15ff6cfac60a746b94/docs/NATIVE_IMAGE.md). **No later GA success is inferred.** Check the actual current exact-SHA workflow run before changing [CURRENT_STATE.md](CURRENT_STATE.md).

Relevant scripts: `scripts/smoke-native.sh`, `scripts/smoke_http3.py`, `scripts/verify_logback_startup.py`, `scripts/verify_release_artifacts.py`. Their negative/positive acceptance assertions are security gates, not documentation examples to soften.
