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
