# Design notes

Colour carries data and state only. Every role keeps one hue in both themes: dark mode keeps the original bright
accents, and light mode uses the matching Catppuccin Latte colour. The colour values live only in
[Theme.kt](/src/main/kotlin/com/runningcoach/ui/theme/Theme.kt), the `ExtendedColors` roles below among them; screens
read them through the theme (`ext.<role>`), never as literals, and this file names roles, not values.

## Colour roles

| Role | Purpose |
|---|---|
| `hairline` | 1 dp borders and dividers instead of shadows; the Material `outline` slot takes the same colour. Also the plan preview's down-week bar (`weekBarColor`), so a down week reads as a gap in the phase colours |
| `spanInjured` | An INJURED calendar span: a tinted bar across every day it covers |
| `spanSick` | A SICK calendar span: a tinted bar across every day it covers |
| `spanHoliday` | A HOLIDAY calendar span, or an away period kept in the app: a tinted bar across every day it covers |
| `spanLightAlpha` | The lighter tint of a span whose training availability is NORMAL, about half the usual span tint, since it restricts nothing |
| `spanHatch` | Diagonal stripes over an away period kept in the app, drawn on its `spanHoliday` bar so it reads apart from a HOLIDAY event |

A span bar is the role's colour tinted at `SPAN_TINT_ALPHA` (Theme.kt), or at `spanLightAlpha`, defined there as half
of it, for a NORMAL span, behind its label ("Injured · Calf strain"). `spanHatch` is `spanHoliday` itself at a fixed
alpha, its stripes spaced and drawn at the `Hatch` tokens (Spacing.kt). An away period is labelled "Away", then its note; a LIMITED span adds
"Limited", with its cap when it has one ("Away · Limited ≤ 45 min"). The label shows on the span's first day and at the
start of each week row it continues into; hovering any piece of the bar shows the whole label, and the span's detail
names its availability ("Limited · ≤ 45 min"). Planned workouts on a day a LIMITED or UNAVAILABLE INJURED or SICK span covers
keep their chips, drawn at `DE_EMPHASISED_ALPHA` (CalendarScreen.kt); a NORMAL one, a holiday or an away period alone
leaves them as they are.

## Sizes

Spacing and icon sizes are tokens in [Spacing.kt](/src/main/kotlin/com/runningcoach/ui/theme/Spacing.kt), never
literals: `Spacing` for every padding and gap, and `IconSize.inline` for an icon set in a line of text or a button
(check marks, chevrons, arrows, button icons).
`Strokes` holds line widths (the hairline border of pills, group cards and receipts), `Hatch.stub` the height of a hatched
chart bar with no volume, and `TriageSize` the fixed sizes of the suggestions list and its review sheet (the keyboard
hint's corner, the sheet's width and shadow, the week and day label columns).

## Suggestions

The Suggestions page is a triage list, not a feed. The write rule is stated once, in a strip under the header that
names the athlete ("Accepting writes to Alex Rivera's calendar in intervals.icu…"), with the list's keys as `Kbd` hints;
a plan whose method is unknown asks it once, as one attention notice. Suggestions that can be accepted (`writable`) are
grouped by kind (`triage`, SuggestionTriage.kt): Realign, Away and Volume first, then any other kind, each a `GroupCard`
of rows behind a row of `FilterPill`s ("To review 13", one per kind, "For information 38"). Only those count, on the
pill and on the sidebar badge (`actionableCount`). Each row is its date `Tag`, its plain title and short reason, and
Review, which opens its card; the rule's citation stays inside the open card as small muted text, never a rule code in
a title or meta line. Several volume trims are one row ("Trim 9 easy runs across 4 weeks (−14.6 mi)") whose Review
lists them: each is accepted on its own, since accepting one changes its week and the others are worked out again.
Advisory suggestions sit in a collapsed "For information" group whose one line says why RunningCoach won't write them
(`informationReason`); a card repeats it only when its own reason differs. Reject and Dismiss are ghost buttons.

## Review before writing

Every write that replaces the applied plan (a new, revised or realigned plan) first shows `ReplaceReviewSheet`: a caption
("Realign · review before applying"), "Apply the realigned plan to Alex Rivera's calendar?", then its facts, `+` what it
adds, the warning triangle with the deletion sentence (`replacePlanText`, never reworded), `i` the goal it moves, and,
when the days are known, the replaced days as struck-through chips → new chips (`WorkoutChange`), the first four, then
Show all. Its primary button names the athlete ("Apply to Alex's calendar"); Cancel is ghost. A successful write shows a
`Receipt` in the success tone ("Applied to Alex Rivera's calendar.", what was written and removed, View in Calendar);
a failure, a verification failure and old workouts left behind stay listed in full, as they are what to check.

## Compared bars

A chart comparing a plan with its change draws each current week as a dashed outline (`ChartBar.outline`) and the new
week filled inside it in its phase's colour (`phaseColor`), an away week hatched (`ChartBar.hatched`, the `spanHatch`
stripes on the `spanHoliday` tint), the ceiling as a dashed line; its legend reads Now, Base, Build, Peak, Taper and,
when a week is away, Away (`LegendMark.HATCHED`). The Realign card leads with a one-line verdict in the data type (peak,
race, goal), then the chart, then its three biggest changes as chips; the week-by-week table and the workout text are
behind "Show all N weeks" and "Show workout text". Its weeks, chips and verdict come from `realignChart` (RealignWeeks.kt),
computed by `RealignHolder`, never in a composable.
