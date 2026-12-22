# UI stubs

The desktop and browser entry points inject the same `Services` implementation from `packages/ui`.
It makes no network requests and never retains a submitted key or OAuth token. Changes last for the
life of the running app; the remember checkbox records a session preference, not credentials.
The fixture clock is 9 December 2026, the clock used by Kotlin's `ScreenshotsTest`.

| UI boundary | Stub behavior | Future owner |
|---|---|---|
| Sign-in, logout, replace key | Simulated OAuth, API-key fields, optional cleanup | `ConnectHolder`, `runningcoach-data` credential store and OAuth adapters |
| Athletes | Synthetic roster, lookup by id, add/remove/switch | `ConnectedSessionServices`, `runningcoach-data` |
| Dashboard | Activities, fitness/fatigue, wellness and calendar summaries | `DashboardHolder`, `runningcoach-data` and `runningcoach-domain` |
| Calendar reads/edits | Workout snapshots, move/swap preview, warnings, edits, delete and undo | `CalendarHolder`, `CalendarMoves`, `CalendarDeletes`, `runningcoach-domain` |
| Time off, spans and injury | Inclusive date ranges, availability and resolution | `TimeOffHolder`, `SpanEditorHolder`, `AwayPeriodsHolder` |
| Plan builder and writes | Synthetic preview, folder creation, apply/replace, goal edit | `SharedGeneratorHolder`, `SharedReplaceWrite`, generator and verifier in `runningcoach-domain` |
| Suggestions and threshold | Review, accept/reject, calendar mutation and receipts | `SuggestionsHolder`, `AcceptService`, `runningcoach-domain` and `runningcoach-data` |
| Realign and Away | New synthetic revision applied to the calendar | `RealignHolder`, `Realigner`, `AwayRule` |
| Preferences | In-memory units, theme, form display and ceiling | `runningcoach-data` preferences |
| Events, locking and recovery | State subscription, latency, serialized writes and simulated recovery | `AppEvents`, `LockState`, calendar/plan/accept recovery |

Use `?scenario=sign-in`, `loading`, `empty`, `error`, `pending`, `locked`, or `no-plan`.
`error` fails the first read so retry can be exercised. These scenarios do not reproduce the
real services' transactional guarantees or rule and generator results.

## Screenshot comparison

Render the Kotlin `ScreenshotsTest` in an archived scratch checkout. Use `npm run build` in
`tauri-app`, then run `npm run preview -w runningcoach-web -- --port 4273 --strictPort` and
`npm run preview -w runningcoach-desktop -- --port 4274 --strictPort` in separate terminals.
With Playwright Chromium and ImageMagick installed, run
`node web-tests/capture.mjs <Kotlin screenshot directory> <output directory>`.
Comparison PNGs put Kotlin on the left and Svelte on the right. The phone agenda images are
Svelte-only; this desktop Kotlin screenshot suite has no corresponding phone calendar fixture.

The comparison covers both themes, all five tabs, sign-in, a workout move review and the
720 px Dashboard (16 pairs). The shell, card order and major layouts correspond, but there
are known differences:

- The Dashboard matches the volume chart's categories, not the oracle's full 12-week run history,
  pace or wellness values. Fitness and Form use representative synthetic samples.
- The calendar marks paired and missed workouts and shows representative planned-versus-done
  values. Off-target intervals, activity links and excused/unshared details are still absent.
  At compact widths, the detail panel stacks rather than opening over the month grid.
- The Plan's initial validation/preview layout, available days, and charts are present; exact
  readiness notices, generation and fitness projections still depend on the real service.
- Suggestions uses shorter synthetic groups and simplified reviews/receipts. Settings has
  additional fixture spans, and the inactive AI provider controls are not ported.
- Native form controls have browser-specific rendering. Screens show representative copy and
  dates, not all 117 Kotlin fixture states.
