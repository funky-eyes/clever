import json
from pathlib import Path

metadata_path = Path("core/src/main/resources/META-INF/native-image/icu.funkye/clever/reachability-metadata.json")
metadata = json.loads(metadata_path.read_text())
entry = {
    "condition": {"typeReached": "org.h2.util.MathUtils"},
    "type": "sun.security.provider.SecureRandom",
    "allPublicConstructors": True,
}
reflection = metadata.setdefault("reflection", [])
if not any(item.get("type") == entry["type"] for item in reflection if isinstance(item, dict)):
    reflection.append(entry)
metadata_path.write_text(json.dumps(metadata, indent=2) + "\n")

test_path = Path("core/src/test/java/icu/funkye/clever/nativeimage/NativeImageMetadataTest.java")
test = test_path.read_text()
needle = '''    @Test\n    void runtimeResourcesNeededByClosedWorldBuildAreRegistered() throws IOException {\n'''
addition = '''    @Test\n    void h2SecureRandomProviderConstructorIsRegisteredForNativeRuntime() throws IOException {\n        String metadata = resource("reachability-metadata.json");\n        assertTrue(metadata.contains("sun.security.provider.SecureRandom"));\n        assertTrue(metadata.contains("org.h2.util.MathUtils"));\n        assertTrue(metadata.contains("allPublicConstructors"));\n    }\n\n'''
if addition not in test:
    if needle not in test:
        raise SystemExit("NativeImageMetadataTest insertion point not found")
    test = test.replace(needle, addition + needle, 1)
test_path.write_text(test)
