# Kotlin/Rust domain parity

The Kotlin app at the repository root (`..` from `tauri-app/`) is the behavioural oracle. The parity corpus
is generated from its real `PlanGrid`, `PlanRequestValidator`, `PlanGenerator`, `WeekSpreads`,
`LayoffRule`, and `QualityRules` code; no Rust output is used to produce it.

## Regenerate

From `tauri-app`:

```bash
scripts/parity/regenerate-plan-fixtures.sh
```

The script injects `scripts/parity/ParityFixtureExporter.kt` into the oracle's JVM test source set
for that invocation, runs only `ParityFixtureExporter.exportParityFixtures`, and leaves the Kotlin sources
unchanged. `RC_ORACLE_REPO` may select another local oracle checkout. It records the exact Git
source-tree revision (`HEAD:src`) in `crates/domain/tests/fixtures/parity/.source-revision`, so
migration-only commits do not invalidate otherwise unchanged Kotlin fixtures.

Current fixtures:

- oracle `src/` tree revision: `e86bb002d90aed53f72c130d7a8ac986c491bde5`
- `plan-corpus.tsv`: all 2,700 `PlanGrid.cases` (both methods, five race distances, 3–7 runs,
  8/12/19 weeks, six volume bases, three ceiling states, rotating VDOT, unit, down-week, and
  past-peak axes)
- `rule-corpus.tsv`: differential scenarios for `WeekSpread`, `LayoffRule`, `QualityRules`,
  `AwayRule`, and `VolumeRules`

## Comparison contract

The Rust integration tests reconstruct the original request and run the Rust validator/generator.
They compare:

- validation outcome (plan versus not-ok);
- every workout's day, date, week, kind and `f64` bits field-by-field;
- SHA-256 hashes of exact workout name, description and canonical step tree;
- every planned week's index/full-week/phase/down-week and `f64` bits;
- a SHA-256 hash of canonical plan-intent fields;
- `f64` default-ceiling and week-1 guard values by raw bits.

Discrete values and byte strings are byte-exact. Plan arithmetic is compared as raw IEEE-754 bits,
not rounded: this intentionally catches a different cross-language calculation or summation order.
The focused rule scenarios use the same rules for scalar fields and canonical step hashes.

## Run

```bash
cargo test -p runningcoach-domain --test plan_parity
cargo test -p runningcoach-domain --test rule_parity
```

At oracle source-tree revision `e86bb002...`, all 2,700 complete generator cases and all five focused
rule scenarios pass. The test intentionally fails any non-exact difference rather than weakening the
oracle or adding a tolerance.
