"""Rebuild the source-linked LLM inventory from offline, pinned sources."""

import argparse
from pathlib import Path
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory

import inventory

ROOT = Path(__file__).resolve().parents[2]
DOCUMENTS = ROOT / "docs" / "llm-aisix-matrix"


def compare(rendered, expected):
    wanted = {path.name for path in rendered.iterdir()}
    current = {path.name for path in expected.iterdir() if path.is_file()}
    if current != wanted:
        raise ValueError("Changed set of files " + ", ".join(sorted(current ^ wanted)))
    for name in sorted(wanted):
        old = expected / name
        if old.is_symlink() or old.read_bytes() != (rendered / name).read_bytes():
            raise ValueError("Regenerated file differs from reviewed copy " + name)
    print(f"Reproduced all {len(wanted)} reviewed files byte-for-byte")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--trees", type=Path, required=True, help="Full Git tree listings for each revision")
    parser.add_argument("--aisix-archive", type=Path, required=True, help="Selected AISIX source archive")
    parser.add_argument("--clever", type=Path, required=True, help="Pinned Clever source directory")
    parser.add_argument("--output", type=Path, help="Write to a new directory instead of comparing")
    args = parser.parse_args()
    if args.output and (args.output.exists() or args.output.is_symlink()):
        parser.error("Output directory must be new")
    with TemporaryDirectory(prefix="llm-matrix-") as temp:
        reports = Path(temp) / "full"
        rendered = Path(temp) / "reference"
        reports.mkdir()
        rendered.mkdir()
        inventory.initialize(args.trees, args.aisix_archive, args.clever, reports)
        # Renderers share one source snapshot and cannot run before its verification.
        import generate
        import publish

        generate.main()
        publish.publish(rendered, DOCUMENTS / "verify.py")
        command = [sys.executable, "-I", "-B", str(rendered / "verify.py"), "--trees", str(args.trees)]
        subprocess.run([*command, "--refresh"], check=True)
        subprocess.run(command, check=True)
        if args.output:
            shutil.copytree(rendered, args.output)
            print("Wrote " + str(args.output))
        else:
            compare(rendered, DOCUMENTS)


if __name__ == "__main__":
    main()
