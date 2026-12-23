#!/usr/bin/env bash
set -euo pipefail

app_path=${1:-target/debug/bundle/macos/RunningCoach.app}

if [[ ! -d "$app_path" ]]; then
  echo "Installed app not found: $app_path" >&2
  exit 1
fi

quit_app() {
  osascript -e 'tell application id "com.cloudydino.runningcoach" to quit' >/dev/null 2>&1 || true
}
trap quit_app EXIT
quit_app
open "$app_path"

found=false
for _ in {1..30}; do
  if result=$(osascript <<'APPLESCRIPT' 2>/dev/null
tell application "System Events"
  tell process "runningcoach-desktop"
    if (count of windows) = 0 then return "not-ready"
    set descendants to (entire contents of window 1)
    repeat with itemRef in descendants
      try
        if name of itemRef is "Running distance by week" then return "found"
      end try
    end repeat
    return "not-ready"
  end tell
end tell
APPLESCRIPT
  ); then
    if [[ "$result" == "found" ]]; then
      found=true
      break
    fi
  fi
  sleep 1
done

if [[ "$found" != true ]]; then
  echo "Accessibility tree did not expose the Dashboard heading." >&2
  exit 1
fi

binary="$app_path/Contents/MacOS/runningcoach-desktop"
hooks=$(strings "$binary" | grep -Ei 'tauri-driver|webdriver|RC_TEST_PROFILE|RUNNINGCOACH_TEST' || true)
if [[ -n "$hooks" ]]; then
  echo "Installed app contains an automation or test-profile hook." >&2
  exit 1
fi

echo "Installed app exposed the Dashboard heading through macOS accessibility."
