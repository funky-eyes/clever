"""Offline checks for the generated reference and the source inputs accepted by its renderer."""

import importlib.util
import io
from pathlib import Path
import shutil
import tarfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parents[2]
REFERENCE = ROOT / "docs" / "llm-aisix-matrix"


def module(path):
    spec = importlib.util.spec_from_file_location("llm_aisix_" + path.stem, path)
    instance = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(instance)
    return instance


verify = module(REFERENCE / "verify.py")
inventory = module(ROOT / "scripts" / "llm_aisix_matrix" / "inventory.py")


class ReferenceTest(unittest.TestCase):
    def test_checked_in_reference(self):
        verify.check()
        aisix, clever, files, rows, _ = verify.facts()
        self.assertEqual((aisix, clever), (inventory.A_REV, inventory.C_REV))
        self.assertGreaterEqual(len(rows), 275)
        self.assertTrue(inventory.AISIX_FILES <= files[aisix].keys())
        self.assertIn("core/src/main/java/icu/funkye/clever/llm/OpenAiApi.java", files[clever])

    def test_broken_links_and_unreviewed_edits(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory) / "copy"
            shutil.copytree(REFERENCE, folder)
            home = folder / "README.md"
            original = home.read_text(encoding="utf-8")
            with patch.object(verify, "ROOT", folder):
                for target in (
                    "checks-1-baseline.md#e35",
                    "checks-6-routes.md#p01",
                    "checks-1-baseline.md#unknown",
                    verify.CLEVER + "/actions/runs/1",
                    verify.AISIX + "/blob/" + inventory.C_REV + "/README.md",
                ):
                    with self.subTest(target=target):
                        home.write_text(original + "\n[extra](" + target + ")\n", encoding="utf-8")
                        with self.assertRaises(ValueError):
                            verify.check(refresh=True)
                home.write_text(original + "\nUnsigned edit\n", encoding="utf-8")
                with self.assertRaisesRegex(ValueError, "file checksums"):
                    verify.check()

    def test_refresh_cannot_hide_removed_rows_or_relabel_a_check(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory) / "copy"
            shutil.copytree(REFERENCE, folder)
            with patch.object(verify, "ROOT", folder):
                for name in ("case-index.tsv", "aisix-tests.tsv", "matrix.tsv"):
                    with self.subTest(name=name):
                        table = folder / name
                        original = table.read_text(encoding="utf-8")
                        if name == "matrix.tsv":
                            modified = original.replace("\tDifference\t", "\tVerified\t", 1)
                        else:
                            modified = "".join(original.splitlines(keepends=True)[:-1])
                        table.write_text(modified, encoding="utf-8")
                        with self.assertRaises(ValueError):
                            verify.check(refresh=True)
                        table.write_text(original, encoding="utf-8")

    def test_refresh_rejects_conflicting_summary_details(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory) / "copy"
            shutil.copytree(REFERENCE, folder)
            table = folder / "matrix.tsv"
            lines = table.read_text(encoding="utf-8").splitlines()
            with patch.object(verify, "ROOT", folder):
                for position, replacement in (
                    (5, "443"), (6, "Unreviewed"), (7, "Wider claim"), (8, "999999"),
                ):
                    with self.subTest(position=position):
                        values = lines[1].split("\t")
                        self.assertNotEqual(values[position], replacement)
                        values[position] = replacement
                        modified = [lines[0], "\t".join(values), *lines[2:]]
                        table.write_text("\n".join(modified) + "\n", encoding="utf-8")
                        with self.assertRaises(ValueError):
                            verify.check(refresh=True)

    def test_refresh_rejects_inconsistent_reverse_indexes(self):
        # All substitutions use an existing issue, check or CI run. A link checker that
        # only looks for an allowed URL cannot detect a genuine link on the wrong row.
        with TemporaryDirectory() as directory:
            folder = Path(directory) / "copy"
            shutil.copytree(REFERENCE, folder)
            with patch.object(verify, "ROOT", folder):
                for name, field, replacement in (
                    ("matrix.tsv", 1, "Wrong area"),
                    ("clever-tests.tsv", 2, "P01"),
                    ("clever-evidence.tsv", 2, "P02"),
                    ("aisix-tests.tsv", 2, "P03"),
                    ("case-index.tsv", 4, "450"),
                    ("schema-fields.tsv", 7, "#449"),
                    ("ci.tsv", 1, None),
                    ("ci.tsv", 2, None),
                ):
                    with self.subTest(table=name, column=field):
                        table = folder / name
                        original = table.read_text(encoding="utf-8")
                        lines = original.splitlines()
                        first, second = (line.split("\t") for line in lines[1:3])
                        if replacement is None:
                            replacement = second[field]
                            second[field] = first[field]
                        self.assertNotEqual(first[field], replacement)
                        first[field] = replacement
                        lines[1:3] = ["\t".join(first), "\t".join(second)]
                        table.write_text("\n".join(lines) + "\n", encoding="utf-8")
                        with self.assertRaises(ValueError):
                            verify.check(refresh=True)
                        table.write_text(original, encoding="utf-8")

    def test_source_tree_shape_and_selected_blobs(self):
        blob = "f" * 40
        valid = ("100644 blob " + blob + "\ttext\nname\0").encode()
        extra = ("100644 blob " + blob + "\tother\0").encode()
        expected = {"text\nname": blob}
        verify.check_tree(valid, inventory.A_REV, expected, True)
        verify.check_tree(valid + extra, inventory.C_REV, expected, False)
        for broken in (
            b"", valid[:-1], valid + valid, valid + extra, b"bad" + valid, b"\0" + valid, extra,
            valid.replace(b"100644", b"bad"), valid.replace(b"ff", b"ZZ"),
            valid.replace(b"ff", b"00"), valid.replace(b"text", b"\xff"),
        ):
            with self.subTest(record=broken):
                with self.assertRaises(ValueError):
                    verify.check_tree(broken, inventory.A_REV, expected, True)

    def test_local_clone_check_disables_network_and_replacement_objects(self):
        blob = "f" * 40
        valid = ("100644 blob " + blob + "\tfile\0").encode()
        with patch.object(verify.subprocess, "check_output", return_value=valid) as command:
            verify.check_repository(ROOT, inventory.A_REV, {"file": blob}, True)
            self.assertEqual(command.call_args.args[0], ["git", "-C", str(ROOT), "ls-tree", "-rz", inventory.A_REV])
            env = command.call_args.kwargs["env"]
            self.assertEqual(env["GIT_NO_LAZY_FETCH"], "1")
            self.assertEqual(env["GIT_ALLOW_PROTOCOL"], "")
            self.assertEqual(env["GIT_NO_REPLACE_OBJECTS"], "1")

    def test_renderer_requires_consistent_paths(self):
        with TemporaryDirectory() as directory:
            folder = Path(directory)
            index = folder / (inventory.A_REV + ".ls-tree")
            entry = b"100644 blob " + b"a" * 40 + b"\tfile\0"
            index.write_bytes(entry)
            self.assertIn("file", inventory.tree(folder, inventory.A_REV))
            for broken in (entry[:-1], entry + entry, entry.replace(b"file", b"../file"),
                           entry.replace(b"file", b"/file"), entry.replace(b"file", b"a\\b")):
                with self.subTest(record=broken):
                    index.write_bytes(broken)
                    with self.assertRaises(ValueError):
                        inventory.tree(folder, inventory.A_REV)

    def test_renderer_checks_archive_completeness_duplicates_and_bytes(self):
        name = "selected-file"
        # Git object ID for the empty blob.
        manifest = {name: ("100644", "e69de29bb2d1d6434b8b29ae775ad8c2e48c5391")}
        with TemporaryDirectory() as directory, patch.object(inventory, "AISIX_FILES", {name}):
            archive = Path(directory) / "selection.tar.gz"
            for entries in ([], [(name, b"x")], [(name, b""), (name, b"")], [("other", b"")], [(name, b"")]):
                with tarfile.open(archive, "w:gz") as target:
                    for path, data in entries:
                        member = tarfile.TarInfo(path)
                        member.size = len(data)
                        target.addfile(member, io.BytesIO(data))
                with self.subTest(entries=entries):
                    if entries == [(name, b"")]:
                        self.assertEqual(inventory.reference(archive, manifest), {name: ""})
                    else:
                        with self.assertRaises(ValueError):
                            inventory.reference(archive, manifest)


if __name__ == "__main__":
    unittest.main()
