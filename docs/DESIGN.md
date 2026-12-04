# Design notes

Colour carries data and state only. Every role keeps one hue in both themes: dark mode keeps the original bright
accents, and light mode uses the matching Catppuccin Latte colour. The colour values live only in
[Theme.kt](/src/main/kotlin/com/runningcoach/ui/theme/Theme.kt), the `ExtendedColors` roles below among them; screens
read them through the theme (`ext.<role>`), never as literals, and this file names roles, not values.

Light mode stays bright: a white page and cards, the saturated Latte colours for data, and a slightly firmer `hairline`
so white cards read as cards; the sidebar, header bands and the calendar's week column take the near-white
`sidebar`/`surfaceContainerLow`. **Bright colours are for data, darker text variants for words**: the bright light
amber and green are under 3.5:1 on white, so anything that reads as a word or a meaningful icon in those tones takes
`attentionText` or `successText`. The `error` colour is readable as is. A status tag such as "1 missed" is neutral, since
colour is kept for data, and a meaning never rests on colour alone: an off-target run carries a warning triangle.

## Colour roles

| Role | Purpose |
|---|---|
| `hairline` | 1 dp borders and dividers instead of shadows; the Material `outline` slot takes the same colour. Also the plan preview's down-week bar (`weekBarColor`), so a down week reads as a gap in the phase colours |
| `attention`, `success` | Bright warning and success colours for data: dots, chip and tag tints, outlines, bars and range bands |
| `attentionText`, `successText` | The same roles as words or a meaningful icon: notice and tag text and icons, a receipt's check, check marks, a diff's added words, an off-target triangle. In dark they equal `attention` and `success`; in light they are darker shades of the same hue, at least 4.5:1 on every light surface (ThemeContrastTest) |
| `scrim` (Material) | The backdrop behind a panel laid over the page, such as the calendar's overlaid drawer |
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
literals: `Spacing` for every padding and gap, `IconSize.inline` for an icon set in a line of text or a button
(check marks, chevrons, arrows, button icons), `IconSize.small` for one the height of a tag's or chip's small text, and
`Elevation.overlay` for the shadow of a panel laid over the page.
`Strokes` holds line widths (the hairline border of pills, group cards and receipts), `Hatch.stub` the height of a hatched
chart bar with no volume, `TriageSize` the fixed sizes of the suggestions list and its review sheet (the keyboard
hint's corner, the sheet's width and shadow, the week and day label columns), and `StripSize` the Dashboard's strips
(the workout profile, the season ribbon and its marker, a readiness range bar and its columns, the verdict badge). The
season strip's countdown is set in `Typography.countdown`.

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

## Dashboard

The Dashboard reads as the season, then the week, then today. At 1440 its rows are: the season strip, full width; the
This week headline beside the weekly distance chart; Today, Readiness and Suggestions side by side (5:4:3); then Recent
runs beside Current paces and the next days. Below the Wide width Suggestions moves under Today and Readiness, and below
the Medium width every card stacks.

- **Season strip** (`SeasonCard`, data from `season`, Season.kt): the race (caption "Race · <plan>", the date in
  `cardTitle`, its distance and goal muted), a `PhaseRibbon` with one segment per plan week in its phase's colour
  (`phaseColor`; race week in `race`), past weeks and down weeks dimmed, a "you · wk N" marker on this week and the
  phase names under the weeks they start, then the days to go in `countdown` with "Week N of M · phase" muted. Phases
  are read from the plan's volume curve (`planPhases`). A plan without a race shows its name, the weeks left and the
  ribbon, no countdown; below the Medium width the strip keeps the race date, the ribbon without labels and the days.
  No applied plan, no strip.
- **Weekly distance**: once any run is paired with a workout of the applied plan, each completed bar stacks easy
  running (`zoneE`) under threshold-and-faster running (`zoneT`), split by the paired workout's planned zones
  (`weekSplits`), and any run not in the plan in `zoneRest` grey under both; past weeks are drawn a little lighter than
  this week. The legend reads Easy, Threshold and faster, Not in the plan (when there is any), Planned and Ceiling, whose
  sample is a dashed line. The headline's third figure is the last four weeks' easy share when most of their running is
  matched (`easyShare`), else the run count.
- **Today** shows the workout's shape: `WorkoutProfile` blocks as wide as each step's time and as tall as its zone is
  hard, in its zone's colour (the calendar drawer draws the same component), then the steps on one muted line.
- **Readiness** (`ReadinessCard`, data from `readinessView`, DashboardReadiness.kt): one verdict with a badge (check in
  `successText`, warning in `attentionText`, info when unknown), a line saying which fields sit where, then HRV, resting
  HR and sleep as `RangeBar`s, the normal range shaded in `success`, the 7-day value marked (in `attention` when worse,
  its figure then in `attentionText`) and
  right-aligned in the data type. "Show 14-day trends" opens the wellness sparkline tiles below the row.
- **Suggestions** (`SuggestionsSummaryCard`, data from `suggestionSummary`): the actionable count, then up to three
  rows, one per kind as the triage list groups them ("Realign the plan · Peak 47.1 → 37.6 mi", "3 away periods · 12–15
  Dec next", "Trim 9 easy runs · −14.6 mi over 4 weeks"), each opening Suggestions.

## Calendar

- From the Wide width the detail drawer docks beside the grid and always shows a workout: the chosen one, else today's
  or the next (steps, paces, planned against done). Its date and type caption stays muted, never in the zone colour.
- Below the Wide width the weeks become strips above their days and the drawer opens over the grid, on the right, over
  the theme's `scrim`, so the left of the grid and each week's summary stay in view; Esc or a click on the scrim closes
  it, and it scrolls when taller than the window. Below the Compact width chips show their title only.
- A done workout whose work (its recorded WORK intervals) ran more than `PACE_MISS_TOLERANCE_SEC` past the pace band of
  its main-zone steps (`paceMissSecPerMi`, CalendarMonth.kt) is off target: its chip shows a small warning triangle in
  `attentionText` after its check, the chip's tooltip adds the miss ("12 s/mi fast"), and the drawer adds a neutral tag
  led by the triangle beside "Done".

## Narrow windows

- The page header keeps the athlete's name at every width; the detail after it, such as the plan, shortens first.
- Below the Expanded width the sidebar becomes an icon rail; its athlete button shows the avatar, the first name
  (ellipsized) and the chevron.
