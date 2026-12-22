# Agent instructions: RunningCoach Tauri + Svelte migration

This workspace rewrites RunningCoach as Tauri 2 + Svelte 5 + TypeScript, with a pure-Rust domain core.
The core compiles natively for desktop and has a separately tested Wasm bridge.
The Kotlin app in the parent directory (`..`) is the **behavioural oracle**: the port must match what it does,
not improve on it.

Read [`README.md`](README.md) first, then [`docs/MIGRATION.md`](docs/MIGRATION.md) (what is ported, what is
pending), [`docs/DECISIONS.md`](docs/DECISIONS.md) and [`docs/QUESTIONS.md`](docs/QUESTIONS.md).

## Use the `lsp` tool for code navigation

rust-analyzer is configured as the `rust` language server. Use the `lsp` tool, not grep or reading whole files,
whenever you need to:

- find where a type or function is defined: `goToDefinition`, or `workspaceSymbol` with a query such as
  `GeneratedPlan`;
- find every caller or use before changing a signature: `findReferences`, `incomingCalls`;
- check a type or signature: `hover`;
- list a module's items: `documentSymbol`;
- rename across the workspace: `rename`.

Pass `language: "rust"`. rust-analyzer needs about 30 seconds to index after a session starts. If a query
returns nothing right away, wait and retry once before falling back to grep.

The Kotlin oracle is at this repository's root (`..`). Read its files directly; the Kotlin language server is
not set up for this workspace.

## Porting rules

- **Module mapping:** one Rust module per Kotlin file, with names mapped one-to-one (`Vdot.kt` → `vdot.rs`,
  `Vdot.vdot` → `vdot::vdot`). Record any deviation in `docs/DECISIONS.md` with the date.
- **Read the Kotlin first:** before porting a file, read the Kotlin source in `../src/commonMain/kotlin/` and
  its tests in `../src/commonTest` / `../src/test`. Domain rules and their sources are in
  [`../docs/DOMAIN.md`](../docs/DOMAIN.md); web behavior is documented in [`../docs/web-app/`](../docs/web-app/).
- **Mirror the tests:** mirror the Kotlin test cases as `#[cfg(test)]` tests with the same inputs and expected
  values. Never loosen an expectation to make a test pass; a mismatch is a porting bug.
- **Exact numbers:** port float semantics exactly:
  - Kotlin `roundToInt` / `roundToLong` round ties toward positive infinity; use `num::kotlin_round`;
  - shortest-decimal formatting goes through `decimal_format`.
- **Constants and paces:** never restate a constant a verifier checks; import it. Never hand-type a pace band;
  derive it from `vdot`.
- **No I/O in the domain:** `crates/domain` stays pure. Keep I/O and UI out of it; Tauri commands and the Wasm
  bridge are thin layers over it.
- **Open questions:** when Kotlin behaviour is unclear, add a question to `docs/QUESTIONS.md` instead of
  guessing.
- **Update the inventory:** move each file from pending to ported in `docs/MIGRATION.md` in the same commit that
  ports it.

## Verify before you finish

Run the smallest check that covers your change while you work, then the full checks before committing:

```bash
cargo check -p runningcoach-domain
cargo test -p runningcoach-domain              # while iterating; add a test-name filter for one test
cargo test --workspace                         # before committing
wasm-pack test --node crates/wasm-core         # when the Wasm bridge or exported types change
npm ci && npm run check && npm run build       # when frontend code changes
(cd apps/desktop && npx tauri build --debug)   # when desktop/Tauri code changes
cargo fmt --all -- --check && cargo clippy --workspace --all-targets -- -D warnings
                                               # for Rust changes
cargo check -p runningcoach-data -p runningcoach-app -p runningcoach-domain --target wasm32-unknown-unknown
```

See the root [migration workflow](../.github/workflows/tauri-migration.yml) for CI, including Kotlin
fixture regeneration and browser tests. Don't commit while any applicable check fails.

## Working rules

- Keep commits small, one porting batch each, and describe what was ported. Do not push unless asked.
- Never edit the Kotlin oracle's `../src`, `../build.gradle.kts` or `../docs` from this migration workspace.
- Never commit secrets, athlete data, or personal names or emails. intervals.icu credentials stay out of the
  repository.
- Build output (`target/`, `node_modules/`, `dist/`, generated Wasm) is git-ignored; never commit it.
