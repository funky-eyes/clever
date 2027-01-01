# Clever binary distributions (JVM / GraalVM AOT)

## Properties configuration

Copy `conf/clever.properties.example` to `conf/clever.properties` for either JVM or AOT. `CLEVER_CONFIG_FILE` selects another file; a direct JAR or binary run also discovers `clever.properties` in its working directory. Environment variables override corresponding properties, followed by the distribution defaults. Keep configuration files containing secrets private. The existing `conf/clever.env` shell file remains supported.

Usage guides: [简体中文](../docs/guide/zh-CN/README.md) · [English](../docs/guide/en-US/README.md) · [日本語](../docs/guide/ja-JP/README.md) · [한국어](../docs/guide/ko-KR/README.md) · [繁體中文](../docs/guide/zh-TW/README.md).


The layout borrows Apache Seata 2.x distribution concepts: scripts, config,
runtime payload and versioned archive belong to one install directory.
Do not copy Seata's bundled NOTICE or third-party licenses verbatim.
One user-facing service and configuration contract supports two runtimes.

## 0.4.0 JVM installer

Starting with the candidate after RC1, Linux, macOS and Windows share one JVM installer. It includes `bin/clever`, `bin/clever.cmd` and `lib/clever-core.jar`. Published RC1 keeps its original filename, extraction directory and checksums. Supply GraalVM JDK 25.

Once 0.4.0 is published on [GitHub Releases](https://github.com/funky-eyes/clever/releases), download these four files from the same release into one directory. For a preview, use all four files from one verified 0.4.0 candidate.

- `clever-0.4.0-jvm.tar.gz`
- `clever-core-0.4.0.jar`
- `jvm-candidate.txt`
- `jvm-checksums.sha256`

On macOS use `shasum -a 256 -c jvm-checksums.sha256`. Windows users can follow the [PowerShell steps](#windows).

```sh
sha256sum -c jvm-checksums.sha256
cat jvm-candidate.txt
```

Check that all three digests pass and that `jvm-candidate.txt` identifies the expected version, commit and tree before extracting.

```sh
tar -xzf clever-0.4.0-jvm.tar.gz
cd clever-0.4.0-jvm
cmp lib/clever-core.jar ../clever-core-0.4.0.jar
```

Review the [0.4.0 release notes and upgrade guide](../docs/releases/0.4.0.md) before switching traffic.

### Configure and start Clever

Stay in the extracted `clever-0.4.0-jvm` directory. For a fresh deployment, create a private configuration from the bundled template.

```sh
(
  umask 077
  test ! -e conf/clever.properties && test ! -L conf/clever.properties &&
    cp conf/clever.properties.example conf/clever.properties &&
    chmod 600 conf/clever.properties
)
```

Edit `conf/clever.properties` and save it. Set `clever.auth.required=true`, a random `clever.jwt.secret`, `clever.bootstrap.admin.username=admin`, and a generated `clever.bootstrap.admin.password`. Set the database connection, a stable encryption key, and TLS for your deployment. The [release quick start](https://github.com/funky-eyes/clever/blob/main/README.md#configure-and-run-locally) provides a complete loopback H2 configuration for a first run.

Run this command from the same directory after saving the configuration.

```sh
./bin/clever run
```

Keep this terminal open. In another terminal, check the local H2 example and open the console when it is ready.

```sh
curl -fsS http://127.0.0.1:6011/health
```

Use the [local console](http://127.0.0.1:6011/console/) and sign in with the administrator credentials in `conf/clever.properties`. If you configured TLS or changed the address or port, use that endpoint for both the health check and console.

## Windows

Use a private directory on a local drive with write access restricted to the service account and administrators. Set `JAVA_HOME` to GraalVM JDK 25, or set `CLEVER_JAVA` to the full path to `java.exe`. Use Windows PowerShell 5.1 and the system `tar.exe`. Check the three digests and the exact candidate commit and tree before extracting.

```powershell
$ErrorActionPreference = 'Stop'
$files = @('clever-0.4.0-jvm.tar.gz', 'clever-core-0.4.0.jar', 'jvm-candidate.txt')
$lines = Get-Content .\jvm-checksums.sha256
if ($lines.Count -ne $files.Count) { throw 'Unexpected manifest' }
foreach ($file in $files) {
    $hash = (Get-FileHash -Algorithm SHA256 -LiteralPath $file).Hash.ToLowerInvariant()
    if ($lines -cnotcontains "$hash  $file") { throw "Checksum mismatch for $file" }
}
Get-Content .\jvm-candidate.txt
tar.exe -xzf .\clever-0.4.0-jvm.tar.gz
if ($LASTEXITCODE) { throw 'Extraction failed' }
Set-Location .\clever-0.4.0-jvm
if (Test-Path .\conf\clever.properties) { throw 'Configuration already exists' }
Copy-Item .\conf\clever.properties.example .\conf\clever.properties
```

Edit `conf\clever.properties` as described above. Use environment variables for JVM options and credentials. The launcher rejects a POSIX `conf\clever.env` on Windows. Keep the directory and files local, without junctions or symlinks. The command script calls the bundled PowerShell script under `RemoteSigned`. Follow your organization's signing policy for downloaded scripts.

```powershell
.\bin\clever.cmd run
# For background operation, use start instead of run.
.\bin\clever.cmd start
.\bin\clever.cmd status
Invoke-RestMethod http://127.0.0.1:6011/health
.\bin\clever.cmd restart
.\bin\clever.cmd stop
```

Use your configured HTTPS URL when TLS is enabled. Windows starts the background JVM in an independent hidden console. Application logs use `CLEVER_LOG_HOME`, which defaults to `$HOME\logs\clever`. For startup diagnostics before application logging begins, use `run`.

The Windows launcher checks the recorded creation time, launch identifier and installation path against the process before stopping it. Windows background stop terminates the verified process and can skip JVM shutdown hooks. Drain traffic and pending writes first. For interactive graceful shutdown use `run` and Ctrl+C.

The JVM archive checks for Linux and macOS QUIC libraries on x86-64 and ARM64 and Windows QUIC on x86-64. This inventory does not establish HTTP/3 availability on a given host. Windows ARM64 has no bundled QUIC library. The optional POSIX-only usage journal requires a compatible filesystem.

## Archive layout

    clever-0.4.0-jvm/
      bin/clever                    Linux and macOS launcher
      bin/clever.cmd, bin/clever.ps1 Windows launcher
      lib/clever-core.jar           shaded Java 25 JVM JAR
      libs/                         empty; operator-only external JDBC JARs
      conf/clever.env.example       operator template (no secrets)
      meta/runtime                  jvm
      meta/manifest.properties      exact source SHA/tree and payload digest
      data/ logs/ run/              writable directories

    clever-<version>-aot-linux-amd64/
      bin/clever                    same launcher
      bin/clever-server             GraalVM Native Image executable
      lib/                          empty, for symmetric layout
      libs/                         empty, unused by Native Image
      conf/clever.env.example
      meta/runtime                  aot
      meta/manifest.properties
      data/ logs/ run/

**PostgreSQL is the default distribution database and the only Native database.**
The installed profile defaults to `jdbc:postgresql://127.0.0.1:5432/clever`
with user `clever`. Copy `conf/clever.properties.example` to a private
`conf/clever.properties` (`chmod 600`) and set `clever.db.url`,
`clever.db.user`, `clever.db.password` and the deployment secrets. An explicit JDBC
URL with no dialect uses automatic detection. Direct source JAR launches
default to a local H2 database for development. The shaded JVM JAR bundles the
PostgreSQL JDBC driver.

**MySQL is optional on the JVM only, and Connector/J is not redistributed.** As with
Apache Seata's external JDBC driver convention, the JVM archive contains an
empty `libs/` directory. After extracting the archive, independently obtain
a compatible Connector/J 9.7.0 JAR under its own license and place it there:

```text
clever-0.4.0-jvm/
  bin/clever
  lib/clever-core.jar
  libs/mysql-connector-j-9.7.0.jar  # copied by the operator; NOT in the archive
```

In the private `conf/clever.properties` file, select MySQL and set the connection details.

```properties
clever.db.dialect=mysql
clever.db.url=jdbc:mysql://db.example:3306/clever?sslMode=REQUIRED
```

Set `clever.db.user` and `clever.db.password`, place Connector/J in `libs/`, then run `./bin/clever run`.

The launcher validates the real `libs/` directory (no symlinks or
group/world write access), and accepts only readable, nonempty, regular
`*.jar` entries at the top level. When at least one is present, it
starts Java with a classpath containing `lib/clever-core.jar` followed by
the verified `libs/*.jar` files (in deterministic filename order), so JDBC
can discover the driver through the standard JVM loading mechanism.
It never passes an unchecked wildcard to the JVM.
If `libs/` is empty, the default `java -jar` path is unchanged. No extra
driver-specific configuration or dynamic classloader framework is needed.
The older optional `CLEVER_MYSQL_DRIVER_JAR` environment override is kept
for direct-JAR CI and existing deployments, but is unnecessary when using
`libs/`; do not specify both.

Clever never fetches or ships Connector/J. Its package does not convey
Oracle's separate rights or override GPLv2/Universal FOSS Exception.
An operator controls what they install into `libs/`; do not make
this directory writable by untrusted users. Real MySQL CI still tests
login/MCP/HTTP3/failover with a separately resolved test driver. Native
Image/AOT does not include MySQL or H2 drivers and does not dynamically load
`libs/` JARs; use PostgreSQL with the Native package.

No Java runtime is bundled in JVM distributions. Supply a Java 25 runtime via
JAVA_HOME or CLEVER_JAVA. The common launcher now checks the **selected**
Java executable's `-version` output before starting a JVM service and refuses
JDK 17/21/26 (or malformed/unusable versions) instead of deferring a classfile
compatibility failure to the service. The AOT variant does not invoke Java or
enforce any Java-version gate. The AOT distribution does not require Java but must
match the operating system, CPU and system libraries of the host.
No Native binary is built by this distribution generator.

For Oracle GraalVM `25.4.4.1.1+1.1`, the JVM launcher excludes
`AESCrypt.makeSessionKey` from JIT compilation to avoid intermittent AES-256
key schedule errors. When running the JAR directly on this build, pass
`-XX:CompileCommand=exclude,com.sun.crypto.provider.AESCrypt::makeSessionKey`
before `-jar`. [Oracle GraalVM issue #14599](https://github.com/oracle/graal/issues/14599#issuecomment-6017678532)

**Offline guides for 0.4.0** include the [guide index](../docs/guide/README.md),
the five localized deployment guides and console walkthroughs, their English and
Chinese screenshots, and the [JVM upgrade notes](../docs/releases/0.4.0.md).
The packager verifies each listed file byte for byte and rejects missing files
or redirected paths. External links and additional repository references may
require network access.

## Operator commands

    ./bin/clever run              foreground (Docker, systemd, supervisor)
    ./bin/clever start            background, stderr in logs/clever.log
    ./bin/clever status
    ./bin/clever stop             TERM only; no unsafe SIGKILL
    ./bin/clever restart

### Runtime memory settings

The JVM launcher defaults to G1 and a 512k thread stack. It sizes both the
initial and maximum heap at 70% of the memory available to the JVM, accounting
for container memory limits that the JVM detects. Set `CLEVER_JVM_XMS` or
`CLEVER_JVM_XMX` to override the corresponding heap setting with a fixed size.
The JVM caps the automatically sized initial heap at the effective maximum.
Use `CLEVER_JVM_XSS` to set the thread stack and `CLEVER_JVM_GC` to select
`G1`, `Parallel`, `Serial`, or `ZGC`. Set these in the service environment or
private `conf/clever.env`.

The JVM launcher enables compact object headers (JEP 519) by default.
Set `CLEVER_JVM_COMPACT_OBJECT_HEADERS=false` to opt out; this setting is
JVM-only and does not change the AOT launcher. Use this dedicated setting
rather than conflicting JVM flags in option environment variables.

The AOT launcher uses GraalVM Native Image's default Serial GC, with a Clever
launcher default maximum heap cap of 75% of physical memory and a 512k thread
stack. Set
`CLEVER_AOT_MAX_HEAP_PERCENT` (1–100) to change the heap percentage. For a
fixed maximum, set `CLEVER_AOT_XMX`; that takes precedence over the percentage.
`CLEVER_AOT_XMS` optionally sets the initial heap, and
`CLEVER_AOT_STACK_SIZE` sets the per-thread stack size. The same environment
settings apply to foreground `run` and managed background `start`/`restart`.

```sh
# JVM example: smaller footprint
CLEVER_JVM_XMS=512m
CLEVER_JVM_XMX=2g
CLEVER_JVM_XSS=512k

# JVM example: select ZGC
CLEVER_JVM_GC=ZGC

# AOT example: cap max heap at 60% of physical memory
CLEVER_AOT_MAX_HEAP_PERCENT=60
```

Launcher-managed business and access logs default to `$HOME/logs/clever/clever.log` and
`${user.home}/logs/clever/access.log`, with rotated files in `history/`. Set
`CLEVER_LOG_HOME` in the service environment or `conf/clever.env` to choose a
writable directory for either runtime. The launcher checks that the log directory
and active files can be opened before starting. Direct IDE or JAR execution uses
console logging only. In background mode, the launcher's
`logs/clever.log` contains standard-error diagnostics and is not rotated.

The launcher changes to the extracted installation directory before starting.
PostgreSQL is its default production database; if an operator explicitly
selects development H2, relative H2 paths resolve into data/ regardless
of the launcher's invocation directory.
The managed start/stop commands fence Linux PID reuse using the process start
time AND the expected executable path. The Linux `/proc/<pid>/stat` parser
isolates the parenthesized process-name field before reading starttime, so a
process that renames itself to a name containing spaces or parentheses does
not become an orphaned false-negative for `status`/`stop`. `start`, `stop`
and `restart` share one lifecycle lock under `run/.clever.lock`: concurrent lifecycle
operations fail closed rather than terminating a process while it starts.
On macOS, `./bin/clever start`, `status`, `restart` and `stop` use BSD `ps`
to check the PID, start time and command of this installation. A unique JVM
launch identifier distinguishes successive starts. On either system, `stop`
sends SIGTERM and waits up to 30 seconds.
A leftover lock after a crash must be investigated before manual removal.
`status` checks the process identity but is not an HTTP health/readiness
probe. Run the service under an external supervisor for automatic recovery.
Do not move a running installation.
If the archive is unpacked by root but the service runs as a non-root user,
assign ownership of the installation or bind-mount the writable `data/`,
`logs/`, and `run/` paths to that user. The packaged directories default
to 0750; `root` ownership is not a deployment privilege grant.
Both foreground `run` and managed lifecycle commands reject symlinked
`data/`, `logs/`, and `run/` directories before starting the process;
configure real directories or trusted bind mounts instead.

Supply secrets through a secure service environment or a trusted locally
created conf/clever.env file (POSIX shell syntax, 0600, administrator owned).
The installer requires conf/ itself to be a real directory, not a symlink.
Any conf/clever.env symlink is rejected, **including dangling links** that
would otherwise look like a missing file. An absent optional env file remains
supported. These restrictions apply to JVM and AOT foreground/background
startup; no external config directory is silently trusted.
The latter is never included in a release tarball. Both variants take the same
CLEVER_* environment variables. The example file keeps authentication required and does not inject credentials.
For the **core-only distribution profile**, both `bin/clever` launchers
defaults outbound OAuth discovery/resource metadata, DCR, automatic
registration, and OIDC JIT provisioning to **false** unless explicitly set.
Direct source `java -jar` and bare Native executables retain their existing
Java defaults. Explicit operator
environment or owner-private `conf/clever.env` values (including `true`)
take precedence. Direct Proxy/MRTR/Tasks and MCP Apps already default off
in Java. The `.example` repeats those off-values for audit but is never
automatically loaded. Release owners must check the
**effective** process environment and explicitly approve/test any re-enabled
integration before exposing the listener. This is a conservative deployment
proposal, **not product/security GA approval**. Explicit TLS certificate/key
paths are needed for HTTPS and QUIC/HTTP/3. Prefer a production database for
clustered deployments.

**Listener exposure:** By default `CLEVER_HOST` is `127.0.0.1`, so an
unconfigured service listens only on the local machine. The packaged
`conf/clever.env.example` uses the same safe address. To accept requests from
another machine, a container bridge, or an external reverse proxy, **explicitly**
set `CLEVER_HOST` to the intended interface (for example `0.0.0.0`) and
restrict access with firewall/network rules and an authenticated TLS endpoint.
Setting the listener to all interfaces does **not** enable TLS automatically.
Keep `CLEVER_AUTH_REQUIRED=true` and configure the necessary signing and
bootstrap secrets. In container environments that require `0.0.0.0`, make
this an intentional deployment setting rather than an implicit default.

## Build an installation archive with Maven

From the repository root with GraalVM JDK 25, Git, and Python 3:

```sh
mvn -P release       # JVM
mvn -P release-aot   # AOT, on Linux x86-64 with a Native Image toolchain
```

Both profiles default to `clean package`. Add `-DskipTests` to skip test
execution. Both profiles include the console and write verified archives under
`core/target/distribution/`. The JVM profile includes the portable runtime libraries
on every build host and produces `clever-<version>-jvm-worktree.tar.gz`.
The AOT profile uses Native Image on Linux x86-64 and produces
`clever-<version>-aot-linux-amd64-worktree.tar.gz`.

Worktree archives use the Maven version, currently `0.4.0-SNAPSHOT` on `main`.
Their manifest records the base Git commit and tree together with the packaged
payload's checksum. Official release artifacts go through the exact-candidate
workflows below.

The standalone builder and verifier also accept `--snapshot` with
explicit `--sha` and `--tree` for a JVM `x.y.z-SNAPSHOT` archive.

## From immutable release-candidate binaries

The JVM manifest records `platform=portable`. For pre-verified native inputs the
packager accepts `linux-amd64`, `linux-arm64` or `darwin-arm64` and checks
the ELF or Mach-O target. For example, `clever-0.4.0-aot-linux-arm64.tar.gz`
and `clever-0.4.0-aot-darwin-arm64.tar.gz` each need their own matching binary.
Only Linux amd64 currently has a Native release workflow. Each other target
requires its own build and host acceptance before publication.

Set `VERSION` to the frozen version of the verified candidate. For this JVM release use `VERSION=0.4.0`.

    python3 distribution/package.py build --runtime jvm \
      --platform portable --version "$VERSION" --sha "$SHA" --tree "$TREE" \
      --payload "core/target/clever-core-$VERSION.jar" --out-dir dist-artifacts

    python3 distribution/package.py build --runtime aot \
      --platform linux-amd64 --version "$VERSION" --sha "$SHA" --tree "$TREE" \
      --payload core/target/clever --out-dir dist-artifacts

    python3 distribution/package.py verify --runtime jvm \
      --platform portable --version "$VERSION" --sha "$SHA" --tree "$TREE" \
      --payload "core/target/clever-core-$VERSION.jar" \
      --archive "dist-artifacts/clever-$VERSION-jvm.tar.gz"

    python3 distribution/package.py verify --runtime aot \
      --platform linux-amd64 --version "$VERSION" --sha "$SHA" --tree "$TREE" \
      --payload core/target/clever \
      --archive "dist-artifacts/clever-$VERSION-aot-linux-amd64.tar.gz"

Use a new empty out-dir per candidate; the builder refuses overwrite.
Builds are deterministic: gzip mtime, tar metadata, path order, permission
bits and root folder names are stable. Verification compares all archive bytes
to the matching immutable raw candidate without extracting any tar contents.

**Actual runtime acceptance:** the JVM exact-candidate workflow now extracts
the generated JVM distribution and performs the existing full
Logback/MySQL/QUIC JNI/HTTP/3/MCP protocol smoke through `bin/clever run`.
The persistence restart also relaunches that same installed JVM package,
checking that its shaded JAR exactly matches the previously verified bytes.
The Native exact-candidate workflow compiles the real binary once, builds
both packages, and executes the existing strict Native Image protocol smoke
through the unpacked AOT `bin/clever run`. Distribution smoke replaces
rather than duplicates the raw-payload protocol run. After each full
acceptance, the archives and released SHA-256 manifests are verified again.


**Standalone JVM JAR legal files:** The shaded JAR carries
project-owned `META-INF/clever/LICENSE` and `META-INF/clever/NOTICE`
plus `META-INF/clever/LICENSES/{Apache-2.0.txt,Anti-996-1.0.txt}`
byte-identical to the corresponding source files. Maven Shade also aggregates
conventional upstream `META-INF/NOTICE.TXT` inputs where present, but
that mechanism does **not** cover every third-party dependency notice.

**Conjunctive project license:** Clever-owned material is licensed under
`Apache-2.0 AND LicenseRef-Anti-996-1.0` — **both are mandatory, not alternatives**.
The root [LICENSE](../LICENSE) states the combined grant; the complete texts
are [Apache License 2.0](../LICENSES/Apache-2.0.txt) and
[Anti 996 License 1.0 (Draft)](../LICENSES/Anti-996-1.0.txt).
The [NOTICE](../NOTICE) and [licensing policy](../docs/LICENSE_POLICY.md)
state the same scope. Both JVM and AOT archives include all four legal files
byte-identically; `--release-grade` verifies their contents against checked-out
source. The standalone JVM JAR also embeds both full texts. Third-party
components retain their own licenses and attribution obligations: inspect
Maven/npm/native inventory and Shade collision evidence before publication.
Build a new exact-SHA candidate after any legal-file change and never repackage
historical Draft candidate bytes.

A successful JVM-only Release Candidate never authorizes AOT GA. AOT must
also pass a fresh exact-SHA Native Image build and real Logback, QUIC/JNI,
HTTP/3, MySQL and MCP runtime acceptance, with its own checksums.

Native Image is outside the 0.4.0 JVM release. Check CPU, glibc and shared library requirements against the exact binary during a separate Native Image qualification.
