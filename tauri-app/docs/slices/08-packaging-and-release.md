# 08 — Desktop packaging and release

## Goal & user-visible scope

Ship RunningCoach as a signed, notarized macOS DMG first, then as signed Windows installers and Linux packages. Validate the Tauri updater and recovery before public release. The first launch starts with fresh desktop preferences and sign-in; local builds require no paid credentials. This slice does not turn on any screen.

## Kotlin sources to port

- Root `.github/workflows/release.yml:1–93` tests Java 21/Gradle, requires tag/version parity, builds Apple Silicon DMG, Windows MSI and Linux DEB on their respective runners, and publishes unsigned assets (including clobbering existing assets). Preserve the build gate and OS matrix, not the unsigned-public or overwrite behavior.
- `scripts/install-macos.sh:7–37` chooses `/Applications` or `~/Applications`, tries to quit the running binary, then replaces it using `ditto` and clears quarantine. It is an oracle-build local helper, not a shipping install/update path. The signed path is mount DMG → drag/install → launch normally and must not require clearing quarantine.

## Rust work

Wire the updater in the native shell, not in `domain` or the Wasm bridge. Reuse 00/01's Tauri-owned app-data and OS credential stores; the release must use a distinct preference location and credential namespace without reading the Kotlin app's store. A locked/unavailable native credential store stays an explicit sign-in error, never a plaintext fallback.

## Platform adapters

- **macOS:** keep `com.cloudydino.runningcoach` in `tauri.conf.json`; use Apple Silicon first, add Intel/universal only after support is confirmed and measured separately. Generate from `icons/icon.svg` (review Kotlin `.icns`, `.ico`, PNG vs the scaffold bundles); check Finder, Dock, taskbar, Start menu and desktop menu. Rehearse updates using the final bundle identity and a test feed/profile; an internal build with a different bundle ID does not prove a stable in-place update.
- **Maintainer setup:** enroll in Apple Developer Program (typically US$99/year; confirm local price/taxes), obtain Developer ID Application certificate/private key (DMG path, not App Store distribution), configure CI-protected cert import into an ephemeral keychain and a supported notary credential (App Store Connect API key, or Apple ID app-specific password with Team ID). Restrict to release maintainers; notarize distribution, staple, verify the app and downloaded DMG with `codesign`, `spctl` and `xcrun stapler validate`; retain only redacted logs. Use hardened runtime and minimal entitlements, documented in [Tauri's macOS signing guide](https://v2.tauri.app/distribute/sign/macos/). `npm run tauri -w runningcoach-desktop -- dev` and debug bundling remain local, no credentials or updater feed; use `--no-sign` if required by the pinned CLI. Never publish those builds.
- **Windows second:** use native runner, MSI first (NSIS only if needed for supported update behavior), WebView2 dependency/offline behavior, Credential Manager and install/upgrade/uninstall coverage. Owner purchases or enables a trusted Authenticode signing service/certificate if available for their identity/region (vendor pricing, identity checks and timestamps; no fixed cost assumed). Test signed clean-machine install; no unsigned fallback in the public channel. **Linux third:** test supported webkit2gtk distributions, DEB first; AppImage if self-update is required, with desktop integration and Secret Service present/missing/locked tests. DEB upgrades via package manager/manual signed release download, not in-app file replacement. Document minimum OS/distro versions and checksums/provenance.
- Use the Tauri 2 updater with a bundled public key only and per-channel signed artifacts/manifest. Store private signing key and password in protected release environment secrets plus owner-controlled offline backup; separate updater keys from OS code-signing keys and dev/test from stable. Generate and verify signatures with supported tooling, never log or commit any private material. Check/install only with consent and when no operations are pending; reject missing, wrong-platform or bad signatures, retain current app on failure. Prefer native plugin ownership or minimal main-window check/install capability, no general network/filesystem/secret access. Keep last known good installers. Pause pointing the channel at a bad release, ship a higher-version signed fix from known-good code, or guide an authenticated manual downgrade after journal reconciliation; clients normally won't auto-downgrade. Rehearse key rotation via a trusted transition release; for compromised or lost keys freeze updates and document signed manual reinstall/re-enrollment if old clients cannot trust the new key.
- Expose updater status through a narrow desktop-only adapter/capability rather than changing the shared `Services` interface. Sign-in/preferences members stay owned by 01/07. No Wasm exports, IndexedDB, or web updater in this slice.

## Stubs replaced

None individually; test the production entrypoint after 00–07 remove their `UI_STUBS.md` rows. The desktop bundle must not inject `StubServices`, fixture routing or an unrestricted IPC capability.

## Write safety

Disable updater install/relaunch while a Tauri write is in flight or pending. An installer or downgrade must not clear, reinterpret or retry an uncertain upstream write. Rehearse Tauri-to-Tauri upgrade/rollback with synthetic data and refuse downgrades that cannot safely read the current Tauri profile. If no compatible release exists, stop publication and ship a signed forward fix.

## Tests & parity gates

- Exercise clean install/launch and sign-in, upgrade between two Tauri test builds, cancel, interrupted download/install, bad signature, wrong platform, feed unavailable, restore and rollback on each supported package/webview; no mutation on refusal. Verify the signed app uses its own storage and does not expose credential material through the renderer.
- Compare pinned Kotlin JVM build and release-optimized Tauri from matching product state on the same clean Apple Silicon machine/OS. Record compressed DMG, installed `.app` byte size, idle RSS and click-to-interactive Sign-in/cached Dashboard (synthetic data, no network delay); 20 cold launches per app and scenario, save median/p95 and traces. Approx. 119 MB is a working Kotlin estimate, not an observed DMG/installed measurement; establish both baselines before making claims. Proposed gates: Tauri DMG and installed app each ≤50% of same-format Kotlin baseline and p95 startup no worse than Kotlin (goal ≥30% faster); track Windows/Linux separately; any exception needs maintainer sign-off before promotion.
- Done when signed macOS release and update/rollback are proven, Windows/Linux packaging and supported installed critical paths pass, and the release can be promoted without reviving an unsigned or mutable stable channel.

## Dependencies & order

Start unsigned packaging/icons and the measurement harness once 00's toolchain/build setup lands, in parallel with 09 and QA. Test signed candidates after 01 and applicable screen slices using a distinct prerelease tag namespace (e.g. `desktop-vX.Y.Z-beta.N`, not Kotlin `v*`), pinned tools/dependencies, and a read-only build job. Build once per target, exercise the resulting artifacts, generate checksums/feed from those exact bytes, use a protected publish job with `contents: write` only there, immutable version artifacts, release concurrency and manual approval. Replace Kotlin's shipping `release.yml` at slice 10 cutover. Verify the release workflow from the promoted workspace root before publishing; the final Kotlin oracle remains only in Git history, not in the updater's fallback channel.

## Risks & open questions

Apple enrollment and Windows signing lead times are external. Start setup early. Confirm WebView2/WebKitGTK and updater package support with the pinned release CLI. Rehearse rollback and recovery with signed Tauri candidates before changing the public feed.

## Effort

**23–37 agent-hours** excluding paid enrollment, certificate lead time, and human acceptance: A macOS local bundles, icons and metrics (8–12); B protected signing, updater and rollback (8–13); C Windows/Linux matrix, installers and smoke (7–12). Each batch produces local or CI artifacts before public publication.

## Agent kickoff prompt

> From your local clone of `CloudyDino/RunningCoach`, create a dedicated worktree at the coordinator-provided `tauri-migration` integration commit with the listed batches landed. Run all implementation commands there, not in the shared checkout. For 08 batch A, use the toolchain/build setup from 00 and implement only the local unsigned macOS DMG/app, canonical icons, and reproducible Kotlin-vs-Tauri release measurement harness. Read `.github/workflows/release.yml`, `scripts/install-macos.sh`, `icons/` and `tauri-app/apps/desktop/src-tauri/tauri.conf.json`. Do not change Kotlin publication, add updater keys or publish. From `tauri-app/` run `npm ci`, `npm run check`, and `(cd apps/desktop && npx tauri build --debug)`; build the unsigned release DMG using the pinned CLI and inspect the app. In a separate detached worktree at the pinned Kotlin oracle SHA (not the integration commit), run `./gradlew packageReleaseDmg` for measurements on the same Mac. Report missing evidence explicitly. Synthetic data only, no private strings or secrets. Commit passing changes with explicit message `Prepare local Tauri macOS packaging` and trailer `Co-authored-by: Copilot App <223556219+Copilot@users.noreply.github.com>`; never push.
