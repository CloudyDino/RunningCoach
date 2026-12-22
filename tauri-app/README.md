# RunningCoach — Tauri + Svelte migration

This is the new workspace for the [issue #22](https://github.com/CloudyDino/RunningCoach/issues/22) migration:
the RunningCoach app rewritten as **Tauri 2 + Svelte + TypeScript** with a **pure-Rust domain core**, compiled
natively for the desktop app and to Wasm for the web.

The Kotlin app in `../app` stays as the **behavioural oracle**. This workspace must not drift from it.

```
tauri-app/
├── Cargo.toml               # workspace: domain, Wasm bridge, desktop shell
├── crates/
│   ├── domain/              # pure-Rust port of the Kotlin domain layer (no I/O, no UI)
│   │   ├── src/             # one module per Kotlin file, tests mirror commonTest
│   │   └── tests/
│   │       ├── oracle/      # Java differential oracle for decimal formatting
│   │       └── decimal_oracle.rs
│   └── wasm-core/           # wasm-bindgen entry point to the same domain
├── apps/
│   ├── desktop/
│   │   ├── src-tauri/       # Tauri 2 shell; narrow commands into the domain
│   │   ├── src/             # Svelte 5 + Vite + TS frontend (minimal for now)
│   │   └── package.json
│   └── web/
│       ├── src/             # Svelte 5 + Vite + TS using the Rust Wasm package
│       └── package.json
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
  `wasm-pack test --node` and a Svelte/Vite browser build.
- **Ported domain** — the generator, rules engine, verifier, calendar, and write-safety core.
- **Ported data layer** — the intervals.icu client, preference records, and OAuth protocol helpers
  (`crates/data`); the OAuth loopback/platform adapters remain with the app layers.
- **In progress** — UI parity and app service wiring. See [`docs/MIGRATION.md`](docs/MIGRATION.md).

## Build & test

```bash
# Domain core (the parity-critical part)
cargo test -p runningcoach-domain

# Regenerate the Java decimal oracle corpus (needs a JDK)
cd crates/domain/tests/oracle && javac Oracle.java && java Oracle > ../oracle_corpus.tsv

# Frontend commands from tauri-app (Node 22)
npm ci
npm run check
npm run build
npm run dev -w runningcoach-web
npm run tauri -w runningcoach-desktop -- dev

# Test the Wasm bridge separately when changing its Rust exports
wasm-pack test --node crates/wasm-core
```

## Conventions

- One Rust module per Kotlin file; module and function names map one-to-one (`Vdot.kt` → `vdot.rs`,
  `Vdot.vdot` → `vdot::vdot`). Deviations are recorded in [`docs/DECISIONS.md`](docs/DECISIONS.md).
- Kotlin `commonTest` cases are mirrored as `#[cfg(test)]` tests wherever the Kotlin test is reproducible.
- Float semantics are ported exactly, including Kotlin's `roundToInt`/`roundToLong` (ties toward positive
  infinity — see `num::kotlin_round`) and shortest-decimal rounding (see `decimal_format`).
- Never restate a constant that a verifier checks; import it. Never hand-type a pace band; derive it from
  `vdot`. (These rules come from the Kotlin repo's `AGENTS.md` and apply here too.)