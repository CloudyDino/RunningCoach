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
npm test         # all browsers on macOS; --project=webkit for one
xvfb-run -a env LIBGL_ALWAYS_SOFTWARE=1 npm test  # all browsers on Linux
```

`WEB_TESTS_PORT` moves both local servers (production on it, the preview on the
next port) when the default 4173 and 4174 are taken, for instance by another
checkout: Playwright reuses a server already listening there, whatever it serves.
`RUNNINGCOACH_PRODUCTION_PORT` and `RUNNINGCOACH_PREVIEW_PORT` move each one alone and win over it.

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
| `production` | JS and both Wasm modules load from the subpath; `main()` runs under the CSP; the icon link is relative; the web app manifest loads under the CSP with its name, start URL, scope, the display documented under "Installed web app and sign-in", colours and 192, 512 and maskable icons, and the 180 px touch icon and both theme colours are there, with no web-app-capable tag; the policy's directives and no inline script |
| `compose` | Wasm, Skiko and the bundled `composeResources` fonts load from the subpath; nothing outside it; no CSP violation or error |
| `narrow` | 320, 375 and 768 px wide: screenshot attached, no page-level horizontal scroll, no control laid out beyond the viewport; signed in to the synthetic upstream at 768 px, the Calendar keeps its month grid |
| `framing` | Inside a cross-origin frame, `main()` stops before starting and the link opens the app in the top window |
| `service-worker` | Under a pass-through service worker the app does not install, `main()` stops before starting; a hostile worker could bypass this (Chromium and WebKit; Playwright cannot supply the worker in Firefox) |
| `server` | The local server answers malformed escapes with 400 and unknown paths with a fixed plain-text 404 |
| `generator-write` | Synthetic upstream: kilometre preview and write, confirmed replacement and exact deletions, stale review refusal, lost-response recovery, a picked non-applied plan Accept and move, and a picked plan with no browser record refusing its move as desktop does |
| `loose-calendar` | Synthetic upstream: start browser history, drag and save a calendar workout move, preview and cancel a swap, then preview and delete it |
| `suggestions-accept` | Synthetic upstream: accept a loose calendar workout suggestion and verify its event update |
| `keyboard` | Tab/Shift+Tab move a visible focus indicator; ⌘/ or Ctrl+/ opens the shortcut list and Esc closes it |
| `accessibility` | axe-core on Compose's accessibility DOM, failing on any violation outside a list of known gaps; roles and names exist |
| `phone` | Phone projects only. Sign-in, Dashboard, Calendar, Plan, Suggestions, the review sheet, the athlete sheet and Settings (opened from it): no control clipped (under 1 px across, or partly beyond the viewport's sides), and no touch target under 44 px beyond the project's allow-list in `tests/phone-targets/` (regenerate with `UPDATE_PHONE_TARGETS=1` when targets are fixed; the lists may only shrink, and are empty) |
| `phone-frame` | Phone projects only, by touch, synthetic upstream: four tabs in a bottom bar (a rail in the short landscape project) switch pages, with no Settings tab; the athlete avatar opens the sheet with Settings, Time off, the footer's links and the connection, and its Settings opens Settings; no footer on any page; the page keeps at least 85% of a 320×568 screen and 300 px of a landscape one's height; tapping Next month, Previous month and Refresh leaves no tooltip |
| `phone-calendar` | Phone projects only, by touch, synthetic upstream: the Calendar lists the month day by day with no month grid, today's week in view; a tap on a workout opens its sheet with Move to… and Delete workout in view, and ✕ closes it; Move to… opens the date picker, then the checked move with Save in view; the month, arrows and Today stay pinned while the agenda scrolls; a plan workout lifted by a long press, or moved from its sheet's Move to…, opens its checked move, and at a tablet's width the grid's chip does too; a picked plan with no browser record opens its workout with the move refused; nothing is written |
| `phone-pages` | Phone projects only, by touch, synthetic upstream: the Plan builder's Create only and Create and apply in view above the tabs without scrolling, its form folding; a suggestion's Reject and Apply side by side, whole touch targets 12 px or more apart, nothing written; the injury report's fields the full width |
| `phone-p0` | Phone projects only, by touch, synthetic upstream: a tap on an empty day opens its time-off editor; a long press then a drag across the agenda's days offers the range (Mark away, Injury, Cancel), and Injury opens its editor; a swipe over the days or a workout still scrolls; a workout lifted by a long press goes through the checked move; the review sheet's Apply and Cancel, and the date picker's OK, Cancel and every day, are whole inside the viewport |

The phone projects emulate touch: `phone-sm` (Chromium, 320×568), `phone`
(Chromium, 390×844), `phone-webkit` (WebKit with the iPhone 13 profile at
390×844), `phone-land` (Chromium, 844×390), all with `isMobile` and `hasTouch`,
and `phone-firefox` (Firefox at 390×844 with `hasTouch`; Firefox has no
`isMobile`). `tests/upstream.mjs` is the shared synthetic intervals.icu and
signed-in start; `tests/touch.mjs` holds the touch gestures Playwright has no API
for (a long press, a drag after it, a swipe): real touch input through the
DevTools protocol in Chromium, touch pointer events on Compose's canvas in WebKit
and Firefox.

On Linux, both Firefox projects run headed in a virtual X display, with Mesa's
software renderer selected. Headless Firefox on Linux does not create the
WebGL2 context Skiko needs, even when WebGL is force-enabled in Firefox
preferences. `xvfb-run` and Mesa are installed by Playwright's Linux
dependencies; the workflow sets up Xvfb and `LIBGL_ALWAYS_SOFTWARE=1` for the
browser checks.

Every other spec runs in Chromium, Firefox and WebKit (Playwright's Safari engine).
Checked on 7 December 2026 with Playwright 1.65.2: all pass on macOS.
Desktop Safari, Chrome and Firefox, mobile browsers, touch input and screen
readers still need manual checks.

`bootstrap.js` installs a small `requestAnimationFrame` wrapper before the
Kotlin/Wasm runtime loads. It gives WebKit a fresh callback object for every
registration, which works around iOS 27 failing to present Skiko's frames when
the engine dispatches Compose's reused callback directly. The production
Playwright spec guards both fresh callback identity and cancellation; recheck
iOS 27 and the preceding iOS release when changing Compose, Skiko or frame
scheduling. See `IOS27_WHITE_SCREEN.md` for the investigation and verification.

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
manifest-src 'self';
base-uri 'none'; form-action 'none'; object-src 'none'
```

- `manifest-src 'self'` lets the page load its web app manifest
  (`manifest.webmanifest`), which makes the app installable: name, start URL and
  scope `/RunningCoach/`, `minimal-ui` display (see "Installed web app and
  sign-in"), the dark ground as its theme and
  background colour, and 192 and 512 px icons plus a maskable 512 px one. The
  icons and the 180 px `apple-touch-icon` are rendered from `icons/icon.svg` and
  `icons/icon-maskable.svg` by `scripts/web-icons.sh`. There is no service worker
  and no offline cache; the `theme-color` meta tags follow the system's light or
  dark scheme.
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
  for glyphs missing from the bundled fonts. The app disables automatic fallback
  downloads and preloads browser-only symbol subsets from JetBrains Mono and
  Noto Sans. `BrowserFontCoverageTest` checks shared and browser source and
  text resources against every primary font plus these fallbacks. Arbitrary
  user or API text can still contain unsupported glyphs.
- The Noto Sans information symbol comes from the OFL-licensed
  [Google Fonts source](https://github.com/google/fonts/blob/2984c575fdce412ee02b2baaba67672b9a9434d8/ofl/notosans/NotoSans%5Bwdth%2Cwght%5D.ttf),
  instantiated at width 100 and weight 400, then subset to U+2139. The
  JetBrains Mono subset comes from the bundled regular font and covers
  U+2190, U+2192, U+2308–230B, U+2318, U+2713 and U+2715. Licences are
  bundled with the fonts.
- The read-only web app requests the full OAuth write scopes now to avoid a
  later reauthorization. This is an accepted risk: an exposed token can write
  even though this release cannot. API keys likewise have full access.
- Reading a missing plan-history database must not create one. Disconnect keeps
  existing safety history; the separately confirmed remove-all action deletes
  it, including unfinished-write recovery records, under the owner write lock.
- `'self'` and browser storage cover the whole GitHub Pages origin, not just
  `/RunningCoach/`. Review other content on the origin: same-origin scripts
  can access saved credentials and IndexedDB safety state and potentially
  interact with an open session. Credentials are session-only by default;
  "Remember me on this device" is opt-in, off by default and has no warning.
  Disconnect, sign-out or unticking removes the saved copy. A service worker may control
  paths within its permitted scope; a hostile worker serving the page can
  remove the startup check. `main()` refusing to start under a service worker
  (RunningCoach registers none) only catches a stale or unrelated one. A
  dedicated origin reduces shared-origin exposure (see SPEC.md).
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

## Installed web app and sign-in

The manifest's `display` is `minimal-ui`, so an installed app keeps the sign-in
round trip to intervals.icu in one browsing context. The `production` check
reads the value from this sentence and compares the built manifest with it.

Browser sign-in is OAuth with PKCE through a full-page redirect
(`BrowserOAuthRedirect`). The pending attempt (state, verifier, redirect URI and
start time, good for 10 minutes and used once) is kept in `sessionStorage`,
which belongs to one top-level browsing context. The callback must come back
to that context; anywhere else it finds no attempt and is refused with "This
sign-in response was already used or does not belong to this tab". That fails
safely, but sign-in can then never complete.

With `standalone`, intervals.icu lies outside the app's scope (`/RunningCoach/`):

- Chrome on Android (an installed WebAPK) shows an out-of-scope page in the
  app's own window under a toolbar with its address, and the redirect back
  into scope continues there, in the same context. Either display works.
- Safari on iOS and iPadOS has opened out-of-scope pages in the web app's
  in-app browser since 12.2. A redirect back into scope closes it and loads the
  callback in the standalone window; the in-app browser shares storage with
  that window, never with Safari. WebKit does not document whether the window's
  `sessionStorage` survives the hand-off, and a callback that lands in Safari
  cannot find the attempt.

`minimal-ui` keeps the app installable in Chrome (a window with back and
reload) with navigation staying in that window, as in a tab. WebKit does not
support `minimal-ui` and falls back to `browser`: a Home Screen icon opens a
Safari tab, which keeps its `sessionStorage` through the redirect like any tab.
So the page no longer carries `apple-mobile-web-app-capable` or
`mobile-web-app-capable`, which would open the icon standalone whatever the
manifest says.

Remaining risk: since iOS and iPadOS 26, any site added to the Home Screen
opens as a web app by default unless the user turns off "Open as Web App", and
the manifest cannot change that. There, sign-in relies on WebKit returning the
in-scope redirect to the window that started it. Before a release, sign in with
intervals.icu once from a Home Screen web app on a real iPhone; if it is
refused, sign in from a Safari tab or with an API key.

The attempt is not moved to `localStorage`: that would keep the verifier and
state past the tab, share them with every tab and with all of the GitHub Pages
origin, and still not reach a callback that lands in Safari, whose storage the
web app never shares. The CSP is unchanged: navigating to the authorize page
is not subject to it, and the token request is already in `connect-src`.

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
  `aria-selected` instead of `aria-checked`, and a selected button (a
  calendar chip, span bar or agenda row) gets `aria-selected`, which ARIA
  does not allow on a button, so screen readers ignore it there; those
  labels also end in "selected". axe's `aria-allowed-attr` known gap hides
  both. Tabs have no `tablist` parent.
  Scroll containers get `aria-orientation` without a role and cannot be
  focused.
- The mirror root is an `aria-live="polite"` region, which may make some
  screen readers announce unrelated updates.
- Forced-colours (high-contrast) modes do not restyle canvas-drawn content,
  so the app's own themes must provide sufficient contrast.
- The mirror sets no `aria-level`, so a `heading()` is level 2. The host
  pages carry a visually hidden `<h1>` naming the app, and page, card and
  section titles are the level-2 headings under it.
- A Compose `Dialog` is mirrored as `role="dialog"` with `aria-modal` and the
  page behind it `inert`, but with no name: `paneTitle` is not mirrored, and
  `dialog()` on the content only nests a second dialog. Each sheet and dialog
  sets its title as the pane title for desktop assistive technology, and its
  title is a heading inside it.

RunningCoach UI and page (fixable here):

- The selected `Segmented` option is exposed as `aria-disabled`.
- The Fitness chart is a described image with each day's values as text over
  it; the other charts, sparklines and the data table are still exposed as
  loose text, not as a described image or a table.
- The visible focus indicator is a subtle background change.
- The page has no `<main>` landmark. The app's `index.html` should place the
  Compose container in one.
- At 320 px the page header's context line is truncated with an ellipsis.

The `accessibility` spec lists these as known axe rule IDs. It fails on any
other rule and notes when a listed gap disappears.
