#!/usr/bin/env python3
"""Subsets the bundled fonts to the characters RunningCoach draws, for a smaller web download.

The fonts in src/commonMain/composeResources/font/ are shared by the desktop and the web app. This keeps, from each
original (read from the repository by its git blob id, so a re-run starts from the full font, never from a subset):

  U+0000-024F  Basic Latin, Latin-1 Supplement, Latin Extended-A and -B (accented names)
  U+02B0-02FF  spacing modifier letters, U+0300-036F combining marks (names typed decomposed, Greek and Vietnamese
               accents)
  U+0370-03FF  Greek and Coptic, U+0400-052F Cyrillic and Cyrillic Supplement (athlete, plan and workout names)
  U+1E00-1EFF  Latin Extended Additional (Vietnamese, Welsh and other precomposed accented letters)
  U+2000-206F  General Punctuation (dashes, quotes, ellipsis, spaces)
  U+20A0-20CF  currency symbols, U+2100-214F letterlike symbols
  U+2190-21FF  arrows, U+2200-22FF mathematical operators, U+2300-23FF miscellaneous technical
  U+25A0-25FF  geometric shapes, U+2600-27BF miscellaneous symbols and dingbats
  U+FB00-FB06  Latin ligatures, U+FFFD the replacement character
  and every non-ASCII character in the app's own (non-test) Kotlin sources and text resources.

Every OpenType layout feature, the kern table, hinting and every name record are kept, so text renders exactly as with
the full fonts. A range a font has no glyphs for costs nothing. The fonts' licences stay in composeResources/files/font.

Run from the repository root with fontTools installed (pip install fonttools): python3 scripts/subset-fonts.py
"""

import io
import pathlib
import re
import subprocess
import sys

from fontTools import subset
from fontTools.ttLib import TTFont

FONT_DIR = pathlib.Path("src/commonMain/composeResources/font")

# The full fonts' git blob ids, as first bundled (Roboto 2.001047, JetBrains Mono 2.305).
ORIGINALS = {
    "roboto_light.ttf": "e19094a8845f3d8db5deb9890059e51f4d21b37b",
    "roboto_regular.ttf": "ddee473e02035bfce6244746d5d2a281616f7ff8",
    "roboto_medium.ttf": "6a9513371a957b50eae98c8725e89ddc4668ab52",
    "roboto_bold.ttf": "8869666f245c6f474b98024327df7082e4c868b8",
    "jetbrainsmono_regular.ttf": "711830ede02a366f8b99f88e52f3148405e67eaf",
    "jetbrainsmono_medium.ttf": "dc2e5d08677d603b6755dc6c34fc8ad9aa6fc8a5",
}

RANGES = [
    (0x0000, 0x024F),
    (0x02B0, 0x036F),
    (0x0370, 0x03FF),
    (0x0400, 0x052F),
    (0x1E00, 0x1EFF),
    (0x2000, 0x206F),
    (0x20A0, 0x20CF),
    (0x2100, 0x214F),
    (0x2190, 0x23FF),
    (0x25A0, 0x25FF),
    (0x2600, 0x27BF),
    (0xFB00, 0xFB06),
    (0xFFFD, 0xFFFD),
]

# Source sets whose text the app draws; test sources hold deliberately odd strings (lone surrogates, emoji) it never does.
SOURCE_ROOTS = ["src/commonMain", "src/main", "src/wasmJsMain", "src/wasmJsPreview"]
TEXT_EXTENSIONS = {".kt", ".xml", ".json", ".properties", ".html", ".svg"}


def source_codepoints() -> set[int]:
    """Every non-ASCII character in the app's sources and text resources, \\uXXXX escapes included."""
    found = set()
    for root in SOURCE_ROOTS:
        for path in pathlib.Path(root).rglob("*"):
            if path.suffix not in TEXT_EXTENSIONS or not path.is_file():
                continue
            text = re.sub(r"\\u([0-9a-fA-F]{4})", lambda m: chr(int(m.group(1), 16)), path.read_text("utf-8"))
            found.update(ord(c) for c in text if ord(c) > 127 and not 0xD800 <= ord(c) <= 0xDFFF)
    return found


def original(name: str) -> bytes:
    return subprocess.run(["git", "cat-file", "blob", ORIGINALS[name]], check=True, capture_output=True).stdout


def main() -> int:
    unicodes = sorted({cp for first, last in RANGES for cp in range(first, last + 1)} | source_codepoints())
    options = subset.Options()
    options.layout_features = ["*"]
    options.name_IDs = ["*"]
    options.name_languages = ["*"]
    options.name_legacy = True
    options.legacy_kern = True
    options.notdef_glyph = True
    options.notdef_outline = True
    options.recommended_glyphs = True
    options.glyph_names = True
    options.symbol_cmap = True
    options.legacy_cmap = True
    options.prune_unicode_ranges = False
    options.drop_tables = []
    options.hinting = True
    before = after = 0
    for name in ORIGINALS:
        data = original(name)
        font = TTFont(io.BytesIO(data))
        subsetter = subset.Subsetter(options)
        subsetter.populate(unicodes=unicodes)
        subsetter.subset(font)
        out = FONT_DIR / name
        font.save(out)
        before += len(data)
        after += out.stat().st_size
        print(f"{name}: {len(data):,} -> {out.stat().st_size:,} bytes")
    print(f"total: {before:,} -> {after:,} bytes")
    return 0


if __name__ == "__main__":
    sys.exit(main())
