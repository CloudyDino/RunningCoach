# macOS release measurements

Slice 08 batch A measures local, unsigned Apple Silicon bundles. These results are
packaging evidence, not release or cutover approval.

## Reproduction

Use a disposable logged-in macOS account with Accessibility permission, synthetic
application state and no real credentials. Heavy Gradle and Tauri builds must be
serialized on the same host. Do not launch the two products under a normal user
profile because the harness does not delete preferences, files or Keychain items.

Build the Kotlin oracle in a detached worktree at the pinned SHA:

```bash
git worktree add --detach <temporary-kotlin-oracle> 38fc347a08dde52492a99f695039fefd9d0ecc89
cd <temporary-kotlin-oracle>
./gradlew packageReleaseDmg
```

Build the Tauri release with a private Cargo target directory:

```bash
cd tauri-app
npm ci
CARGO_TARGET_DIR=<temporary-cargo-target> npm run bundle:macos
```

Regenerate the committed Tauri icon inventory from the canonical SVG before a
bundle comparison:

```bash
npm run icons:desktop
```

The F7 installed-app smoke accepts `fresh` (the production default) or `dashboard`:

```bash
bash scripts/ci/macos-installed-app-smoke.sh <app-bundle> fresh
```

The Python harness copies the single app from each DMG, records file totals and
checksums, and interleaves process-cold launches. It defaults to 20 launches per
artifact and scenario, calculates median and nearest-rank p95, and writes a
privacy-safe JSON report plus a JSON-lines trace. Select only evidence that is
actually available:

```bash
npm run measure:macos -- \
  --scenario sign-in \
  --kotlin-dmg <kotlin-dmg> \
  --tauri-dmg <tauri-dmg> \
  --kotlin-commit 38fc347a08dde52492a99f695039fefd9d0ecc89 \
  --tauri-commit <measured-tauri-commit> \
  --signin-ax-marker 'Sign in with intervals.icu' \
  --output-dir artifacts/release-measurements
```

Use `--artifact-only` when a GUI session or matched synthetic state is unavailable.
That mode explicitly records launch, RSS and accessibility evidence as missing.
Use `--scenario cached-dashboard` only with a production-equivalent synthetic state;
the current shipping entrypoints have no public fixture/profile selector, and this
batch does not add one.

## 2026-12-24 local batch A result

### Environment and source

- Integration base: `cb5fd142d649a19f49a85658f355a01a510dfcb1`
- Kotlin oracle: `38fc347a08dde52492a99f695039fefd9d0ecc89`
- Host: Apple Silicon `arm64`, macOS 27.3.1, Xcode 27.3 (27C47)
- Tools: Tauri CLI 2.13.1, Node 22.23.4, npm 10.9.9, Rust/Cargo 1.100.1,
  Gradle 9.9.1, Java 21.0.6
- Contention: Kotlin and Tauri heavy builds were run one at a time. The debug and
  release Tauri builds shared a private Cargo target directory; read-only MAI Code 2
  workers were the only concurrent agents. The later Rust test gate briefly waited
  for Cargo's package-cache lock; no Gradle or Tauri build was launched beside it.
- Privacy: no RunningCoach account, credential, athlete identifier, raw
  accessibility tree, hostname, serial number or user-home path is recorded.

### Artifact evidence

| Artifact | Kotlin release | Tauri unsigned release | Tauri/Kotlin |
|---|---:|---:|---:|
| Compressed DMG | 59,796,769 bytes | 5,901,918 bytes | 9.9% |
| Installed app file total from DMG copy | 124,235,838 bytes | 15,549,839 bytes | 12.5% |

Both `.app` executables are arm64 Mach-O. The Kotlin bundle identifier is
`com.runningcoach.app`; the Tauri bundle retains `com.cloudydino.runningcoach`.
The Tauri bundle is release-optimized and has an ad-hoc signature because
`--no-sign` skips developer signing; it is not signed or notarized.

Checksums:

| Artifact | SHA-256 |
|---|---|
| Kotlin DMG | `361ffe949ab12a33a1a2a086adf2d0804321ddbfcf92f8540ec5f6bfe92a5fc4` |
| Tauri DMG | `d1af16a29c001130d3612d31c1347655fa5af6be0134e0e1ffb677f1e257f7d7` |
| Bundled Tauri ICNS | `fa9ad68d74d29f2c5a909e4a7b34cb0062a01c67a580730adcdc71707a702f59` |

The Tauri ICNS is 1024×1024 and its SHA-256 matches
`apps/desktop/src-tauri/icons/icon.icns`, generated from `icons/icon.svg`.
`iconutil` expanded all 16×16 through 1024×1024 @1x/@2x representations. The
open release app appeared as `RunningCoach` in the Dock and supplied the
`RunningCoach` application menu.
The installed F7 fresh-state smoke passed against the unsigned release bundle:
it exposed both `Connect intervals.icu` and the `Sign in with intervals.icu`
button through macOS Accessibility, then passed the hook scan.

### Launch and memory evidence

| Scenario | Kotlin median / p95 | Tauri median / p95 | Result |
|---|---:|---:|---|
| Sign-in click-to-interactive | 2,608.853 ms / 7,096.255 ms | 1,838.671 ms / 3,792.619 ms | 20/20 each; Tauri p95 46.6% faster |
| Sign-in idle RSS | 300.93 MiB / 307.16 MiB | 101.98 MiB / 102.50 MiB | 20/20 each; Tauri median 66.1% lower |
| Cached Dashboard | not measured | not measured | blocked: no shipping synthetic profile fixture |

The recorded sweep used 20 successful interleaved process-cold launches for
each app with the same five-second post-ready RSS delay. A preliminary 18/20
sweep was discarded because an app was interrupted during it; the recorded
rerun completed 20/20 for both products without launch, readiness or cleanup
failures. No filesystem cache purge or elevated tracing was used, so these are
normal process-cold launches on a shared development Mac, not power-isolated
lab measurements.

The cached Dashboard scenario remains missing by design. Neither production
entrypoint accepts fixture routing in a public bundle, and using real credentials
would violate the synthetic-data requirement. Slice 10 must provision a dedicated
synthetic installed profile/runner, reuse the F7 accessibility path, and collect
20 launches for both products without weakening the production bundle boundary.
