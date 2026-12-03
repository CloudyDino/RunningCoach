# RunningCoach

A Compose Desktop (Kotlin/JVM) app that connects to [intervals.icu](https://intervals.icu), shows your
training dashboard and calendar, generates Daniels or Norwegian Singles plans, and suggests rule-based
plan adjustments that you can accept or reject.

## Requirements

- JDK 21 (the Gradle toolchain is set to 21).
- Git on the `PATH` (the test suite, and therefore `./gradlew build`, runs `git check-ignore`).
- No Gradle installation needed; use the committed wrapper (`./gradlew`, or `gradlew.bat` on Windows).

## Setup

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
   can also remove the athletes and settings stored on this computer; it is unavailable while a plan write or a key
   replace runs.

Units (miles or kilometres) and theme (match system, light or dark) are in **Settings → Display**.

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
`icons/icon.png` (512 px) from it whenever it changes; `src/main/resources/app_icon.{svg,png}` are the window and dock
copies.

## Safety

Tests never call the live intervals.icu API. They use only Ktor `MockEngine` and synthetic fixtures.
