from pathlib import Path

properties = Path("core/src/main/resources/META-INF/native-image/icu.funkye/clever/native-image.properties")
text = properties.read_text()
old = "Args = --enable-url-protocols=http,https\n"
new = (
    "Args = --enable-url-protocols=http,https \\\n"
    "       --initialize-at-run-time=io.netty.channel.nio.AbstractNioChannel\n"
)
if text != old:
    raise SystemExit(f"unexpected native-image.properties: {text!r}")
properties.write_text(new)

test = Path("core/src/test/java/icu/funkye/clever/nativeimage/NativeImageMetadataTest.java")
source = test.read_text()
anchor = '''    @Test
    void outboundUrlProtocolsAreEnabled() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--enable-url-protocols=http,https"));
    }
'''
replacement = anchor + '''
    @Test
    void nettyNioLoggerIsInitializedAtRuntime() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--initialize-at-run-time=io.netty.channel.nio.AbstractNioChannel"));
    }
'''
if source.count(anchor) != 1:
    raise SystemExit("NativeImageMetadataTest anchor mismatch")
test.write_text(source.replace(anchor, replacement))
