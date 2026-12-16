# RunningCoach

A Compose Desktop (Kotlin/JVM) app that connects to [intervals.icu](https://intervals.icu), shows your
training dashboard and calendar, generates Daniels or Norwegian Singles plans, and suggests rule-based
plan adjustments that you can accept or reject.

Download the installers for macOS (Apple Silicon), Windows and Linux from the
[latest release](https://github.com/CloudyDino/RunningCoach/releases/latest).
The [web app](https://cloudydino.github.io/RunningCoach/) runs the same app in the browser, built from the same
Compose Multiplatform code as the desktop app. Both boot one shared shell and the same Dashboard, Calendar, Plan,
Suggestions and Settings screens; platform files provide only storage, credentials, recovery, chrome and other device
services.

![Dashboard: race countdown, weekly running distance, today's workout, readiness, suggestions and fitness](docs/screenshots/dashboard.png)

| Plan builder | Suggestions |
|---|---|
| ![Plan builder with a Base building preview and its checks](docs/screenshots/plan-builder.png) | ![Suggestions grouped by kind, each with Review](docs/screenshots/suggestions.png) |
| **Calendar: moving a workout** | **Calendar: adding time off** |
| ![Moving a workout on the calendar with its rule check](docs/screenshots/calendar-move.png) | ![Adding a holiday from the calendar](docs/screenshots/calendar-time-off.png) |

The screenshots use made-up athletes.

## Features

- **Dashboard and calendar**: the season to race day as a phase ribbon, this week's running, recent weeks split into
  easy and harder running, today's workout as a zone profile, readiness from HRV, resting heart rate and sleep against
  your normal range, and a month calendar of the applied plan with each workout's steps. Away periods are shaded hatched, Limited days name their cap, and sick, injured or
  holiday events you can still train through are shaded lighter.
- **Fitness**: the Dashboard leads with intervals.icu's own Form and its zone, and charts Fitness and Fatigue 6 weeks
  back and 2 ahead.
- **Plan types**: the **Plan** screen builds four kinds of plan with the Daniels or Norwegian Singles method:
  - **Race**: builds to a peak, then tapers to race day over a taper set by the race distance: Daniels tapers a 5K or
    10K in race week, keeping one threshold session, a 15K or half over two weeks and a marathon over three; Singles
    runs Copeland's race weeks (a 5K as one of the week's sub-threshold days, a 10K or half with its sharpener), and a
    marathon peaking at 8 hours a week or more tapers a week more.
  - **Base building**: 10 weeks by default (6–30), building to a target weekly volume with mostly easy running.
  - **Maintenance**: 16 weeks in 4-week blocks, held at your current weekly volume.
  - **Post-race recovery**: easy running sized by the race you ran. After an applied race plan's race it is
    preselected, otherwise it starts from your most recent race on record, and as the recovery ends the form offers
    Maintenance or Base building.
- **Down weeks**: off by default, as neither Daniels nor Norwegian Singles schedules them. The plan form's **Down
  weeks** select can add a lighter week, about 20% less with no hard session, every 4th, 5th or 6th week. Plans of 8
  weeks or fewer have none, and none falls on the peak or taper.
- **Time off and training availability**: in the **Calendar**, click a day, or drag across days, to add being sick,
  injured or on holiday: choose the type, Unavailable, Limited (with an optional cap of up to 600 minutes a day) or
  Available, and an optional note. It is written to intervals.icu as a SICK, INJURED or HOLIDAY event, read back, and
  shown on the dates intervals.icu saved; if those differ from the ones you chose, the editor stays open and says so.
  Click a span to edit or delete it, whoever added it; one with sport limits set in intervals.icu is edited there.
  Dragging a workout still moves it. Until manual check M5 (docs/DOMAIN.md) has passed, check a multi-day entry in
  intervals.icu before relying on it. SICK, INJURED and HOLIDAY events count as Unavailable, Limited or Available, and
  your weekday availability sets the plan form's default run days. Plans skip away days, keep Limited days easy and
  within their cap, and return gradually after a longer break. On a plan already applied, **Suggestions** shows an Away
  card per stretch and Limited cards for workouts on Limited days, and every change made in the app updates them.
- **Realignment**: after a layoff, **Suggestions** offers a Realign card, and the **Plan** screen's **Realign** action
  opens the same card for a Race, Base building or Maintenance plan. A race plan keeps its race (you can move its
  date), returns from the time away first and is rebuilt to it; a Base or Maintenance plan is rebuilt from today or
  moved later by whole weeks. The card says how many planned workouts Apply replaces; Apply writes a new plan folder
  from today and applies it; if you've already run today, today's workout stays and the new plan starts tomorrow.
- **Replacing a plan**: applying a new plan from the **Plan** screen in place of the applied one asks first in a review
  that says what it adds and how many of the old plan's planned workouts will be deleted. An Away or Realign card shows
  its changes and that count on the card itself, and its **Apply** writes at once; if your calendar changed since the
  card was shown, nothing is written and the card shows the new count to check before you Apply again. Once the new plan is
  applied, those workouts from today on are deleted from intervals.icu; if you've already run today, today's workout
  stays. Besides **Delete workout** below and a sick, injured or holiday entry you delete yourself, that is all
  RunningCoach deletes: earlier workouts, completed activities, races, notes, sick, injured and holiday days, and other
  plans' workouts stay, as do the old plan's folder and its
  workouts in your library. When the athlete's time zone is unknown to intervals.icu nothing is deleted, and the review or card says so.
- **Moving workouts**: in the **Calendar**, open a planned workout of the selected plan and choose **Move to…**, or
  drag its chip onto another day. Dropping it on a day that holds another workout of the plan swaps the two. A preview
  lists the dates, each affected week's volume before and after, anything that blocks the move (a past date, a day
  outside the plan, the race or another race day) and any training rule it breaks; to save a move that breaks one, tick
  **Accept deviation** and give a reason, which is kept with the workout and stops the same suggestion coming back. The
  workout and its calendar event are changed in place, never re-applied, and read back to check.
- **Deleting workouts**: in the **Calendar**, open a planned workout of the applied plan, dated today or later, and
  choose **Delete workout**. The check shows the week's volume with and without it and any training rule its absence
  breaks, then asks once: it deletes the workout from your calendar and from the plan, and can't be undone. The race,
  past workouts (they stay missed) and today's workout once you've run today can't be deleted. If the plan folder's
  copy can't be removed, the calendar lists it with **Retry**. If RunningCoach can't tell whether a delete went through
  (intervals.icu out of reach), the workout stays in the plan and the calendar offers **Check again**.
- **Calendar workouts that aren't part of a plan** (say a week an AI chat or a coach put straight on your calendar):
  open one in the **Calendar**, dated today or later, and choose **Move to…** (or drag it) or **Delete workout**. The
  same past-date, race-day and already-ran-today limits apply; it can swap with another such workout but not yet with a
  plan workout. The preview warns of anything the change would trigger, such as back-to-back hard days, a day you're
  away or a week over its limit, without blocking it. Only that calendar event's date is changed, or the event deleted,
  and it's read back to check.
- **Race distance and readiness**: the race date, name and distance prefill from your next goal race on the
  intervals.icu calendar; without one, the plan name fills in from the race distance and month ("Half marathon · Mar
  2027"). A distance you pick is remembered until a different calendar race appears, and with neither
  the form suggests the longest distance your recent training supports. When your training or the weeks to the race
  fall short of what the books suggest, a note says so and proposes a shorter race or a later date; it never blocks
  the plan.
- **Goal time**: a race plan's goal time prefills with the time your fitness anchor predicts, plus 1 VDOT for every 8
  weeks of training (at most +2). Edit or clear it; an edited goal is kept for that athlete while the app runs.
- **Suggestions**: rule-based adjustments to the applied plan, each accepted or rejected on its own. They're grouped by
  kind (Realign, Away, Volume and the rest), and only the ones you can accept are counted; advisory ones sit under
  **For information**. Accepting one on the applied plan changes that workout and its calendar event in place, never
  re-applying the plan, so moved and deleted workouts stay as they are. Replacing a plan first shows a review of what is
  added and deleted, and a write ends with a receipt and **View in Calendar**.

- **Keyboard shortcuts** (⌘ on macOS, Ctrl elsewhere): ⌘1–⌘5 open Dashboard, Calendar, Plan, Suggestions and
  Settings; ⌘R refreshes the page; ←, → and T step the calendar a month or to today, and Esc closes its drawer; J and
  K move through Suggestions, A opens the focused one for review and R rejects it. ⌘/ lists them all. Single-letter
  keys do nothing while you are typing in a field.

How the app reasons, and the book or app default behind each rule, is in [docs/DOMAIN.md](docs/DOMAIN.md).

## Requirements

- JDK 21 (the Gradle toolchain is set to 21).
- Git on the `PATH` (the test suite, and therefore `./gradlew build`, runs `git check-ignore`).
- No Gradle installation needed; use the committed wrapper (`./gradlew`, or `gradlew.bat` on Windows).
- Internet access on the first build to download Gradle, dependencies and the web build tools, including Node.js.
  `./gradlew build` runs desktop tests and Wasm tests (the latter on Node.js); it does not require Chrome.

## Setup

### Sign in with intervals.icu

The desktop app can use OAuth with PKCE. The public client id is `2225`, configured as `OAUTH_CLIENT_ID` in
`src/main/kotlin/com/runningcoach/data/DesktopOAuth.kt`; forks can substitute their own. The id is public and can be
committed; **never put the client secret in the repo, CI, or the app**. A distributed binary cannot keep it confidential.

In the intervals.icu application management page, enable **Public Client** and **Require PKCE** and register
`http://127.0.0.1/` (the port is ignored) and `https://cloudydino.github.io/RunningCoach/` for the web app.
The desktop app requests `ACTIVITY:READ` and `WELLNESS:READ` for training
history and wellness, `CALENDAR:WRITE` for planned workouts and availability, `LIBRARY:WRITE` for plan workouts,
and `SETTINGS:WRITE` for the threshold pace. Write scopes include read access.

Choose **Sign in with intervals.icu**, complete authorization in the browser, and return to RunningCoach. The token
is kept in the OS secret store. **Settings → Account → Disconnect** removes the token and attempts to revoke access.
If revocation fails, revoke the app in intervals.icu Settings → Apps. Coaches' athletes must opt in to sharing with their coaches'
apps in intervals.icu Settings → Apps. The web app uses the same shared sign-in flow with browser redirect storage.

### Connect with an API key

1. In intervals.icu, open **Settings → Developer** and generate an API key.
2. Launch the app and enter the API key and your own athlete id. On later launches the app reconnects with the
   stored key and goes straight to the dashboard.
3. To coach other athletes, open **Settings → Athletes** and type each athlete id (`i` and digits). The app looks
   the athlete up as you type and shows "Found: name"; **Add athlete** is enabled only once your key can read that
   athlete, who then shows by name in the athlete switcher. Remove athletes there too.
4. The API key is stored only in the OS secret store: the macOS Keychain, the Windows Credential Manager,
   or the Linux Secret Service (a running Secret Service daemon such as GNOME Keyring is required).
   It is never written to a file. **Settings → Account** shows which store holds it. **Replace key** takes a new
   key, checks it with intervals.icu and only then stores it in place of the old one; a refused key leaves the old
   one in place. After a replace the app stays on Settings with the same athlete selected (the owner when the new key
   cannot read them), and every screen reloads, so an unsaved plan form is cleared. **Log out** deletes the key, and
   can also remove everything stored on this computer, display settings included, so the app returns to its defaults;
   it is unavailable while a plan write or a key replace runs.

## Settings

- **Account**: the sign-in type and secret-store location; **Disconnect** for OAuth, or **Replace key** and **Log out** for an API key (see Setup).
- **Athletes**: add and remove the athletes you coach.
- **Time off and injuries**: one list of the selected athlete's sick, injured and holiday days from intervals.icu (a
  year back to two years ahead), the away periods kept in the app (each with its first and last day, its availability
  and an optional note) and the injury reports from **Suggestions**, latest first, each with **Edit** and **Delete**,
  which asks first. Nothing is added here: add from the **Calendar**. Plans built after a change take it into account,
  the calendar shades it, and an applied plan gets Away or Limited cards in **Suggestions**.
- **Display**: units (miles or kilometres) and theme (match system, light or dark). A plan is written to intervals.icu
  in the units shown when it is created: in kilometres its titles read `Easy 7.2 km` or `Long Run 16 km` and its steps
  `- easy 7.2km 5:49/km-6:28/km Pace`, so your watch shows kilometres and min/km (a Singles plan keeps its minutes and
  writes its paces per km). Moves, accepted suggestions and revisions keep the plan's own units, so a plan created in
  miles stays in miles. Until manual check M4 (docs/DOMAIN.md) has passed, check a kilometre plan in intervals.icu
  before relying on it.

## Build

```bash
./gradlew build
```

## Run

```bash
./gradlew run
```

## Test

```bash
./gradlew test
```

The Kotlin Multiplatform web target ships the shared app. To build its distribution and run the Node.js tests, run:

```bash
./gradlew wasmJsBrowserDistribution wasmJsNodeTest
```

For the optional browser tests, install Chrome and run `./gradlew wasmJsBrowserTest -PenableBrowserTests=true`.
Set `CHROME_BIN` to the Chrome executable if it is not found automatically.

A development-only UI preview shows the shared theme, components and page layout, and the shared parts of the Dashboard,
Calendar, plan builder and Suggestions screens, with a synthetic athlete, for checking them in a browser against the
desktop app. It is a separate Wasm executable (`src/wasmJsPreview`), so the app's
`wasmJsBrowserDistribution` never contains it. Build it, serve it locally and open
`http://localhost:8080/preview.html`:

```bash
./gradlew wasmJsPreviewDistribution
python3 -m http.server 8080 --directory build/dist/wasmJs/preview
```

The preview makes no intervals.icu requests and stores nothing.

Opt-in release checks load both Wasm builds under the GitHub Pages `/RunningCoach/` path and the production
Content-Security-Policy in Chromium, Firefox and WebKit, and check narrow screens, keyboard focus and accessibility.
They need Node.js and Playwright's browsers, not Chrome; see [docs/web-app/RELEASE_CHECKS.md](docs/web-app/RELEASE_CHECKS.md):

```bash
cd web-tests && npm ci && npx playwright install chromium firefox webkit
npm run build && npm test
```

## Lint

```bash
./gradlew ktlintCheck
```

## Packaging

Each native installer can only be built on its own operating system:

| OS | Command | Output |
|---|---|---|
| macOS | `./gradlew packageDmg` | `build/compose/binaries/main/dmg/` |
| Windows | `./gradlew packageMsi` | `build/compose/binaries/main/msi/` |
| Linux | `./gradlew packageDeb` | `build/compose/binaries/main/deb/` |

`packageReleaseDmg` (and `packageReleaseMsi`/`packageReleaseDeb`) build the same installers from ProGuard-shrunk jars
into `build/compose/binaries/main-release/`. The DMG tasks also set the app icon on the `.dmg` file itself (needs
`swift` from the Xcode command-line tools; skipped otherwise).

### Releases

Pushing a version tag (`v` plus the `app` version in `gradle/libs.versions.toml`, e.g. `v1.0.0`) runs
`.github/workflows/release.yml`: it tests on macOS, builds the Apple Silicon `.dmg`, the Windows `.msi` and the Linux
`.deb` on their own runners, and attaches them to a GitHub Release. The installers are unsigned: on macOS right-click
the app and choose Open the first time; on Windows choose More info, then Run anyway.

### Install on this Mac

```bash
./gradlew installReleaseApp
```

Builds the release `RunningCoach.app` and copies it into `/Applications` (or `~/Applications` when `/Applications`
isn't writable), quitting a running copy first and replacing the old one. The app is unsigned; the script clears the
quarantine attribute so Gatekeeper lets it open.

## Screenshots

Every screen can be rendered offscreen with synthetic athletes (no intervals.icu calls):

```bash
RC_SCREENSHOTS=/tmp/runningcoach-shots ./gradlew test --tests '*ScreenshotsTest*'
```

## App icon

The icon's master is `icons/icon.svg`. Regenerate `icons/icon.icns` (`iconutil`), `icons/icon.ico` (16–256 px) and
`icons/icon.png` (512 px) from it whenever it changes; `src/commonMain/composeResources/drawable/app_icon.svg` and
`src/commonMain/composeResources/files/app_icon.png` are the window and dock copies.

## Safety

Tests never call the live intervals.icu API. They use only Ktor `MockEngine` and synthetic fixtures.
