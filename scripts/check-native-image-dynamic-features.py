#!/usr/bin/env python3
from pathlib import Path
import re, sys
ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "core" / "src" / "main" / "java"
BASELINE = ROOT / "scripts" / "native-image-dynamic-features.expected"
PATTERNS = [
    ("jdk-proxy", re.compile(r"\bProxy\.newProxyInstance\s*\(")),
    ("class-for-name", re.compile(r"\bClass\.forName\s*\(")),
    ("service-loader", re.compile(r"\bServiceLoader\.load\s*\(")),
    ("url-class-loader", re.compile(r"\bURLClassLoader\b")),
    ("reflective-lookup", re.compile(r"\bget(?:Declared)?(?:Method|Methods|Field|Fields|Constructor|Constructors)\s*\(")),
    ("reflective-invoke", re.compile(r"\b(?:Method\.invoke|Constructor\.newInstance)\s*\(")),
    ("bytecode-generation", re.compile(r"\b(?:ByteBuddy|CGLIB|Javassist|ASM)\b")),
]
def normalized(line: str) -> str:
    return " ".join(line.strip().split())
found=[]
for path in sorted(SOURCE.rglob("*.java")):
    rel=path.relative_to(ROOT).as_posix()
    for raw in path.read_text(errors="replace").splitlines():
        code=normalized(raw)
        if not code or code.startswith("//") or code.startswith("*"):
            continue
        for category,pattern in PATTERNS:
            if pattern.search(code):
                found.append(f"{category}|{rel}|{code}")
actual=sorted(set(found))
if not BASELINE.exists():
    raise SystemExit(f"missing native dynamic-feature baseline: {BASELINE}")
expected=sorted(x.strip() for x in BASELINE.read_text().splitlines() if x.strip() and not x.startswith("#"))
if actual != expected:
    missing=sorted(set(expected)-set(actual))
    added=sorted(set(actual)-set(expected))
    if missing:
        print("removed/changed dynamic features:", *missing, sep="\n  ", file=sys.stderr)
    if added:
        print("new/changed dynamic features requiring native review:", *added, sep="\n  ", file=sys.stderr)
    raise SystemExit(1)
print(f"native-image dynamic-feature inventory: OK ({len(actual)} entries)")
