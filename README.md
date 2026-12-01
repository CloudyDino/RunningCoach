# RunningCoach

A Compose Desktop (Kotlin/JVM) app that connects to [intervals.icu](https://intervals.icu), shows your
training dashboard and calendar, generates Daniels or Norwegian Singles plans, and suggests rule-based
plan adjustments that you can accept or reject.

## Requirements

- JDK 21 (the Gradle toolchain is set to 21).
- Git on the `PATH` (the test suite, and therefore `./gradlew build`, runs `git check-ignore`).
- No Gradle installation needed; use the committed wrapper (`./gradlew`, or `gradlew.bat` on Windows).

## Setup

> **Forthcoming:** the connection screen is not implemented yet. The current build opens a placeholder
> window, so the steps below describe the planned workflow.

1. In intervals.icu, open **Settings → Developer** and generate an API key.
2. Launch the app and enter the API key, your own athlete id, and (optionally) the ids of athletes you coach.
3. The API key is stored only in the OS secret store: the macOS Keychain, the Windows Credential Manager,
   or the Linux Secret Service (a running Secret Service daemon such as GNOME Keyring is required).
   It is never written to a file.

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

## Safety

Tests never call the live intervals.icu API. They use only Ktor `MockEngine` and synthetic fixtures.
