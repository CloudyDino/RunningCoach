#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
oracle="${RC_ORACLE_REPO:-$root/..}"
source="$root/scripts/parity"
output="$root/crates/app/tests/fixtures/generator"
fixture="$output/generator-corpus.tsv"
tmp="$(mktemp)"
trap 'rm -f "$tmp"' EXIT

if [[ ! -x "$oracle/gradlew" ]]; then
  echo "Oracle Gradle wrapper not found: $oracle/gradlew" >&2
  exit 1
fi

mkdir -p "$output"
export RC_PARITY_EXPORTER_SOURCE="$source"
export RC_PARITY_OUTPUT_DIR="$output"

run_export() {
  "$oracle/gradlew" -p "$oracle" \
    -I "$source/add-parity-exporter.gradle" \
    -Pkotlin.compiler.execution.strategy=in-process \
    --rerun-tasks \
    test --tests 'com.runningcoach.ui.GeneratorFixtureExporter.exportGeneratorFixtures' \
    --console=plain
}

run_export
cp "$fixture" "$tmp"
run_export
cmp "$tmp" "$fixture"

result="$oracle/build/test-results/test/TEST-com.runningcoach.ui.GeneratorFixtureExporter.xml"
if [[ ! -f "$result" ]] ||
  ! grep -Eq 'tests="1"[^>]*failures="0"[^>]*errors="0"|tests="1"[^>]*errors="0"[^>]*failures="0"' "$result"; then
  echo "Expected exactly one passing GeneratorFixtureExporter test" >&2
  exit 1
fi

{
  git -C "$oracle" rev-parse HEAD:src
  echo "command=RC_ORACLE_REPO=/path/to/oracle scripts/parity/regenerate-generator-fixtures.sh"
} > "$output/.source-revision"
