from pathlib import Path

path = Path("docs/NATIVE_IMAGE.md")
text = path.read_text()
old = "The JDBC observability layer uses JDK proxies around exactly `Connection`, `Statement`, `PreparedStatement`, and `CallableStatement`. These proxy interface lists are registered in the unified GraalVM `reachability-metadata.json`. Runtime resources include service descriptors, SQL resources, `logback.xml`, and packaged Console static assets. HTTP and HTTPS URL protocols are enabled for outbound MCP/OAuth/A2A/OTLP traffic."
new = "The JDBC observability layer uses JDK proxies around exactly `Connection`, `Statement`, `PreparedStatement`, and `CallableStatement`. These proxy interface lists are registered in the unified GraalVM `reachability-metadata.json`. Runtime resources include service descriptors, `logback.xml`, and packaged Console static assets. H2's JCA-backed secure-random provider constructor is registered conditionally when `org.h2.util.MathUtils` is reachable. HTTP and HTTPS URL protocols are enabled for outbound MCP/OAuth/A2A/OTLP traffic."
if old not in text:
    raise SystemExit("native metadata paragraph not found")
text = text.replace(old, new, 1)
anchor = "The script requires Maven 3.6+, GraalVM with `native-image`, and GraalVM JDK 23+. It runs metadata/inventory checks and builds the Maven `native` profile. Native Build Tools uses the GraalVM Reachability Metadata Repository and exact reachability mode.\n"
addition = """

### Netty class initialization on GraalVM 25

Clever initializes `io.netty` at runtime. Netty 4.2 creates `InternalLogger` singletons from static initializers; allowing those initializers to run while the image is built can capture the SLF4J/Logback backend in the image heap even though Logback is runtime-initialized. Keeping Netty runtime-initialized preserves the same logger binding and environment-sensitive runtime behavior as the JVM build.

Do not override `CleanerJava25` back to build-time merely because older Netty native-image metadata did so. Netty 4.2.17's Java 25 cleaner path relies on runtime probing, and upstream is tracking the build-time-initialization incompatibility in [netty/netty#17172](https://github.com/netty/netty/issues/17172). Any future narrowing of `--initialize-at-run-time=io.netty` must pass the complete exact-reachability Native Image build and startup smoke gate.
"""
if addition.strip() not in text:
    if anchor not in text:
        raise SystemExit("canonical build paragraph not found")
    text = text.replace(anchor, anchor + addition, 1)
path.write_text(text)
