import hashlib
import unittest
from pathlib import Path


class JacksonThreeLicenseRetentionTest(unittest.TestCase):
    def test_exact_upstream_licenses_are_included_in_release_contract(self):
        root = Path(__file__).resolve().parents[2]
        # Exact META-INF resources in the Jackson Core 3.3.0 Maven artifact.
        sources = {
            "FastDoubleParser-LICENSE": "59067508e44346bf93dc9c5e4d673a67ecd77988c2020bb5e0f8667eb199f396",
            "FastDoubleParser-ThirdParty-LICENSE": "dbc36f9422a40d58d1a214080583667cfd37d61c2fae1657d981edda2a60727f",
            "jsoniter-scala-LICENSE": "1d827e11e21a5f51f0b13ba37268515cbb312f2e39476744327a76726ca16084",
            "xjb-LICENSE": "5655de88c9d5a29e358f67884af12a1ffbd46449e53a331c449c55beaee29784",
        }
        pom = (root / "core/pom.xml").read_text()
        notice = (root / "NOTICE").read_text()
        package = (root / "distribution/package.py").read_text()
        verifier = (root / "scripts/verify_jvm_release_artifacts.py").read_text()
        for source, expected in sources.items():
            filename = "jackson-core-3.3.0-" + source + ".txt"
            relative = "LICENSES/third-party/" + filename
            with self.subTest(source=source):
                self.assertEqual(hashlib.sha256((root / relative).read_bytes()).hexdigest(), expected)
                self.assertIn(relative, notice)
                self.assertIn("<resource>META-INF/clever/" + relative + "</resource>", pom)
                self.assertIn("<file>${project.basedir}/../" + relative + "</file>", pom)
                self.assertIn(filename, package)
                self.assertIn(relative, verifier)


if __name__ == "__main__":
    unittest.main()
