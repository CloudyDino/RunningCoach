# iOS 27 white screen — root cause and shipped fix (issue #17)

Status: the WebKit 27 frame-dispatch regression is isolated and the verified `requestAnimationFrame`
workaround is shipped in `bootstrap.js`. Filing the standalone WebKit bug report remains open follow-up work.

## Symptom

The published web app shows a blank white page in iOS 27.2 Safari and in the home-screen app, while the
same build renders on iOS 26.4. Reproduced locally on the simulator pair used for this investigation:

| Device (simulator) | OS | Result |
|---|---|---|
| RC-WhiteScreen-iOS27 (iPhone Duo class) | iOS 27.2 (Safari 604.1 / WebKit 605.1.15) | White page |
| RC-WhiteScreen-iOS26 | iOS 26.4 | Renders (sign-in screen) |

Reproduction steps:

1. Build the distribution: `./gradlew wasmJsBrowserDistribution` (output `build/dist/wasmJs/productionExecutable`).
2. Serve it under the Pages subpath: `node web-tests/serve.mjs build/dist/wasmJs/productionExecutable 4173`.
3. Boot both simulators and open `http://127.0.0.1:4173/RunningCoach/` in each:
   `xcrun simctl boot <udid> && xcrun simctl openurl <udid> http://127.0.0.1:4173/RunningCoach/`.
4. Screenshot with `xcrun simctl io <udid> screenshot out.png`.

## What was measured

An instrumented copy of the distribution (a pre-load script plus a log channel) was loaded on both
simulators. Observations, iOS 27.2 vs iOS 26.4:

- **No errors of any kind on either OS.** No `window.error`, no unhandled rejections, no console errors;
  the startup guards (frame, service worker, Wasm GC probe) all pass.
- **Both wasm modules instantiate** on both OSes (`instantiateStreaming` OK for the app module and for
  `skiko.wasm`); neither module fails validation.
- **The canvas is created and attached** on both OSes (1170×2097 backing store, 390×699 CSS px), inside the
  closed shadow root of the `compose-component` element; the accessibility-mirror DOM is present on both.
- **WebGL behaves identically on both OSes**: 3 clears and 18 draws (instanced and non-instanced triangles
  and strips) in the first frames, then the loop goes idle. The GL command stream is not where the OSes diverge.
- **The frame-loop callback is one captured arrow function** (`t=>a(e,t)` in `RunningCoach.js`) that the app
  re-registers as the *same object* on every frame (verified with a `WeakSet` across registrations).
- **The divergence is in dispatch, not in the work**: on iOS 27.2 the frames the engine dispatches through
  `requestAnimationFrame` never reach the screen, although the same frames issue the same GL commands.
  When the very same callback is invoked from user JavaScript instead — either wrapped in a fresh closure
  inside a `requestAnimationFrame` shim, or dispatched from a `setTimeout` — the full UI renders.
  On iOS 26.4 every variant renders.

Bisect of the shim (iOS 27.2):

| Pre-load shim | iOS 27.2 | iOS 26.4 |
|---|---|---|
| none (stock page) | white | renders |
| `requestAnimationFrame = cb => native(cb)` (pass-through) | white | renders |
| `requestAnimationFrame = cb => native(t => cb(t))` (fresh closure) | **renders** | renders |
| `requestAnimationFrame = cb => { setTimeout(() => cb(performance.now()), 16); }` | **renders** | renders |
| counter-only wrapper, same callback object | white | renders |

Minimal probes that do **not** reproduce on iOS 27.2 (all fine on both OSes), which narrows the engine's
search space for a bug report:

- A loop that re-registers the same function object from inside itself (arrow and named forms).
- A loop whose callback is an exported (wasm-origin) function object.
- A WebGL canvas cleared from inside an engine-dispatched `requestAnimationFrame` callback.
- A wasm export called from the callback, which calls back into JS that clears the canvas.
- The same canvas-inside-rAF test with the canvas inside a closed shadow root.

## Ruled out

- Viewport, CSS, CSP, headers, service worker, storage guards: identical on both OSes, no errors.
- Wasm GC support and module validity: both modules validate and instantiate on iOS 27.2.
- The issue's hypothesis that JSC 27 miscompiles `skiko.wasm`: `skiko.wasm` instantiates and issues the
  same GL command stream on both OSes; the wasm side is not what diverges.
- Canvas attachment or DOM topology: identical on both OSes (closed shadow root on both).
- Exceptions or traps: none observed under any variant, including the pass-through wrapper that reproduces
  the white page.

## Root cause

A WebKit 27 regression in the `requestAnimationFrame` frame path: canvas content produced inside a callback
that the engine dispatches — here the Compose Multiplatform/Skiko frame-loop callback, a captured arrow
function bridging through the Kotlin/Wasm JS interop — is not composited to the screen on iOS 27.2, while
the identical work dispatched from user JavaScript is. iOS 26.4 composites both. The app's frame loop
therefore appears to run (GL commands execute) but never presents, leaving the canvas at its initial blank
state: the white page.

The exact engine-internal trigger is not pinned down: every minimal JS/wasm/canvas/shadow-root combination
above renders correctly on iOS 27.2, so the fault needs the app's specific callback/interop shape
(a captured arrow function crossing the Kotlin/Wasm import boundary). That combination is the starting
point for a WebKit bug report; a standalone minimal reproduction is still open work.

## Fix options

1. **Pre-load a `requestAnimationFrame` shim (shipped; verified on both simulators).**
   In `src/wasmJsMain/resources/bootstrap.js`, before `RunningCoach.js` is appended, wrap every callback so
   the engine never dispatches the app's own function object:

   ```js
   // WebKit 27 (iOS 27) never presents frames drawn inside a callback it dispatches itself
   // (issue #17); handing it a fresh closure instead restores presentation. See
   // docs/web-app/IOS27_WHITE_SCREEN.md.
   const nativeRequestAnimationFrame = window.requestAnimationFrame.bind(window);
   window.requestAnimationFrame = (callback) => nativeRequestAnimationFrame((timestamp) => callback(timestamp));
   ```

   Notes:
   - The returned handle still comes from the native call, so `cancelAnimationFrame` keeps working.
     The production Playwright spec records the function passed to the engine and verifies that it is a fresh
     closure for each registration and that cancelling both returned handles prevents either callback from firing.
   - Per spec, registering a callback that is already pending is dropped by identity; the shim makes every
     registration distinct. The app re-registers only after a frame fires, so no duplicate frames are
     expected, but the `web-tests` browser suite should be run before shipping to confirm.
   - Verified: without the shim, iOS 27.2 renders white while iOS 26.4 renders the sign-in page. With the shim,
     both iOS 27.2 and iOS 26.4 render the sign-in page.
   - The `setTimeout` dispatch variant also renders on iOS 27.2 but loses frame pacing and vsync alignment,
     so it is not recommended.

2. **Report to WebKit.** File against WebKit 27.2 / JSC with the observation matrix above: engine-dispatched
   Compose frame callbacks draw but never present; user-JS-dispatched identical callbacks present; all
   minimal probes (same-object loops, wasm-origin callbacks, wasm-bridged canvas clears, closed-shadow-root
   canvases) are unaffected. The app's captured-arrow-callback crossing the Kotlin/Wasm import boundary is
   the distinguishing ingredient to include.

3. **Track upstream Compose Multiplatform / Skiko.** If their wasm-JS frame scheduling changes (for example
   by not reusing a single callback object, or by guarding its own dispatch), the shim can be dropped.
   Re-test on an iOS 27 simulator after any Compose/Skiko upgrade.

4. **Rejected alternatives.** UA sniffing for "iOS 27" is fragile and the home-screen app shares the same
   engine, so it would need the same exception path anyway; swapping the renderer is out of scope for this
   regression.

## Shipping verification

- A production distribution built from the unmodified bootstrap rendered white on the iOS 27.2 simulator and
  rendered the sign-in page on iOS 26.4.
- The same distribution with the fresh-closure shim rendered the sign-in page on both simulators.
- The final distribution built from the shipped `bootstrap.js` rendered the sign-in page on both simulators.
- All 303 local Playwright tests passed in Chromium, Firefox, WebKit and the phone projects.
- `bootstrap.js` is an external script permitted by the existing `script-src 'self' 'wasm-unsafe-eval'`
  policy. No inline script, CSP hash or nonce is required.
- One sign-in from a real iPhone home-screen app remains in the manual-checks issue (#18).

## Open WebKit follow-up

File a WebKit 27.2 / JSC report with the observation matrix above. The report should explain that the
app's captured-arrow callback crosses the Kotlin/Wasm import boundary, canvas work executes on both iOS
versions, and only the engine-dispatched frames fail to composite on 27.2. Include the fresh-closure
workaround and note that the existing minimal JS/wasm/canvas/shadow-root probes still render correctly, so
the standalone reproduction needs the app's callback/interop shape.