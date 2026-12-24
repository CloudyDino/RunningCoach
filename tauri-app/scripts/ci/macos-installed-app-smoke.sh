#!/usr/bin/env bash
set -euo pipefail

app_path=${1:-target/debug/bundle/macos/RunningCoach.app}
scenario=${2:-fresh}

if [[ ! -d "$app_path" ]]; then
  echo "Installed app not found: $app_path" >&2
  exit 1
fi

case "$scenario" in
  fresh)
    ready_text="Connect intervals.icu"
    ready_control="Sign in with intervals.icu"
    ;;
  dashboard)
    ready_text="Running distance by week"
    ready_control=""
    ;;
  *)
    echo "Unknown installed-app scenario: $scenario" >&2
    exit 1
    ;;
esac

bundle_id=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$app_path/Contents/Info.plist")
executable=$(/usr/libexec/PlistBuddy -c 'Print :CFBundleExecutable' "$app_path/Contents/Info.plist")

quit_app() {
  osascript -e "tell application id \"$bundle_id\" to quit" >/dev/null 2>&1 || true
}
trap quit_app EXIT
quit_app
open "$app_path"

found=false
for _ in {1..30}; do
  if result=$(RC_PROCESS="$executable" RC_READY_TEXT="$ready_text" RC_READY_CONTROL="$ready_control" osascript <<'APPLESCRIPT' 2>/dev/null
set processName to system attribute "RC_PROCESS"
set readyText to system attribute "RC_READY_TEXT"
set readyControl to system attribute "RC_READY_CONTROL"
tell application "System Events"
  tell process processName
    if (count of windows) = 0 then return "not-ready"
    set descendants to (entire contents of window 1)
    set foundText to false
    set foundControl to (readyControl is "")
    repeat with itemRef in descendants
      try
        if name of itemRef is readyText then set foundText to true
        if name of itemRef is readyControl then
          if role of itemRef is "AXButton" then set foundControl to true
        end if
      end try
    end repeat
    if foundText and foundControl then return "found"
  end tell
end tell
return "not-ready"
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
  echo "Accessibility tree did not expose the $scenario ready state." >&2
  exit 1
fi

binary="$app_path/Contents/MacOS/$executable"
hooks=$(strings "$binary" | grep -Ei 'tauri-driver|webdriver|RC_TEST_PROFILE|RUNNINGCOACH_TEST' || true)
if [[ -n "$hooks" ]]; then
  echo "Installed app contains an automation or test-profile hook." >&2
  exit 1
fi

echo "Installed app exposed the $scenario ready state through macOS accessibility."
