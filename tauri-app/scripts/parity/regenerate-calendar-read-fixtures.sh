#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
oracle="${RC_ORACLE_REPO:-$root/..}"
source="$root/scripts/parity"
output="$root/crates/app/tests/fixtures/calendar_read"

if [[ ! -x "$oracle/gradlew" ]]; then
  echo "Oracle Gradle wrapper not found: $oracle/gradlew" >&2
  exit 1
fi

mkdir -p "$output"
RC_PARITY_EXPORTER_SOURCE="$source" RC_PARITY_OUTPUT_DIR="$output" \
  "$oracle/gradlew" -p "$oracle" \
  -I "$source/add-parity-exporter.gradle" \
  -Pkotlin.compiler.execution.strategy=in-process \
  --rerun-tasks \
  test --tests 'com.runningcoach.domain.CalendarReadExporter.exportCalendarReadFixtures' \
  --console=plain

result="$oracle/build/test-results/test/TEST-com.runningcoach.domain.CalendarReadExporter.xml"
if [[ ! -f "$result" ]] ||
  ! grep -Eq 'tests="1"[^>]*failures="0"[^>]*errors="0"|tests="1"[^>]*errors="0"[^>]*failures="0"' "$result"; then
  echo "Expected exactly one passing CalendarReadExporter test" >&2
  exit 1
fi

git -C "$oracle" rev-parse HEAD > "$output/.source-revision"
cat >> "$output/.source-revision" <<'EOF'
command=RC_ORACLE_REPO=.. scripts/parity/regenerate-calendar-read-fixtures.sh
EOF
