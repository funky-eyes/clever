#!/usr/bin/env python3
"""Extract only same-origin Vite console assets from a packaged HTML document."""

from __future__ import annotations

import argparse
from html.parser import HTMLParser
from pathlib import Path
import re
import sys

ALLOWED_ASSET = re.compile(r"/console/assets/[a-zA-Z0-9_-]+\.(?:js|css)")


class AssetError(ValueError):
    """Console HTML does not identify unambiguous packaged assets."""


class Assets(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.urls: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        if tag not in ("script", "link"):
            return
        # HTMLParser preserves duplicate attributes, whereas browsers take the
        # first value; dict(attrs) alone would validate a different asset URL.
        names = [name for name, _ in attrs]
        if len(names) != len(set(names)):
            raise AssetError(f"ambiguous duplicate {tag} attribute")
        values = dict(attrs)
        if tag == "script" and values.get("src") is not None:
            self.urls.append(values["src"] or "")
        elif tag == "link" and ({"stylesheet", "modulepreload"} &
                                set((values.get("rel") or "").split())):
            self.urls.append(values.get("href") or "")


def extract_assets(html: bytes) -> list[str]:
    if len(html) > 1024 * 1024:
        raise AssetError("console HTML exceeds 1 MiB")
    try:
        source = html.decode("utf-8", errors="strict")
    except UnicodeError as exc:
        raise AssetError("console HTML is not UTF-8") from exc
    parser = Assets()
    parser.feed(source)
    parser.close()
    if not parser.urls:
        raise AssetError("console HTML has no built script or stylesheet")
    paths = set()
    for url in parser.urls:
        if ALLOWED_ASSET.fullmatch(url) is None or url in paths:
            raise AssetError(f"unsafe, non-console or duplicate asset reference: {url}")
        paths.add(url)
    if not any(path.endswith(".js") for path in paths):
        raise AssetError("console HTML has no module JavaScript bundle")
    if not any(path.endswith(".css") for path in paths):
        raise AssetError("console HTML has no stylesheet bundle")
    return parser.urls


def main() -> int:
    args = argparse.ArgumentParser(description="Validate bundled Vite console asset paths")
    args.add_argument("--html", type=Path, required=True)
    opts = args.parse_args()
    try:
        for path in extract_assets(opts.html.read_bytes()):
            print(path)
    except (AssetError, OSError) as exc:
        print(f"Console asset contract FAILED: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
