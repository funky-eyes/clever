"""Fail-closed Netty QUIC/JNI Maven-profile regression tests (stdlib only).

Mutation cases use the current core/pom.xml, not an independent fake profile,
so a POM restructure must be reviewed alongside the static gate.
"""

import contextlib
import copy
from io import StringIO
import importlib.util
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "check-native-transport-dependencies.py"
spec = importlib.util.spec_from_file_location("native_transport_policy", SCRIPT)
policy = importlib.util.module_from_spec(spec)
spec.loader.exec_module(policy)
NS = policy.NS


def element(parent, name):
    result = parent.find(NS + name)
    if result is None:
        raise AssertionError(f"missing test fixture element: {name}")
    return result


def profile(root, profile_id):
    profiles = element(root, "profiles")
    for item in profiles.findall(NS + "profile"):
        if policy.value(item, "id") == profile_id:
            return item
    raise AssertionError(f"missing test fixture profile: {profile_id}")


def native_dependency(root):
    dependencies = element(profile(root, "linux-native-transports"), "dependencies")
    for dep in dependencies.findall(NS + "dependency"):
        if (policy.value(dep, "artifactId") == "netty-codec-native-quic"
                and policy.value(dep, "classifier") == "linux-x86_64"):
            return dep
    raise AssertionError("missing test fixture QUIC JNI dependency")


class NativeTransportActivationTest(unittest.TestCase):
    def test_current_maven_profiles_activate_required_quic_jni(self):
        with contextlib.redirect_stdout(StringIO()) as output:
            policy.check()
        self.assertIn("QUIC runtime dependency activation: OK", output.getvalue())

    def test_release_requires_portable_jvm_transport_classifiers(self):
        for artifact, classifier in (
            ("netty-transport-native-io_uring", "linux-aarch_64"),
            ("netty-transport-native-epoll", "linux-aarch_64"),
            ("netty-codec-native-quic", "linux-aarch_64"),
            ("netty-codec-native-quic", "osx-x86_64"),
            ("netty-codec-native-quic", "osx-aarch_64"),
        ):
            def mutate(root):
                dependencies = element(profile(root, "release"), "dependencies")
                for dep in dependencies.findall(NS + "dependency"):
                    if (policy.value(dep, "artifactId") == artifact
                            and policy.value(dep, "classifier") == classifier):
                        dependencies.remove(dep)
                        return
                raise AssertionError(f"missing release fixture for {artifact}:{classifier}")

            with self.subTest(artifact=artifact, classifier=classifier):
                self.assert_mutation_fails(mutate, f"release: {artifact} classifiers=")

    def assert_mutation_fails(self, mutate, expected_message):
        root = ET.parse(policy.POM).getroot()
        mutate(root)
        with tempfile.TemporaryDirectory() as directory:
            pom_path = Path(directory) / "pom.xml"
            ET.ElementTree(root).write(pom_path, encoding="utf-8", xml_declaration=True)
            with self.assertRaisesRegex(SystemExit, expected_message):
                with contextlib.redirect_stdout(StringIO()):
                    policy.check(pom_path)

    def assert_root_mutation_fails(self, mutate, expected_message):
        root = ET.parse(policy.ROOT_POM).getroot()
        mutate(root)
        with tempfile.TemporaryDirectory() as directory:
            pom_path = Path(directory) / "pom.xml"
            ET.ElementTree(root).write(pom_path, encoding="utf-8", xml_declaration=True)
            with self.assertRaisesRegex(SystemExit, expected_message):
                with contextlib.redirect_stdout(StringIO()):
                    policy.check(root_pom_path=pom_path)

    def assert_bom_mutation_fails(self, mutate, expected_message):
        root = ET.parse(policy.BOM_POM).getroot()
        mutate(root)
        with tempfile.TemporaryDirectory() as directory:
            pom_path = Path(directory) / "pom.xml"
            ET.ElementTree(root).write(pom_path, encoding="utf-8", xml_declaration=True)
            with self.assertRaisesRegex(SystemExit, expected_message):
                with contextlib.redirect_stdout(StringIO()):
                    policy.check(bom_pom_path=pom_path)

    def test_netty_below_reviewed_release_baseline_is_rejected(self):
        self.assert_root_mutation_fails(
            lambda root: setattr(element(element(root, "properties"), "netty.version"),
                                 "text", "4.2.20.Final"),
            "Netty version must be 4.2.21.Final",
        )

    def test_netty_41_is_not_a_supported_dependency_line(self):
        self.assert_root_mutation_fails(
            lambda root: setattr(element(element(root, "properties"), "netty.version"),
                                 "text", "4.1.139.Final"),
            "Netty version must be 4.2.21.Final",
        )

    def test_bom_cannot_pin_http3_to_another_netty_version(self):
        def mutate(root):
            dependencies = element(element(root, "dependencyManagement"), "dependencies")
            for dep in dependencies.findall(NS + "dependency"):
                if policy.value(dep, "artifactId") == "netty-codec-http3":
                    element(dep, "version").text = "4.2.18.Final"
                    return
            raise AssertionError("HTTP/3 BOM fixture missing")
        self.assert_bom_mutation_fails(mutate, "Netty BOM netty-codec-http3 must use")

    def test_core_cannot_override_bom_managed_netty_version(self):
        def mutate(root):
            dependencies = element(root, "dependencies")
            for dep in dependencies.findall(NS + "dependency"):
                if policy.value(dep, "artifactId") == "netty-codec-http3":
                    ET.SubElement(dep, NS + "version").text = "4.2.18.Final"
                    return
            raise AssertionError("HTTP/3 core fixture missing")
        self.assert_mutation_fails(mutate, "must use the BOM-managed compile dependency")

    def test_quic_cannot_move_to_unreviewed_os_profile(self):
        def mutate(root):
            profiles = element(root, "profiles")
            alternate = copy.deepcopy(profile(root, "macos-quic"))
            element(alternate, "id").text = "windows-quic"
            element(element(alternate, "activation"), "os")[0].text = "Windows"
            profiles.append(alternate)
        self.assert_mutation_fails(mutate, "must use a reviewed OS profile")

    def test_http3_base_codec_cannot_disappear(self):
        def mutate(root):
            dependencies = element(root, "dependencies")
            for dep in list(dependencies.findall(NS + "dependency")):
                if policy.value(dep, "artifactId") == "netty-codec-http3":
                    dependencies.remove(dep)
                    return
            raise AssertionError("HTTP/3 core fixture missing")
        self.assert_mutation_fails(mutate, "missing Netty HTTP/3/QUIC base dependencies")

    def test_linux_profile_cannot_depend_on_extra_property(self):
        def mutate(root):
            activation = element(profile(root, "linux-native-transports"), "activation")
            prop = ET.SubElement(activation, NS + "property")
            ET.SubElement(prop, NS + "name").text = "enable.quic"
        self.assert_mutation_fails(mutate, "OS-only profile activation")

    def test_macos_profile_cannot_depend_on_jdk_version(self):
        def mutate(root):
            activation = element(profile(root, "macos-quic"), "activation")
            ET.SubElement(activation, NS + "jdk").text = "26"
        self.assert_mutation_fails(mutate, "OS-only profile activation")

    def test_linux_profile_cannot_depend_on_file_condition(self):
        def mutate(root):
            activation = element(profile(root, "linux-native-transports"), "activation")
            file_node = ET.SubElement(activation, NS + "file")
            ET.SubElement(file_node, NS + "exists").text = "/not/present"
        self.assert_mutation_fails(mutate, "OS-only profile activation")

    def test_os_arch_restriction_cannot_drop_other_linux_native_classifier(self):
        def mutate(root):
            activation = element(profile(root, "linux-native-transports"), "activation")
            ET.SubElement(element(activation, "os"), NS + "arch").text = "amd64"
        self.assert_mutation_fails(mutate, "expected only OS condition")

    def test_macos_family_cannot_be_narrowed_by_os_name(self):
        def mutate(root):
            activation = element(profile(root, "macos-quic"), "activation")
            ET.SubElement(element(activation, "os"), NS + "name").text = "Mac OS X"
        self.assert_mutation_fails(mutate, "expected only OS condition")

    def test_duplicate_profile_id_is_rejected(self):
        def mutate(root):
            element(root, "profiles").append(copy.deepcopy(profile(root, "linux-native-transports")))
        self.assert_mutation_fails(mutate, "duplicate Maven profile ID")

    def test_duplicate_classifier_is_rejected(self):
        def mutate(root):
            dependencies = element(profile(root, "linux-native-transports"), "dependencies")
            dependencies.append(copy.deepcopy(native_dependency(root)))
        self.assert_mutation_fails(mutate, "duplicate netty-codec-native-quic classifier")

    def test_optional_native_dependency_is_rejected(self):
        def mutate(root):
            ET.SubElement(native_dependency(root), NS + "optional").text = "true"
        self.assert_mutation_fails(mutate, "non-optional Netty runtime JAR")

    def test_wrong_native_dependency_type_is_rejected(self):
        def mutate(root):
            ET.SubElement(native_dependency(root), NS + "type").text = "pom"
        self.assert_mutation_fails(mutate, "non-optional Netty runtime JAR")

    def test_excluding_quic_transitive_dependencies_is_rejected(self):
        def mutate(root):
            ET.SubElement(native_dependency(root), NS + "exclusions")
        self.assert_mutation_fails(mutate, "non-optional Netty runtime JAR")


if __name__ == "__main__":
    unittest.main()
