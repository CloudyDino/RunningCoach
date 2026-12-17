# Kotlin/Rust domain parity

The parent Kotlin repository is the behavioural oracle. The parity corpus is generated
from that repository's real `PlanGrid`, `PlanRequestValidator`, `PlanGenerator`, `WeekSpreads`,
`LayoffRule`, and `QualityRules` code; no Rust output is used to produce it.

## Regenerate

From `tauri-app`:

```bash
scripts/parity/regenerate-plan-fixtures.sh
```

The script injects `scripts/parity/ParityFixtureExporter.kt` into the oracle's JVM test source set
for that invocation, runs only `ParityFixtureExporter.exportParityFixtures`, and leaves the parent
Kotlin app unchanged. `RC_ORACLE_REPO` may select another local oracle checkout; otherwise the repository root
is used. It records the exact Git
revision in `crates/domain/tests/fixtures/parity/.source-revision`.

Current fixtures:

- oracle revision: `c94c236cd7b6a1cb4ae0e8bac75ffb62c83523d1`
- `plan-corpus.tsv`: all 2,700 `PlanGrid.cases` (both methods, five race distances, 3–7 runs,
  8/12/19 weeks, six volume bases, three ceiling states, rotating VDOT, unit, down-week, and
  past-peak axes)
- `rule-corpus.tsv`: differential scenarios for `WeekSpread`, `LayoffRule`, and `QualityRules`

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

At oracle revision `c94c236c...`, all 2,700 complete generator cases and all three focused rule
scenarios pass. The test intentionally fails any non-exact difference rather than weakening the
oracle or adding a tolerance.
