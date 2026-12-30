#!/usr/bin/env python3
"""
Apply translated_bundle.json exported from HeApkTranslator into an apktool-decoded directory.

Usage:
  python3 tools/apply_bundle.py translated_bundle.json path/to/decoded_apk
"""

import json
import re
import sys
from pathlib import Path


def escape_xml(value: str) -> str:
    value = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    return re.sub(r"(?<!\\)'", r"\\'", value)


def main() -> None:
    if len(sys.argv) != 3:
        print("Usage: python3 tools/apply_bundle.py <translated_bundle.json> <decoded_apk_dir>")
        sys.exit(1)

    bundle_path = Path(sys.argv[1])
    target_dir = Path(sys.argv[2])
    bundle = json.loads(bundle_path.read_text(encoding="utf-8"))

    by_entry: dict[str, dict[str, str]] = {}
    for item in bundle.get("items", []):
        translated = item.get("translated")
        if translated:
            by_entry.setdefault(item["entryName"], {})[item["key"]] = translated

    updated_files = 0
    updated_strings = 0

    for entry_name, replacements in by_entry.items():
        candidate = target_dir / entry_name
        if not candidate.exists():
            continue
        content = candidate.read_text(encoding="utf-8")

        def repl(match: re.Match[str]) -> str:
            nonlocal updated_strings
            open_tag, attrs, body, close_tag = match.groups()
            name_match = re.search(r'name\s*=\s*"([^"]+)"', attrs)
            if name_match and name_match.group(1) in replacements:
                updated_strings += 1
                return f"{open_tag}{escape_xml(replacements[name_match.group(1)])}{close_tag}"
            return match.group(0)

        new_content = re.sub(r"(<string\b([^>]*)>)([\s\S]*?)(</string>)", repl, content)
        if new_content != content:
            candidate.write_text(new_content, encoding="utf-8")
            updated_files += 1

    print(f"Updated {updated_strings} strings across {updated_files} files.")


if __name__ == "__main__":
    main()
