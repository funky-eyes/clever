from pathlib import Path

props = Path('core/src/main/resources/META-INF/native-image/icu.funkye/clever/native-image.properties')
text = props.read_text(encoding='utf-8')
old = '       --initialize-at-run-time=io.netty\n'
new = ('       --initialize-at-run-time=io.netty \\\n'
       '       --initialize-at-run-time=io.grpc.netty.shaded.io.netty\n')
if old not in text:
    raise SystemExit('native-image runtime initialization anchor not found')
props.write_text(text.replace(old, new, 1), encoding='utf-8')

test = Path('core/src/test/java/icu/funkye/clever/nativeimage/NativeImageMetadataTest.java')
text = test.read_text(encoding='utf-8')
old = '''    void nettyIsInitializedAtRuntime() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--initialize-at-run-time=io.netty"));
    }
'''
new = '''    void nettyIsInitializedAtRuntime() throws IOException {
        String properties = resource("native-image.properties");
        assertTrue(properties.contains("--initialize-at-run-time=io.netty"));
        assertTrue(properties.contains("--initialize-at-run-time=io.grpc.netty.shaded.io.netty"));
    }
'''
if old not in text:
    raise SystemExit('NativeImageMetadataTest anchor not found')
test.write_text(text.replace(old, new, 1), encoding='utf-8')
