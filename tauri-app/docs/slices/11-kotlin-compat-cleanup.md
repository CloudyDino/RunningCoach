# 11 — Kotlin compatibility cleanup

## Goal & user-visible scope

The owner made two decisions during planning.

- **No data migration or backward compatibility.** The app has 0 users and no plans generated with the Kotlin app. The new app reads nothing the Kotlin app stored: no desktop preference files or keychain entries, no browser records or journals, no `runningcoach:v1` plan-details blocks and no old injury-report tags as app-owned state.
- **At cutover the Kotlin app is deleted from the repository.** It stays only in git history. Slice 10's structural cutover does the deletion, the fixture freeze and the removal of oracle tooling.

This plan does three things.

1. It inventories everything in the pinned Rust code (`tauri-app/crates/{data,app,domain}`), the Svelte code and the scripts that exists **only** for Kotlin storage or interop compatibility, and it recommends what to remove or replace.
2. It separates that from **behavioural parity**. Kotlin proves behavioural parity until cutover, so it is kept; slice 10 freezes it.
3. It gives a small post-cutover backlog: mechanical renames and optional simplifications.

Nothing here changes what the user sees. Behaviour, rendered text and write-safety guarantees stay identical. The only user-visible effect is that the new app starts with empty local state rather than ever reading Kotlin data. Baseline: `CloudyDino/RunningCoach` `tauri-migration` at `38fc347a`. The repository was inspected read-only with `git show`.

**What stays, because it is product behaviour and not Kotlin compatibility:**

- journal before send;
- scoped intents and reservations;
- no blind replay;
- Check again and release;
- one write gate per session;
- the owner-bound credential record and Remember-me opt-in;
- atomic file writes;
- refusing NaN/infinity (`finite.rs`);
- the intervals.icu wire decoding contract (`decode.rs`, `dtos.rs`).

## Kotlin sources to port

None. This plan removes code; it ports nothing. The Kotlin files below are named only so cleanup agents know what the Rust code was emulating. None of them may be read as a format to preserve.

| Kotlin source (pinned) | What the Rust emulates | Disposition |
|---|---|---|
| `data/Preferences*.kt`, `Json` instances with `encodeDefaults`, `explicitNulls` and `prettyPrint` | Byte-exact desktop and browser record bytes | Drop the byte contract (K1). |
| `data/StoredPlanRecordSerializer` | Retired-field stripping and dropping malformed nested entries | Drop it; malformed nested safety records are rejected (K1). |
| `app/PlanDetailsBlock.kt` (~520 lines) | The strict `runningcoach:v1` canonical or legacy block | K1 deletes the Rust codec; slice 03 alone adds the new block. |
| Desktop local Away periods (`AwayPeriodRecord` in preferences) | Device-local Away spans merged into analysis | Removed (K2). Away spans come only from current calendar events (05). |
| `InjuryCalendarReport` `runningcoach:injury:v1:` markers | Recognising old injury tags and approximating old resolution dates | Slice 05 defines one fresh active/resolved marker codec; old tags are ordinary upstream events. |
| `wasmJsMain/data/BrowserRecordStore`, `BrowserWriteJournal`, v2/v3 envelopes, unscoped `pending` | The journal format | Not ported. 00 F6 has a new schema (no Rust port exists at the pin). |
| `app/WriteReservations.kt` | Reservation strings, where an unknown kind conflicts only with itself | Re-type (K4). Keep the conflict semantics. |
| Dashboard and Calendar import paths: `BrowserPlanHistory` import/upgrade and its acknowledgement, `browserHistoryStartedOn`, old Calendar journal payload/progress codecs, `WorkoutDeleteService.settleImported` and old-plan sweeps, legacy Away-ID normalization, imported moved/deletion state, Kotlin-only Dashboard plan-record/description/display-preference decoding | Not in Rust at the pin (verified: no `settle_imported`, `history_started_on` or `BrowserPlanHistory` matches) | **Do-not-port list** for slices 02–05 (see "Stubs replaced"). |

## Rust work

The inventory below covers compat-only code at `38fc347a`. The record-format code is referenced only inside `crates/data`; the local Away path also reaches `crates/app` (`away_period_mapping.rs`, `dto_mapping::away_spans`, `history_analysis.rs`).

| # | Item | Files | Remove or replace | Tests affected | Risk | Batch |
|---|---|---|---|---|---|---|
| C1 | Strict-encode mode | `data/src/preference_records.rs` ~297–410: thread-local `STRICT: Cell<bool>`, `StrictGuard`, `encode_strict`, `encode_plain` | Delete. One encode path: plain `serde_json`. | Strict-specific tests in `preference_records.rs` (about 4 of its 17) | Low | K1 |
| C2 | `encodeDefaults`/explicit-null emulation | `preference_records.rs`: `lenient_*` `skip_serializing_if` predicates, `@EncodeDefault(ALWAYS/NEVER)` emulation (`PlanRecord::origin`) | Derived serde with one policy: always write every field; read `Option` as `None` when absent only where the type is optional. | Round-trip bytes change | Low | K1 |
| C3 | `record_formats` local/browser codecs | `data/src/record_formats.rs` `local_file::encode`, `browser::{encode, decode, validate…}` | Replace with `data/src/stored_state.rs`: `StoredState<T> { #[serde(rename = "schemaVersion")] schema_version: u32, state: T }`, `deny_unknown_fields`, `CURRENT_SCHEMA = 1`, an ordered `MIGRATIONS` table (empty for v1), `load` (migrate older, refuse newer with `StoreError::NewerSchema`, typed `Corrupt`), `encode`, and `validate(owner)` keeping the **semantic** checks (owner, dates, ranges, finite floats). One shared golden `crates/data/tests/fixtures/stored_state/v1.json`, consumed by 00 F2/F6 tests. | `data/tests/record_formats.rs` (7 tests) deleted; semantic cases ported one-for-one | Medium | K1 |
| C4 | Kotlin record parity fixture | `scripts/parity/RecordFormatExporter.kt`, its call in `ParityFixtureExporter.exportParityFixtures()` (~line 38), `crates/domain/tests/fixtures/parity/record-formats.tsv` | Delete; regenerate `.source-revision` without it. | CI staleness step green after regeneration | Low | K1 |
| C5 | `JsonConfig` | `data/src/json_config.rs` (121 lines: hand-rolled 4-space printer) | `serde_json::to_string_pretty` / compact; delete module. | 1 test | Low | K1 |
| C6 | `IndexMap`/`IndexSet` in stored records | `preference_records.rs` field types; consumers `app/src/{moved_events (8), plan_record_analysis (3), deviation_mapping (2), generated_plan_record_mapping (1)}.rs` | **Keep for now**: insertion order feeds `write_path_parity`. Optional post-cutover (P6). | — | — | — |
| C7 | Retired basis fields | `data/src/retired_basis_fields.rs` (211 lines; `establishedVolume`, `recentInjury`; 3 tests) | Delete. Its only users are the browser codec and the legacy plan-details codec, both deleted in K1; `deny_unknown_fields` rejects such fields. | 3 tests, plus the retired-established-volume test (~1745) | Low | K1 |
| C8 | Tolerant `StoredPlanRecordSerializer` | `preference_records.rs` ~900–990: manual `Deserialize for PlanRecord` with `transform_stored`, silently dropping malformed `movedEvents`, `movedWorkouts`, `acceptedDeviations`, `deletedWorkouts`, `recentRuns` entries | Derived `Deserialize`; a malformed nested safety entry makes the record `Corrupt`. This is part of K1's **activation gate**: `stored_state` is not used by 00 F2/F6 until nested rejection is in place, so a lenient inner decoder can never sit under the strict envelope. | Malformed moved-workout (~1946) and deviation-target (~1985) tests flip to expect an error | Medium: must surface as recovery UX, not a crash | K1 |
| C12 | Legacy plan-details codec | `record_formats.rs` `plan_details` (~262–432): `MAX_BLOCK` in UTF-16 units, field lists, `payload` via `encode_strict`, `parse` accepting canonical or legacy forms after `strip_all` | **Delete in K1** with the record-format tests; it has no app or domain callers. Slice 03 alone adds the replacement block with a new marker; a stray `runningcoach:v1` block is foreign text. | Covered by C3/C4 | Low | K1 |
| C9 | Runtime local-Away record path | `preference_records.rs` `AwayPeriodRecord`, `away_periods`, `with_away_period_ids`, `AwayPeriodRecord::stable_id` (~76–112, ~226–252); `app/src/away_period_mapping.rs` (`away_spans`, `span_id` via `name_based_uuid`); `app/src/dto_mapping.rs::away_spans`; the `settings.away_periods` merge in `app/src/history_analysis.rs` (~line 114); `data/src/preference_platform.rs::name_based_uuid`; MD5 in `data/src/encoding.rs` (only used by `name_based_uuid`) | Remove the whole path: 07 has no local Away holder and 05 writes Away spans as calendar events, so nothing writes local Away records. Away-rule behaviour is unchanged because the domain rules take `CalendarSpan`s. Oracle fixtures that carried local away periods build `CalendarSpan`s directly in test code. *Verify in K2:* `dto_mapping::injury_report` (an in-app injury from preferences) — remove it in the same batch only if 07 also omits a local injury holder. | `safety_records_round_trip_with_legacy_ids` (~1282), `away_span_identity_matches_desktop_name_uuid_and_preserves_restrictions`, MD5 vector tests, `realigner_test` cases that use local periods (rewritten to spans) | Medium: confirm no parity corpus row depends on local periods | K2 |
| C10 | "Older plan" optional fields | `preference_records.rs` `Option`s for `*_configured`, `fitness_anchor`, `guard_held_weeks` | **Verify per field.** Make required only where the domain does not branch on `None`; keep where `None` is product behaviour (`guard_held_weeks`). | Field-specific tests | Medium | K2 |
| C11 | Stored-date parser | `preference_platform::is_valid_stored_date` | `chrono::NaiveDate` serde for new-app records; keep only for wire dates if any caller needs it (*callers not individually verified*). | Part of 4 tests in `preference_platform.rs` | Low | K2 |
| C13 | Reservation string format | `app/src/write_reservations.rs` string reservations; `data/src/preferences_access.rs` `load_scoped`/`update_scoped` over `BTreeSet<String>` with a default falling back to unscoped operations | Put shared **data types** in `runningcoach-data` (`reservation.rs`): `enum Resource { AthletePrefs{athlete}, PlanPrefs{plan}, DisplayPrefs, <every remote kind the pinned module reads: event, linked event, folder, plan, workout, availability event/intent/span, threshold>, Exclusive }` and `ResourceSet`. Keep the **one** conflict implementation in `runningcoach-app` (`write_reservations::conflicts`), with the matrix unchanged (`WHOLE_FOLDER`, span overlap, fail closed), exported to Wasm. Change `PreferencesAccess::{load_scoped, update_scoped}` to take `&ResourceSet` and **remove the unscoped default** from the write-capable trait. An unknown persisted variant reads as corrupt and fails closed. No dependency from `runningcoach-data` to `runningcoach-app`. | `WriteReservationsTest` port (2), `the_seam_falls_back_when_not_scoped_and_scopes_when_overridden` (rewritten: no fallback), `write_path_parity` (unchanged), new local/remote overlap and unknown-variant tests | Medium: safety-critical | K4 |
| C14 | Kotlin-compat wording in docs | `tauri-app/docs/{MIGRATION,PARITY,DECISIONS}.md`, `tauri-app/AGENTS.md` | Record the no-compat decision; remove byte-exact record claims; keep the behavioural-oracle rules until cutover. | Docs only | Low | K5 |
| C15 | Old injury-report tags | `domain/src/calendar_span.rs` `injury_resolved_on` (approximates old resolved markers by the last day), `InjuryCalendarReport` recognising `runningcoach:injury:v1:` | **Owned by slice 05**, which defines the fresh marker codec, updates its consumers and adds one negative fixture (an old tag stays an ordinary event: no report, resolution or app ownership inferred) that 07 reuses. Listed here only for the inventory; no 11 effort. | 05's fixtures | Medium | 05 |

**Svelte and TS.** No storage-format compat exists in `packages/ui` or `apps/*` at the pin. The 48 "Kotlin" mentions are comments; the holder-shaped `Services` interface is UI parity. Nothing to remove; comment renames are post-cutover (P4). Do not add `runningcoach.signin.*`, `runningcoach.display.*` or `runningcoach.preferences.<owner>` readers.

## Platform adapters

No new Tauri commands or Wasm exports. K1 changes what `crates/data` exposes from `record_formats::browser::{encode,decode}` to `stored_state::{encode, load, validate}`; K4 adds the Wasm export of `conflicts` over typed `Resource`s. 00 F2/F6a bind `stored_state` and F6b binds the typed reservations. All new storage names (bundle-identifier config dir and keychain service, `rc.*` web keys, IndexedDB `rc.owner.<ownerId>`, Web Locks `rc:*`) are specified in 00.

## Stubs replaced

None. These items must **not be ported** by their slices:

- Dashboard (02): Kotlin-only plan-record, description and display-preference decoding.
- Calendar (04/05): legacy Away-ID normalization; device-local Away reads; imported moved and deletion state; `BrowserPlanHistory` import/upgrade and its acknowledgement; `browserHistoryStartedOn`; the old Calendar journal payload and progress codecs; `WorkoutDeleteService.settleImported` and old-plan sweeps; reading old injury tags as reports.
- Plan (03): the old `PlanDetailsBlock` encoder/decoder, legacy-field upgrades and dual reads, and history-start/import/method setup that exists only to adopt old records.

Those slices **keep** current-app move/deletion/Retry evidence, scoped reads, live Form, external plans and spans, first-use durable verification versus unexpected store loss (00 F6a `status`/`commission`), a valid owner/athlete/plan context, exact browser recovery, just-in-time read-back, journals, reservations and explicit recovery actions.

## Write safety

The cleanup must not weaken any guarantee. Every batch keeps these green:

- `app/tests/write_path_parity.rs` (it compares domain outputs, not storage bytes);
- the `conflicts` matrix;
- the fail-closed reading of corrupt reservations, which C8 and C13 extend to whole-record corruption;
- journal before send;
- "refuse newer schema" (no write from an older build).

Rejecting malformed nested entries (C8) instead of dropping them is deliberately **stricter**. A corrupt safety record must route to 00's recovery (`LostOrUnreadable`, exact-row recovery) and never to a silent reset.

## Tests & parity gates

**Per batch** run, from `tauri-app/`:

- `cargo test --workspace`
- `cargo fmt --all -- --check`
- `cargo clippy --workspace --all-targets -- -D warnings`
- `cargo check -p runningcoach-data -p runningcoach-app -p runningcoach-domain --target wasm32-unknown-unknown`
- `wasm-pack test --node crates/wasm-core`
- `scripts/parity/regenerate-plan-fixtures.sh` with no diff beyond the intended removals (until cutover)

**Suite ownership** follows 00's suite ledger: 11 owns only the record-format tests it deletes or replaces (`data/tests/record_formats.rs`, `retired_basis_fields` and the stored-record cases in `preference_records.rs`) and the reservation extension of `WriteReservationsTest`; every other suite is rerun, not re-ported.

**New tests:** the shared `stored_state` v1 golden; a round trip; a test-only v0→v1 migration proving the hook runs; newer-version refusal; corrupt input; malformed nested safety entries rejected; typed reservations across local/remote kinds; unknown persisted variant fails closed; scoped `PreferencesAccess` has no unscoped fallback.

**Behavioural parity: KEEP until cutover.** Kotlin is the oracle until cutover; slice 10 freezes these. None of this is compat cleanup.

- `domain/src/num.rs` `kotlin_round` (ties toward +∞) and `kotlin_sum`/`KotlinSum` (no -0.0); 215 references across 45 files.
- `IndexMap` in `domain` `classified_workout.rs` (`zone_distance_m`, `zone_time_sec`, f64 summation order) and `workout_classifier::zone_volumes`.
- `IndexSet` problem and violation text order in `move_check.rs` (`problem_sentence`), `rule_table.rs`, `rules_engine.rs` (~677) and `delete_check.rs`.
- `domain/tests/plan_parity.rs` (3,165 requests), `rule_parity.rs`, `app/tests/write_path_parity.rs`, `domain/tests/decimal_oracle.rs` with `oracle_corpus.tsv`.
- `domain/src/kotlin_suites/*`: 20 files, 411 `#[test]`.
- `decimal_format` (presentation parity) and the user-visible `decode.rs` error text.
- Slice differential exporters added by 00, 01 and 02+.

**Done gate (pre-cutover K1, K2, K4, K5):** no `encode_strict`, `STRICT`, `record_formats`, `json_config`, `retired_basis_fields`, `transform_stored`, `AwayPeriodRecord`, `away_period_mapping`, `name_based_uuid`, MD5 or `RecordFormatExporter` remain; every stored kind has a schema version, golden and migration-hook tests; reservations are typed with one conflict implementation; behavioural parity suites are unchanged and green; 00 F2/F6 build on `stored_state`.

## Dependencies & order

Start = may build; merge = may land on `tauri-migration`.

- **K1** (C1–C5, C7, C8, C12): independent start. **K1 → 00 F2 and F6a** (merge). Nested rejection (C8) is part of K1's activation gate.
- **K2** (C9–C11): after K1; coordinate C9 with 05 and 07 (neither has a local Away holder).
- **K3**: retired; its plan-details deletion moved into K1.
- **K4** (C13): independent start, parallel with K1/K2. **K4 → 00 F6b** (merge).
- **K5** (C14): last.
- C15 is delivered by slice 05.
- Slices 02–07 never port the do-not-port items above.

## Risks & open questions

- **Losing semantic validation with byte validation.** K1 moves every non-byte check into `stored_state::validate` first, ported one-for-one, then deletes the old code.
- **Unverified field semantics in C10/C11 and `injury_report` in C9.** Decide per field in K2 by reading the domain uses; default to keeping `Option` where the domain branches on it.
- **Parity rows that use local Away periods.** If a plan, rule or write-path corpus row encodes local periods, K2 converts them to equivalent `CalendarSpan` inputs in test code and must show identical outputs; it never regenerates goldens to hide a difference.
- **Kotlin and new app side by side before cutover.** Separate identifiers, directories, keys and IndexedDB names mean neither touches the other's data. No dual writes and no import.

### Post-cutover backlog (after slice 10 deletes Kotlin)

Slice 10's structural cutover owns freezing every behavioural fixture, recording the oracle SHA and reproduction command, and removing exporters, `Oracle.java`, Java/Gradle CI and live regeneration. They are not repeated here.

- **P4 — Rename Kotlin-named helpers (behaviour unchanged, goldens unchanged):** `kotlin_round` → `round_half_up`; `kotlin_sum`/`KotlinSum` → `sum_no_negative_zero`/`NoNegZeroSum`; `kotlin_suites` → `behaviour_suites`; neutral error kinds for `decode.rs` `ParseFailure::NoPath` names, keeping user-visible text; "Mirrors Kotlin's …" doc comments and Svelte comments.
- **P6 (optional, updates goldens):** move record/app `IndexMap`/`IndexSet` uses to `BTreeMap`/`Vec`, and sort problem text, where order is not meaningful to users.
- **P7 (optional):** replace the hand-rolled sha256/base64 in `encoding.rs` (used by `oauth_pkce.rs`) with audited `sha2`/`base64` crates if the Wasm size budget allows (see `tauri-app/docs/DECISIONS.md` batch 37).

## Effort

| Batch | Scope | Hours |
|---|---|---|
| K1 | C1–C5, C7, C8, C12: `stored_state`, shared golden, nested rejection, deletions | 15–22 |
| K2 | C9–C11: local Away path, older-plan optionals, date parser | 6–10 |
| K4 | C13: typed `Resource`/`ResourceSet`, scoped-only `PreferencesAccess`, Wasm export | 6–9 |
| K5 | C14 docs | 1 |
| **Pre-cutover total** | | **28–42 agent-hours** (was 25–39) |
| Post-cutover P4 | Renames | 3–5 |
| Post-cutover P6–P7 | Optional, with golden updates | 4–7 |

Freezing and oracle-tool removal (former P1/P2, 6–10 h) are now counted once, in slice 10. Each batch is one PR and independently verifiable.

## Agent kickoff prompt

> From your local clone of `CloudyDino/RunningCoach`, create a dedicated worktree at the coordinator-provided `tauri-migration` integration commit with the listed batches landed (for K1: none; `38fc347a` or later). Run all implementation commands there, not in the shared checkout.
>
> Execute cleanup batch **K1** of `11-kotlin-compat-cleanup.md` only.
>
> **Context.** The owner decided there is no backward compatibility with anything the Kotlin app stored: the app has 0 users and the Kotlin app is deleted at cutover. Stored records no longer need Kotlin's byte-exact JSON. Kotlin stays the behavioural oracle until cutover, so do not touch domain behaviour, `kotlin_round`/`kotlin_sum`, `IndexMap`/`IndexSet` ordering, or any parity suite except the record-format one.
>
> **Scope.** In `tauri-app/crates/data`:
>
> 1. Add `src/stored_state.rs`: `StoredState<T> { #[serde(rename = "schemaVersion")] schema_version: u32, state: T }` with `#[serde(deny_unknown_fields)]`; `CURRENT_SCHEMA = 1`; an ordered `MIGRATIONS` table of `fn(serde_json::Value) -> Result<serde_json::Value, StoreError>` (empty for v1); `load` (migrate older, refuse newer with `StoreError::NewerSchema { found, supported }`, `StoreError::Corrupt` for invalid data); `encode` (pretty for the desktop file, compact for browser payloads); and `validate(&state, owner_id)` keeping every **semantic** check now in `record_formats::browser::validate…` (owner match, dates, ranges, finite floats).
> 2. In `src/preference_records.rs`, delete the thread-local `STRICT`, `StrictGuard`, `encode_strict`/`encode_plain`, the `lenient_*` predicates and the `EncodeDefault` emulation; use one plain serde policy that writes every field. Replace the manual `Deserialize for PlanRecord` (`transform_stored`) with derived `Deserialize` so a malformed `movedEvents`, `movedWorkouts`, `acceptedDeviations`, `deletedWorkouts` or `recentRuns` entry is an error, not dropped.
> 3. Delete `src/record_formats.rs` entirely (including the legacy `plan_details` codec, which has no app or domain callers), `src/json_config.rs` and `src/retired_basis_fields.rs`; update `src/lib.rs`.
> 4. Delete `tests/record_formats.rs`, `crates/domain/tests/fixtures/parity/record-formats.tsv`, `tauri-app/scripts/parity/RecordFormatExporter.kt` and its call in `ParityFixtureExporter.kt`. Run `scripts/parity/regenerate-plan-fixtures.sh` and confirm the only changes are the removed file and `.source-revision`.
> 5. Add the shared golden `crates/data/tests/fixtures/stored_state/v1.json` and tests: round trip against the golden, a test-only v0→v1 migration that proves the hook runs, newer-version refusal, corrupt input, and malformed nested entries rejected. Port every semantic test from the deleted files one-for-one.
> 6. Update `tauri-app/docs/DECISIONS.md` and `tauri-app/docs/PARITY.md`: storage formats are new-app owned and versioned, with no Kotlin compatibility.
>
> Leave the local Away path, older-plan optionals and the date parser for K2, and reservations for K4.
>
> **Verify** from `tauri-app/`:
>
> - `cargo test -p runningcoach-data stored_state` (assert a nonzero number of tests ran), then `cargo test --workspace`
> - `cargo fmt --all -- --check`
> - `cargo clippy --workspace --all-targets -- -D warnings`
> - `cargo check -p runningcoach-data -p runningcoach-app -p runningcoach-domain --target wasm32-unknown-unknown`
> - `wasm-pack test --node crates/wasm-core`
>
> `plan_parity`, `rule_parity`, `write_path_parity` and `decimal_oracle` must pass unchanged.
>
> **Commits.** Make small commits with explicit messages, each ending with the trailer `Co-authored-by: Copilot App <223556219+Copilot@users.noreply.github.com>`. Never push. Use synthetic data only, and no private names, IDs or company strings. Report the files changed, the test counts before and after, and any semantic check you could not place.
