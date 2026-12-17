#!/usr/bin/env bash
set -euo pipefail

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
oracle="${RC_ORACLE_REPO:-$root/../app}"
source="$root/scripts/parity"
output="$root/crates/domain/tests/fixtures/parity"

if [[ ! -x "$oracle/gradlew" ]]; then
  echo "Oracle Gradle wrapper not found: $oracle/gradlew" >&2
  exit 1
fi

mkdir -p "$output"
git -C "$oracle" rev-parse HEAD > "$output/.source-revision"
RC_PARITY_EXPORTER_SOURCE="$source" RC_PARITY_OUTPUT_DIR="$output" \
  "$oracle/gradlew" -p "$oracle" \
  -I "$source/add-parity-exporter.gradle" \
  test --tests 'com.runningcoach.domain.ParityFixtureExporter.exportParityFixtures' \
  --console=plain

cat >> "$output/.source-revision" <<EOF
command=RC_ORACLE_REPO=$oracle scripts/parity/regenerate-plan-fixtures.sh
EOF
