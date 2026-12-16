# RunningCoach — Tauri + Svelte migration

This is the new workspace for the [issue #22](https://github.com/CloudyDino/RunningCoach/issues/22) migration:
the RunningCoach app rewritten as **Tauri 2 + Svelte + TypeScript** with a **pure-Rust domain core**, compiled
natively for the desktop app and (later) to Wasm for the web.

The Kotlin app in `../app` stays as the **behavioural oracle**. This workspace must not drift from it.

```
tauri-app/
├── Cargo.toml               # workspace: crates/domain + apps/desktop/src-tauri
├── crates/
│   └── domain/              # pure-Rust port of the Kotlin domain layer (no I/O, no UI)
│       ├── src/             # one module per Kotlin file, tests mirror commonTest
│       └── tests/
│           ├── oracle/      # Java differential oracle for decimal formatting
│           └── decimal_oracle.rs
├── apps/
│   └── desktop/
│       ├── src-tauri/       # Tauri 2 shell; narrow commands into the domain
│       ├── src/             # Svelte 5 + Vite + TS frontend (minimal for now)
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
- **Desktop shell** — Tauri 2 + Svelte 5 launchpad. The UI is deliberately minimal; the priority is feature
  and behavior parity of the domain.
- **Not yet ported** — the plan generator and its builders, the rules engine, the verifier, the calendar and
  write-safety layers, the intervals.icu client, OAuth, and the UI. See [`docs/MIGRATION.md`](docs/MIGRATION.md).

## Build & test

```bash
# Domain core (the parity-critical part)
cargo test -p runningcoach-domain

# Regenerate the Java decimal oracle corpus (needs a JDK)
cd crates/domain/tests/oracle && javac Oracle.java && java Oracle > ../oracle_corpus.tsv

# Desktop app (needs the Rust toolchain and Node)
cd apps/desktop
npm install
npm run tauri dev     # or: npm run tauri build
```

## Conventions

- One Rust module per Kotlin file; module and function names map one-to-one (`Vdot.kt` → `vdot.rs`,
  `Vdot.vdot` → `vdot::vdot`). Deviations are recorded in [`docs/DECISIONS.md`](docs/DECISIONS.md).
- Kotlin `commonTest` cases are mirrored as `#[cfg(test)]` tests wherever the Kotlin test is reproducible.
- Float semantics are ported exactly, including Kotlin's `roundToInt`/`roundToLong` (ties toward positive
  infinity — see `num::kotlin_round`) and shortest-decimal rounding (see `decimal_format`).
- Never restate a constant that a verifier checks; import it. Never hand-type a pace band; derive it from
  `vdot`. (These rules come from the Kotlin repo's `AGENTS.md` and apply here too.)