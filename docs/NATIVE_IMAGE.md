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

These checks are inexpensive preflight evidence and do **not** create or execute a Native Image binary. **Storage Matrix** independently runs focused PostgreSQL/MySQL acceptance tests, then packages the actual GraalVM 25 JVM JAR without repeating the tests and runs it against a fresh MySQL database. The JVM runtime gate reuses the same strict smoke as Native via `CLEVER_SMOKE_RUNTIME=jvm`: Logback startup, QUIC JNI and real HTTP/3/TLS, JWT session login/revocation, Console, Local Tool, federated MCP and OpenAPI Tool execution. It uses fresh per-run credentials and a pinned `aioquic` client. The Native smoke remains the default launcher and keeps `-XX:MissingRegistrationReportingMode=Exit`; no Native Image is built by the daily gates. Do not restore a Native compilation trigger to development PRs or `main` pushes.

The packaged-JVM exact-candidate smoke keeps an EXIT cleanup trap armed through completion, propagates INT/TERM as failure, and terminates an unhealthy JVM immediately instead of idling through its full timeout. The strict runtime liveness check remains mandatory: only a normally running server terminated by the configured `timeout` window is accepted.

The **Native Image (Manual Diagnostics)** workflow can be manually invoked for GA investigations and does not rerun the JVM full suite. Its runtime credentials are generated per run, masked, and never committed as reusable smoke secrets. The **Release Candidate** workflow performs the final complete JVM/real-database acceptance once, then runs the packaged JVM artifact through the same strict `smoke-native.sh` runtime gate against a fresh MySQL database before paying for Native Image compilation. The exact Native binary is then exercised by that same gate against a separate fresh MySQL database. Only the RC artifacts can be published as GA; manual diagnostic artifacts are not release artifacts.


### Native QUIC artifact activation in Maven

Maven disables sibling `activeByDefault` profiles when another profile activates. The previous `quic-native` profile could therefore omit the native QUIC codec from Linux and `-Pnative` builds while `linux-native-transports` was active. QUIC JNI artifacts now join the explicitly OS-activated Linux profile (x86_64 and aarch64); `macos-quic` independently enables the macOS classifiers.

Daily CI checks `python3 scripts/check-native-transport-dependencies.py` to guard Maven profile activation, Netty version, artifact classifiers and runtime scope without building Native Image. Maven **ANDs** implicit profile conditions: adding a JDK/property/file prerequisite or narrowing OS architecture can silently disable JNI artifacts. The guard therefore requires OS-only activation on Linux/macOS, rejects duplicate profiles/classifiers and optional, non-JAR or exclusion-bearing native dependencies. The stdlib mutation tests deliberately inject these regressions into the current POM. This static guard does not replace the final QUIC TLS/HTTP/3 Native smoke. See https://maven.apache.org/guides/introduction/introduction-to-profiles.html.

### Netty 4.2 security baseline and dependency convergence

The minimum reviewed Netty line is **4.2.19.Final** (released 2026-10-06) because upstream patched security issues in HTTP/1.1, HTTP/2, HTTP/3, Handler, and native io_uring. All direct Netty modules and Linux/macOS QUIC native classifiers resolve from the single root `netty.version` property; the managed dependencies and source profiles must not pin conflicting versions. The stdlib transport preflight rejects older 4.2.x releases, 4.1.x, mixed BOM/core versions, and unreviewed QUIC-native profile activation. See the [Netty 4.2.19 release](https://github.com/netty/netty/releases/tag/netty-4.2.19.Final).

The exact RC records its Netty version in the checksummed `release-candidate.txt` and independently validates it against the checked-out candidate's Maven property. This is dependency provenance, **not proof** of the Native QUIC JNI handshake: only successful exact-candidate Native runtime smoke establishes GA readiness.

### Netty class initialization on GraalVM 25

Clever initializes `io.netty` at runtime. Netty 4.2 creates `InternalLogger` singletons from static initializers; allowing those initializers to run while the image is built can capture the SLF4J/Logback backend in the image heap even though Logback is runtime-initialized. Keeping Netty runtime-initialized preserves the same logger binding and environment-sensitive runtime behavior as the JVM build.

Do not override `CleanerJava25` back to build-time merely because older Netty native-image metadata did so. Netty 4.2.17's Java 25 cleaner path relies on runtime probing, and upstream is tracking the build-time-initialization incompatibility in [netty/netty#17172](https://github.com/netty/netty/issues/17172). Any future narrowing of `--initialize-at-run-time=io.netty` must pass the complete exact-reachability Native Image build and startup smoke gate.

### Logback strict-mode reflective miss

The GraalVM 25.4 diagnostic run `37736439726` successfully compiled the native binary, but startup stopped in Logback 1.5.18's `StringToObjectConverter.getValueOfMethod`. While parsing `logback.xml`, Logback probes `ch.qos.logback.core.encoder.Encoder#getMethod("valueOf", String.class)`. That method **does not exist** on `Encoder`: the normal JVM behavior is `NoSuchMethodException`, which Logback catches to continue configuring the encoder. Under exact reachability, an unregistered type lookup instead raised `MissingReflectionRegistrationError` before the application could start.

A dependency-scoped, conditional registration now lives at `META-INF/native-image/ch.qos.logback/logback-core/reachability-metadata.json`. It names only the `Encoder` type and activates when `StringToObjectConverter` is reached. Do **not** register a fictional `valueOf(String)` method, turn on `allPublicMethods`, or alter JVM/Native logging behavior. The static metadata script and JVM regression test enforce this exact narrow contract. Both exact-candidate packaged-JVM and Native smoke now additionally require a correctly formatted `Clever started` INFO record from the real Logback ConsoleAppender (with the expected TCP port and enabled bootstrap authentication). `scripts/verify_logback_startup.py` tolerates a short logging startup race but fails closed for NOP bindings, absent records, malformed output or the wrong listener. This is **runtime evidence only when the smoke actually runs**; the metadata correction is not itself a passing Native smoke. The precise release binary must still demonstrate startup and the full protocol gates.

### Exact-candidate HTTP/3 protocol smoke

Opening a UDP socket is not HTTP/3 evidence. Native release smoke first verifies that the TCP URL matches its configured loopback `CLEVER_PORT` and that the QUIC probe uses `127.0.0.1` at the exact configured `CLEVER_HTTP3_PORT` (default 8443); remote hosts, wrong ports and malformed ports fail before server startup. This prevents a healthy unrelated listener from being mistaken for the exact candidate. When `CLEVER_HTTP3_ENABLED=true`, the Native smoke refuses to run without `CLEVER_SMOKE_HTTP3_PORT`, a usable external HTTP/3 client, and the actual QUIC/HTTP/3 checks in `scripts/smoke_http3.py`. The client must negotiate QUIC TLS with HTTP/3 ALPN `h3`, reject both missing and invalid Bearer credentials with HTTP 401, then complete a health request and authenticated MCP `server/discover` plus `tools/list` over HTTP/3. Native TCP smoke requires a real HTTP 200 for /health, parses health JSON with a bounded duplicate-key-rejecting stdlib verifier (never grep substrings), and validates every MCP and management JSON response with the same strict verifier. Every loopback CURL probe bypasses ambient HTTP(S) proxies and enforces bounded connection/response times so a stalled listener cannot hang GA verification. It checks JSON-RPC ids and result types, exactly named local/federated fixtures, exact structured Tool source, real management create/import results, and OpenAPI `result._meta.outputSchemaValid=true`. A matching substring inside malformed or error JSON is never accepted as GA evidence. Native TCP smoke additionally rejects anonymous MCP and management requests, and the exact-candidate JVM packaged-JAR smoke verifies that anonymous management requests receive 401. Release Native smoke rejects `CLEVER_AUTH_REQUIRED=false` before starting the binary. Both release-only smoke paths now also exercise the *actual* interactive JWT session lifecycle: login with an ephemeral bootstrap admin password, validate the signed session and durable JTI catalog, authorize management access under database-backed RBAC, log out and prove that the revoked token receives HTTP 401. The JWT signing secret, bootstrap admin password, management Bearer bootstrap token, and QUIC token secret are independently generated for each Actions run and masked in the workflow logs. None is embedded in the committed workflow or release artifacts. Fresh credentials also make it harder for an unrelated or stale listener to impersonate the candidate during smoke. This is JVM/Native runtime evidence, not an offline metadata assertion. Once the Native smoke has registered its local Tool fixture through management APIs, the HTTP/3 client reconnects, verifies that Tool is listed and invokes `tools/call`, requiring the fixture's exact structured response; non-200 responses, incomplete JSON-RPC results, an unsupported protocol version, a missing client, handshake failures, and timeouts are release blockers. The current smoke certificate is generated locally and self-signed. The HTTP/3 probe explicitly trusts only the generated `CLEVER_TLS_CERT` with `--ca-cert` and always requires certificate-chain plus hostname verification for `localhost`; it never sets `ssl.CERT_NONE`. The TCP curl probe now also trusts the exact generated `CLEVER_TLS_CERT` via `--cacert`, while any `CLEVER_SMOKE_INSECURE_TLS=true` flag fails closed before startup. Both the HTTP/1.1/2 and HTTP/3 paths must validate peer identity, not just encryption.

Manual Native diagnostics and the exact RC gate install pinned `aioquic==1.3.0` in an isolated Python virtual environment **before** the expensive Native build. The exact RC runs the packaged GraalVM 25 JVM JAR through the same strict `smoke-native.sh` gate used by the Native binary, including Logback startup, session auth/revocation, real MySQL, QUIC TLS/HTTP/3, Local/Federated MCP and OpenAPI Tool execution. The JVM and Native candidates use separate fresh MySQL databases so a successful JVM migration cannot precondition the Native database. Only if the JVM path passes may RC build the Native executable. The normal GraalVM 25 JVM workflow runs stdlib HTTP/3 response and fail-closed shell contract tests without compiling Native Image or performing a QUIC handshake. The Storage Matrix job runs the same strict packaged-JVM smoke against real MySQL, still without any Native Image compilation. No native runtime result is claimed until the exact RC binary completes the shared gate itself.

## Release gate and unresolved QUIC evidence

Recent Native evidence is **not GA green**. Under GraalVM 25.0 the strict smoke failed in Netty 4.2.18.Final QUIC JNI lookup (`java.net.Inet4Address.getByAddress(byte[])`); the workaround has not been proven by a complete passing smoke. Under GraalVM 25.4, workflow run `37736439726` passed the Java 25 full suite and Native compilation, but strict smoke failed at Logback `ch.qos.logback.core.encoder.Encoder#valueOf(String)` with a missing reflection registration. Both remain release-time investigation points; fixing the first observed failure does not prove the later HTTP/3 path. Do not disable HTTP/3 or suppress reflection/JNI failure checks to force a green result.

A release is not native-image ready until a clean environment runs the complete Maven/JUnit reactor and a GraalVM Native Image build, starts the produced executable under `-XX:MissingRegistrationReportingMode=Exit`, and exercises at least storage provider discovery + real MySQL, local/federated MCP list/call, OAuth, REST/OpenAPI Tool execution, HTTP/1.1 plus configured Netty native transports, TLS, OTLP HTTP and Console resource serving.

Exact-candidate artifact verification also checks the packaged linux-amd64
ELF64 program headers. In addition to the ELF identity and bounds checks,
it requires at least one nonempty executable `PT_LOAD` segment, a file-backed
entry point inside an executable segment, and valid ELF segment alignment.
The shaded JAR must contain exactly one entry-point class file with a Java 25
bytecode header, not just a `Main-Class` manifest. These checks reject
structurally inconsistent artifacts even when checksums are regenerated.
Offline structural checks cannot prove the Native executable starts; only
the strict binary smoke provides that runtime evidence.

Tracing-agent output is discovery input, never an unreviewed blanket reflection configuration.
