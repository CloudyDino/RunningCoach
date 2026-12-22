# RunningCoach — Tauri + Svelte migration

This is the new workspace for the [issue #22](https://github.com/CloudyDino/RunningCoach/issues/22) migration:
the RunningCoach app rewritten as **Tauri 2 + Svelte + TypeScript** with a **pure-Rust domain core**, compiled
natively for desktop and with a separately tested Wasm bridge.

The Kotlin app at the repository root (`..`) stays as the **behavioural oracle**. Do not edit its `../src`,
`../build.gradle.kts` or `../docs` as part of the migration.

```
tauri-app/
├── Cargo.toml               # Rust workspace for the core, adapters and desktop shell
├── crates/
│   ├── domain/              # pure-Rust port of the Kotlin domain layer (no I/O, no UI)
│   │   ├── src/             # one module per Kotlin file, tests mirror commonTest
│   │   └── tests/
│   │       ├── oracle/      # Java differential oracle for decimal formatting
│   │       └── decimal_oracle.rs
│   ├── data/                # intervals.icu client, preferences and OAuth protocol helpers
│   ├── app/                 # application services and use cases
│   └── wasm-core/           # wasm-bindgen entry point to the same domain
├── apps/
│   ├── desktop/
│   │   ├── src-tauri/       # Tauri 2 shell; narrow commands into the domain
│   │   ├── src/             # Mounts the shared Svelte frontend with desktop chrome
│   │   └── package.json
│   └── web/
│       ├── src/             # Mounts the shared Svelte frontend with web chrome
│       └── package.json
├── packages/ui/             # Shared Svelte screens and typed stub services
├── scripts/parity/          # Kotlin exporter and fixture regeneration script
├── web-tests/               # Vitest, Playwright and axe
└── docs/
    ├── DECISIONS.md         # every decision made during the migration, with dates
    ├── QUESTIONS.md         # open questions for the repo owner
    └── MIGRATION.md         # ported vs pending inventory
```

## Status

- **Domain core** — calculation logic ported to Rust with tests mirroring the Kotlin `commonTest` cases,
  including a Java differential oracle for decimal presentation (10,072 doubles, bit-exact). See
  [`docs/MIGRATION.md`](docs/MIGRATION.md) for the full inventory.
- **Shared frontend** — desktop and web mount the Svelte 5 package in `packages/ui` with
  [synthetic services](docs/UI_STUBS.md). No credentials or remote writes are used.
- **Web bridge** — the same domain exports a Wasm package through `wasm-bindgen`, exercised by
  `wasm-pack test --node` separately from the stubbed frontends.
- **Ported domain** — the generator, rules engine, verifier, calendar, and write-safety core.
- **Ported data layer** — the intervals.icu client, preference records, and OAuth protocol helpers
  (`crates/data`); the OAuth loopback/platform adapters remain with the app layers.
- **In progress** — UI parity and app service wiring. See [`docs/MIGRATION.md`](docs/MIGRATION.md).

## Build & test

Run these commands from `tauri-app/`. Rustup reads the pinned
[`rust-toolchain.toml`](rust-toolchain.toml); use Node 22 (`nvm use`) and install Wasm tooling with
`cargo install wasm-pack --version 0.15.2 --locked`. See the root
[migration workflow](../.github/workflows/tauri-migration.yml) for the corresponding CI checks.

```bash
# Domain core (the parity-critical part)
cargo test -p runningcoach-domain

# Regenerate the Java decimal oracle corpus (needs a JDK)
(cd crates/domain/tests/oracle && javac Oracle.java && java Oracle > ../oracle_corpus.tsv)

# Frontend commands from tauri-app (Node 22)
npm ci
npm run check
npm run build
npm run dev -w runningcoach-web
npm run tauri -w runningcoach-desktop -- dev

# Test the Wasm bridge separately when changing its Rust exports
wasm-pack test --node crates/wasm-core
```

Frontend tests: `npm run unit -w runningcoach-web-tests`. For end-to-end testing, build both frontends,
run `npm exec -- playwright install chromium firefox webkit`, then `npm run test -w runningcoach-web-tests`.
Playwright starts the preview servers itself. See [UI stubs](docs/UI_STUBS.md) for scenario URLs and
notes on screenshot comparisons.

## Conventions

- One Rust module per Kotlin file; module and function names map one-to-one (`Vdot.kt` → `vdot.rs`,
  `Vdot.vdot` → `vdot::vdot`). Deviations are recorded in [`docs/DECISIONS.md`](docs/DECISIONS.md).
- Kotlin `commonTest` cases are mirrored as `#[cfg(test)]` tests wherever the Kotlin test is reproducible.
- Float semantics are ported exactly, including Kotlin's `roundToInt`/`roundToLong` (ties toward positive
  infinity — see `num::kotlin_round`) and shortest-decimal rounding (see `decimal_format`).
- Never restate a constant that a verifier checks; import it. Never hand-type a pace band; derive it from
  `vdot`. These oracle conventions apply to the Rust port too.