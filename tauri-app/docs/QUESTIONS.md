# Open questions for the repo owner

Saved for the end, per the owner's instruction ("you won't have access to me so just save all your questions
for the end"). Each is a decision or clarification that would change the migration's shape.

---

## 1. Domain core language — confirm Rust?

You asked which domain core language is preferred and which is better for speed, maintainability, and
testing. **I chose Rust**, per issue #22's recommendation (Option C). The reasoning:

- **Speed** — the plan generator's search loops and the verifier's per-week checks are native-speed in Rust;
  a TypeScript domain would be slower and would need a Rust shell anyway for the Tauri side.
- **Maintainability** — typed invariants (sealed interfaces, exhaustive `when`s) map to Rust enums and
  exhaustive matches; TypeScript lacks both and would lean on runtime checks. One implementation serves
  desktop (Tauri) and web (Wasm) instead of two.
- **Testing** — deterministic float behaviour can be differentially tested against the JVM oracle (already
  done for decimal formatting: 10,072 doubles, bit-exact). Rust's `#[cfg(test)]` mirrors the Kotlin
  `commonTest` cases one-to-one.

The cost — a second language and an FFI boundary — is accepted; the TypeScript side stays thin (presentation
+ commands). **If you'd prefer a TypeScript-only domain** (simpler toolchain, one language, but slower and
duplicating logic across native/web), say so and I'll restructure before more is ported.

## 2. Wasm/web target — resolved

The first native-and-web vertical slice is now implemented: `crates/wasm-core` uses `wasm-bindgen`,
and CI runs the Wasm package under Node. Both Svelte apps now use the same synthetic `Services` adapter.
The web build and its browser coverage deliberately do not load Wasm; the adapter will be wired separately.

## 3. Port order — generator next, or rules/verifier first?

The plan generator (`PlanGenerator.kt`, 2,126 lines + builders) is the largest remaining piece and the heart
of the app. The rules engine and verifier depend on it. I'd port **generator → validator → rules →
verifier** next. Confirm, or tell me if you'd rather land the rules/verifier first against a stubbed
generator.

## 4. Kotlin app — keep as oracle, or retire after parity?

The strangler pattern keeps `../app` as the behavioural oracle until the Rust domain reaches parity. Should
it stay in the repo indefinitely (for differential testing), or be deleted once parity is reached? (I'd keep
it until the golden-fixture harness is green, then archive it.)

## 5. Branding and identifiers

I used `productName: "RunningCoach"` and `identifier: "com.runningcoach.desktop"`. Confirm, or give me the
real bundle identifier and product name. Also: do you have icon/branding assets, or should I generate a
placeholder set before bundling?

## 6. intervals.icu access — network or local-only?

Should the Tauri app call the intervals.icu API directly (network, OAuth), or stay local-only for now and
read from exported files? This affects whether I port the `data/` + `oauth/` layers next or defer them.

## 7. Tauri command surface — narrow or broad?

I've exposed a narrow, honest slice (VDOT, zones, decimal formatting, distance band, plan weeks, pace,
duration). Would you prefer the commands to mirror the Kotlin app's full use-case surface (generate plan,
validate, verify, realign) as each piece lands, or keep them minimal until the UI is designed?

## 8. Parity harness — golden fixtures, proptest, Playwright

Issue #22 describes a parity harness (golden fixtures from the Kotlin app, proptest suites, Playwright
end-to-end). Should I build the golden-fixture harness now (it needs the Kotlin app to emit reference plans),
or wait until the generator is ported? (I'd wait — the harness is only meaningful once there's a generator.)

## 9. Stubbed frontend distribution

The migration builds currently open a synthetic athlete so the main flows can be tried without
credentials. Keep them marked as preview builds; remove stub mounting when the real service is
available. If a standalone demo is still useful then, decide how to expose it separately from sign-in.