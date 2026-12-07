# Web release checks

Phase-4 release hardening for the Wasm build ([PLAN.md](PLAN.md), phase 4).
These checks are opt-in: `./gradlew build` does not run them and needs no
browser.

## Running

```sh
cd web-tests
npm ci
npx playwright install chromium firefox webkit   # once; add --with-deps on Linux
npm run build    # ./gradlew wasmJsBrowserDistribution wasmJsPreviewDistribution
npm test         # all browsers; --project=webkit for one
```

`.github/workflows/web-checks.yml` runs the same steps on `ubuntu-latest` for
pull requests and manual runs. It uploads the Playwright report, including the
narrow-screen screenshots, the axe results and the ARIA snapshot. It builds
and tests only; it never deploys.

`web-tests/serve.mjs` is a dependency-free static server. It serves a
distribution only under `/RunningCoach/`, as GitHub Pages will, and returns 404
for anything else. With `--csp-from`, it also sends the production page's CSP
as a header (see below).

## Targets

The production `index.html` is still a placeholder: its `main()` initializes
time zones and logs a line, but does not draw Compose. Until it does, the
development preview (`wasmJsPreviewDistribution`) stands in for the app. It
draws the shared theme and components with the bundled fonts, under the same
subpath and the production CSP, sent as a header. The preview has its own
inline import map and style, so their hashes are added to the header; the app
has neither. When the app draws Compose, retarget `compose`, `narrow`,
`keyboard` and `accessibility` specs at the production page. The text they
look for (the shortcut list) comes from the shared UI.

| Spec | Checks |
|---|---|
| `production` | JS and both Wasm modules load from the subpath; `main()` runs under the CSP; the icon link is relative; the policy's directives and no inline script |
| `compose` | Wasm, Skiko and the bundled `composeResources` fonts load from the subpath; nothing outside it; no CSP violation or error |
| `narrow` | 320, 375 and 768 px wide: screenshot attached, no page-level horizontal scroll, no control laid out beyond the viewport |
| `framing` | Inside a cross-origin frame, `main()` stops before starting and the link opens the app in the top window |
| `service-worker` | Under a pass-through service worker the app does not install, `main()` stops before starting; a hostile worker could bypass this (Chromium and WebKit; Playwright cannot supply the worker in Firefox) |
| `server` | The local server answers malformed escapes with 400 and unknown paths with a fixed plain-text 404 |
| `keyboard` | Tab/Shift+Tab move a visible focus indicator; ⌘/ or Ctrl+/ opens the shortcut list and Esc closes it |
| `accessibility` | axe-core on Compose's accessibility DOM, failing on any violation outside a list of known gaps; roles and names exist |

Every spec runs in Chromium, Firefox and WebKit (Playwright's Safari engine).
Checked on 7 December 2026 with Playwright 1.65.2: all pass on macOS.
Desktop Safari, Chrome and Firefox, mobile browsers, touch input and screen
readers still need manual checks.

## Pages subpath

Every resource resolves relative to the page. The webpack bundle locates its
Wasm modules from its own script URL, the preview's ES modules use relative
imports, and Compose fetches `composeResources/...` relative to the document.
Under `/RunningCoach/`, no request leaves the subpath. The only absolute-path
assumption found was the browser's default `/favicon.ico`. The production
page now links its icon relatively.

## Content-Security-Policy

GitHub Pages cannot set response headers, so the policy is a `<meta>` tag in
`src/wasmJsMain/resources/index.html`:

```text
default-src 'none';
script-src 'self' 'wasm-unsafe-eval';
connect-src 'self' https://intervals.icu;
img-src 'self';
style-src 'self' 'sha256-Hm/tualSbYtFIS/krGDX1T6/lqsNMaVM5uCgDTlC8o4=';
base-uri 'none'; form-action 'none'; object-src 'none'
```

- `'wasm-unsafe-eval'` is required: without it, every browser refuses to
  compile the app's Wasm. It allows Wasm compilation only, not JavaScript
  `eval`. The bundle has no inline script, and `'unsafe-eval'` is not needed.
  Emscripten's `eval` for dynamically linked side modules in Skiko's glue is
  never reached.
- `connect-src` covers fetching the Wasm modules and Compose resources
  (`'self'`) and the API (`https://intervals.icu`). The OAuth token endpoint
  (`https://intervals.icu/api/oauth/token`) is covered. Navigating to the
  authorization page is not restricted by CSP. If the sign-in work needs
  another host, add it here.
- The `style-src` hash allows exactly one stylesheet: the one Compose 1.13
  injects into its canvas host's shadow root. A Compose upgrade that changes
  that stylesheet makes the `compose` check fail with a `style-src-elem`
  violation. Then take the new hash from the browser's error or the
  violation message, and update it here and in `index.html`. The policy does
  not use `'unsafe-inline'`.
- `ComposeViewport` defaults `fontFallbackUrl` to `https://fonts.gstatic.com/s/`
  for glyphs missing from the bundled fonts. The policy blocks it, so no
  third-party request is made; such glyphs render as missing. The current UI
  makes no such request. Setting the fallback URL to the bundled fonts belongs
  with the app's `ComposeViewport` setup.
- `'self'` means the whole GitHub Pages origin, which every Pages site of the
  account shares, not just `/RunningCoach/`. Storage and service-worker
  scope are shared the same way. The mitigation is to keep Pages off for the
  account's other project sites and keep its user site trusted and
  script-free. Credentials are session-only unless the user ticks
  "Remember me on this device", a plain checkbox that is off by default.
  Only a script-free origin protects against a hostile service worker: a
  worker that controls the page serves the page, so it can remove any check
  in it. `main()` refusing to start under a service worker (RunningCoach
  registers none) only catches a stale or unrelated one. Residual risk: anything that does run on the origin can read opt-in
  credentials and IndexedDB safety state. A custom domain would remove it
  (see SPEC.md).
- A `<meta>` policy cannot set `frame-ancestors`, `report-to` or
  `sandbox`, and Pages sends no `X-Frame-Options`, so the browser does not
  refuse to frame the page. Instead, `main()` checks
  `window.top !== window.self` before anything else runs. If the page is
  framed, it does not start and shows a link that opens it in its own tab.
  Accepted remaining risk: the framed page's static HTML and scripts still
  load, and a framing page can show it, but it never reads credentials,
  storage or the API. The page also sets
  `<meta name="referrer" content="no-referrer">`.
- Playwright's own ARIA snapshot injects a style that WebKit reports as a
  violation. The checks collect violations before taking one.

## Time zones

The browser does not use the platform time-zone database. kotlinx-datetime
reads the packed tzdb that `@js-joda/timezone` installs into
`ZoneRulesProvider.getTzdbData()`; it uses js-joda for nothing else. The
timezone package is 3.2.1 (IANA 2026f, the latest IANA release on 7 December
2026). `@js-joda/core` is 6.3.2, which satisfies the timezone package's peer
dependency, instead of the 3.2.0 declared by kotlinx-datetime 0.8.0.

`TimeZoneDataTest` is a Wasm test: `./gradlew build` runs it on Node, and the
browser tests run it in Chrome. It requires at least 2026f and checks
every IANA change to future timestamps since 2025b. Those changes affect
Vancouver, Edmonton, Inuvik, Winnipeg, Casablanca, Havana and Chisinau. All
seven tests fail on the previous 2.23.0 package. The JVM desktop app uses the
database of the bundled JDK instead.

The full database is 733 KB minified, but only 35 KB gzipped. That is about 1% of the
3.3 MB gzipped page, and Skiko's Wasm module accounts for 3.0 MB of the page.
The package's 60-year subset would save about 22 KB gzipped. It would make
older and far-future dates silently use the wrong offsets. The full data is
kept. To update the data: bump `js-joda-timezone` in `gradle/libs.versions.toml`, run
`./gradlew kotlinWasmUpgradeYarnLock`, and add a test for each new change to
future timestamps in the IANA NEWS file.

## Accessibility assessment (Compose Multiplatform 1.13)

Compose for web mirrors the semantics tree into hidden, absolutely positioned
DOM nodes under `#cmp_a11y_root`, in the canvas host's shadow root. Roles map
to ARIA, including button, tab, radio, textbox, progressbar and heading;
content descriptions become `aria-label`; text fields are `contenteditable`.
Assistive technology can therefore read the page. Playwright's role queries
and axe-core work on it in all three engines. Concrete gaps follow.

Framework (Compose web), not fixable in RunningCoach:

- DOM focus stays on the `<canvas>`; Compose draws focus itself. Mirror nodes
  have no `tabindex` and the canvas sets no `aria-activedescendant`, so a
  screen reader is not told where keyboard focus is. This is the most serious
  gap for keyboard and screen-reader users.
- The canvas carries `role="generic"` with `tabindex="0"`. Radio buttons use
  `aria-selected` instead of `aria-checked`. Tabs have no `tablist` parent.
  Scroll containers get `aria-orientation` without a role and cannot be
  focused.
- The mirror root is an `aria-live="polite"` region, which may make some
  screen readers announce unrelated updates.
- Forced-colours (high-contrast) modes do not restyle canvas-drawn content,
  so the app's own themes must provide sufficient contrast.

RunningCoach UI and page (fixable here):

- Field labels are separate text, so text fields are named by their
  placeholder or not at all (for example, "Goal time").
- The busy spinner's progress bar has no name.
- Page titles lack `heading()` semantics, so there is no heading structure.
- The selected `Segmented` option is exposed as `aria-disabled`.
- Charts, sparklines and the data table are exposed as loose text, not as a
  described image or a table.
- The visible focus indicator is a subtle background change.
- The page has no `<main>` landmark. The app's `index.html` should place the
  Compose container in one.
- At 320 px the page header's context line is truncated with an ellipsis.

The `accessibility` spec lists these as known axe rule IDs. It fails on any
other rule and notes when a listed gap disappears.
