#!/usr/bin/env bash
# Installs a built RunningCoach.app into /Applications (or ~/Applications when /Applications isn't writable),
# replacing any older copy. Quits a running RunningCoach first. Never uses sudo.
# Usage: scripts/install-macos.sh <path/to/RunningCoach.app>
set -euo pipefail

SRC="${1:?usage: install-macos.sh <path/to/RunningCoach.app>}"
NAME="$(basename "$SRC")"
[[ -d "$SRC" ]] || { echo "install-macos: $SRC not found; build it first." >&2; exit 1; }

if [[ -w /Applications ]]; then
    DEST_DIR=/Applications
else
    DEST_DIR="$HOME/Applications"
    mkdir -p "$DEST_DIR"
    echo "install-macos: /Applications is not writable; installing to $DEST_DIR."
fi
DEST="$DEST_DIR/$NAME"

if pgrep -f "$DEST/Contents/MacOS/" >/dev/null 2>&1; then
    echo "install-macos: quitting the running ${NAME%.app}..."
    osascript -e "quit app \"${NAME%.app}\"" >/dev/null 2>&1 || true
    for _ in $(seq 1 20); do
        pgrep -f "$DEST/Contents/MacOS/" >/dev/null 2>&1 || break
        sleep 0.5
    done
    if pgrep -f "$DEST/Contents/MacOS/" >/dev/null 2>&1; then
        echo "install-macos: ${NAME%.app} is still running; quit it and retry." >&2
        exit 1
    fi
fi

rm -rf "$DEST"
ditto "$SRC" "$DEST"
# Locally built and unsigned: make sure Gatekeeper doesn't treat it as a download.
xattr -dr com.apple.quarantine "$DEST" 2>/dev/null || true
echo "install-macos: installed $DEST"
