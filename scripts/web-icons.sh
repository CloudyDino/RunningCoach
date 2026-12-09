#!/usr/bin/env bash
# Renders the web app's install icons (manifest.webmanifest, apple-touch-icon) from the icon masters in icons/:
# icon.svg for the "any" icons, and icon-maskable.svg (full bleed, the mark inside the central 80% safe zone) for the
# maskable icon and Apple's touch icon, which iOS rounds itself. Needs rsvg-convert (librsvg). Run from the repository root.
set -euo pipefail
out=src/wasmJsMain/resources/icons
mkdir -p "$out"
for size in 192 512; do
    rsvg-convert -w "$size" -h "$size" icons/icon.svg -o "$out/icon-$size.png"
done
rsvg-convert -w 512 -h 512 icons/icon-maskable.svg -o "$out/icon-maskable-512.png"
rsvg-convert -w 180 -h 180 icons/icon-maskable.svg -o "$out/apple-touch-icon.png"
