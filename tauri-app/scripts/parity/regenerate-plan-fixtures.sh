#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
if [[ -n "${RC_ORACLE_REPO:-}" ]]; then
  oracle="$RC_ORACLE_REPO"
elif [[ -x "$root/../gradlew" ]]; then
  oracle="$root/.."
else
  oracle="$root/../app"
fi
source="$root/scripts/parity"
output="$root/crates/domain/tests/fixtures/parity"

if [[ ! -x "$oracle/gradlew" ]]; then
  echo "Oracle Gradle wrapper not found: $oracle/gradlew" >&2
  exit 1
fi

mkdir -p "$output"
oracle_revision="$(
  git -C "$oracle" log -1 --format=%H -- \
    src \
    docs \
    build.gradle.kts \
    gradle/libs.versions.toml
)"
if [[ -z "$oracle_revision" ]]; then
  oracle_revision="$(git -C "$oracle" rev-parse HEAD)"
fi
printf '%s\n' "$oracle_revision" > "$output/.source-revision"
RC_PARITY_EXPORTER_SOURCE="$source" RC_PARITY_OUTPUT_DIR="$output" \
  "$oracle/gradlew" -p "$oracle" \
  -I "$source/add-parity-exporter.gradle" \
  test --tests 'com.runningcoach.domain.ParityFixtureExporter.exportParityFixtures' \
  --console=plain

cat >> "$output/.source-revision" <<EOF
command=scripts/parity/regenerate-plan-fixtures.sh
EOF
