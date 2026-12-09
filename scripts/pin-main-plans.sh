#!/bin/sh
# Regenerates src/test/resources/main-plan-fingerprints.txt from main's code (b131b522 by default): checks main out in
# a temporary worktree, copies in PlanGrid.kt and MainPlanPinWriter.kt, runs the writer there and copies the pins back.
set -eu
BASE=${1:-b131b522}
ROOT=$(git rev-parse --show-toplevel)
TMP=$(mktemp -d)
MAIN="$TMP/main"
git -C "$ROOT" worktree add --detach "$MAIN" "$BASE" >/dev/null
trap 'git -C "$ROOT" worktree remove --force "$MAIN"; rm -rf "$TMP"' EXIT
TESTING=src/test/kotlin/com/runningcoach/testing
cp "$ROOT/$TESTING/PlanGrid.kt" "$ROOT/$TESTING/MainPlanPinWriter.kt" "$MAIN/$TESTING/"
mkdir -p "$MAIN/src/test/resources"
(cd "$MAIN" && RC_WRITE_MAIN_PINS=1 ./gradlew test --tests com.runningcoach.testing.MainPlanPinWriter --rerun -q)
cp "$MAIN/src/test/resources/main-plan-fingerprints.txt" "$ROOT/src/test/resources/main-plan-fingerprints.txt"
echo "Wrote src/test/resources/main-plan-fingerprints.txt from $BASE"
