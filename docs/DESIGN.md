# Design notes

Colour carries data and state only. Every role keeps one hue in both themes: dark mode keeps the original bright
accents, and light mode uses the matching Catppuccin Latte colour. The colour values live only in
[Theme.kt](/src/commonMain/kotlin/com/runningcoach/ui/theme/Theme.kt), the `ExtendedColors` roles below among them; screens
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
| `hairline` | 1 dp borders and dividers instead of shadows; the Material `outline` slot takes the same colour. Also the plan preview's down-week bar (`weekBarColor`), so a down week reads as a gap in the phase colours, distinct from a hatched Time off week |
| `attention`, `success` | Bright warning and success colours for data: dots, chip and tag tints, outlines, bars and range bands |
| `attentionText`, `successText` | The same roles as words or a meaningful icon: notice and tag text and icons, a receipt's check, check marks, a diff's added words, an off-target triangle. In dark they equal `attention` and `success`; in light they are darker shades of the same hue, at least 4.5:1 on every light surface (ThemeContrastTest) |
| `scrim` (Material) | The backdrop behind a panel laid over the page, such as the calendar's overlaid drawer |
| `spanInjured` | An INJURED calendar span: a tinted bar across every day it covers |
| `spanSick` | A SICK calendar span: a tinted bar across every day it covers |
| `spanHoliday` | A HOLIDAY calendar span, an away period kept in the app, or the base tint of a hatched Time off week in the plan preview |
| `spanLightAlpha` | The lighter tint of a span whose training availability is NORMAL, about half the usual span tint, since it restricts nothing |
| `spanHatch` | Diagonal stripes over an away period kept in the app or a Time off week in the plan preview, drawn on its `spanHoliday` tint |

A span bar is the role's colour tinted at `SPAN_TINT_ALPHA` (Theme.kt), or at `spanLightAlpha`, defined there as half
of it, for a NORMAL span, behind its label ("Injured · Calf strain"). `spanHatch` is `spanHoliday` itself at a fixed
alpha, its stripes spaced and drawn at the `Hatch` tokens (Spacing.kt). An away period is labelled "Away", then its note; a LIMITED span adds
"Limited", with its cap when it has one ("Away · Limited ≤ 45 min"). The label shows on the span's first day and at the
start of each week row it continues into; hovering any piece of the bar shows the whole label, and the span's detail
names its availability ("Limited · ≤ 45 min"). Planned workouts on a day a LIMITED or UNAVAILABLE INJURED or SICK span covers
keep their chips, drawn at `DE_EMPHASISED_ALPHA` (CalendarScreen.kt); a NORMAL one, a holiday or an away period alone
leaves them as they are.

## Sizes

Spacing and icon sizes are tokens in [Spacing.kt](/src/commonMain/kotlin/com/runningcoach/ui/theme/Spacing.kt), never
literals: `Spacing` for every padding and gap, `IconSize.inline` for an icon set in a line of text or a button
(check marks, chevrons, arrows, button icons), `IconSize.small` for one the height of a tag's or chip's small text,
`IconSize.notice` for a notice's icon, `AvatarSize` for an athlete's avatar and its attention dot, and
`Elevation.overlay` for the shadow of a panel laid over the page (the calendar's drawer, the shortcut list, the review
sheet), `Elevation.lifted` for a calendar chip lifted off the grid while it is dragged or moved (the chip a drag hovers to swap
with, a swap's two chips, a moved chip on its new day), which moves in `Motion.swap`. `Strokes.focus` is the ring a keyboard-only control draws while focused. `Strokes.hairline` is every hairline: the border of panels, insets, notices, receipts, pills and group cards, and
the divider. `Hatch.stub` is the height of a hatched chart bar with no volume, `TriageSize` the fixed sizes of the
suggestions list and the review sheet (the keyboard hint's corner, the sheet's width, the week and day label columns), and `StripSize` the Dashboard's strips
(the workout profile, the season ribbon and its marker, a readiness range bar and its columns, the verdict badge). The
season strip's countdown is set in `Typography.countdown`. `FormSize` holds the plan form's input height and stepper
buttons, `ChecklistSize` the empty preview's checklist marks, `ShortcutSize` the keyboard shortcut list, `FitnessSize`
the Fitness card (the form block's width, its zone scale and the chart's height), and `PickerSize` the date picker: Material's
size, the window it needs before it is constrained, and the constrained dialog's margin and button spacing. The card's form is set in
`Typography.formFigure`. On a phone (see Phones), `PhoneSpacing` replaces the page padding and section gap,
`TouchTarget` sets the least size of a control, and `PhoneFrameSize` holds the bottom bar, top bar, sheets and the
short window's rail; a phone's page title is `Typography.phoneTitle` and a tab's label `Typography.tabLabel`.

## Fonts

Roboto (Light, Regular, Medium, Bold) sets words and JetBrains Mono (Regular, Medium) figures, column heads and
workout text, on the desktop and the web alike. Every weight is used: Light by `headlineSmall`, Mono Medium by the
phone tab bar's count badge. They are subset by [scripts/subset-fonts.py](/scripts/subset-fonts.py), which starts from
the full fonts in the repository's history each time, to U+0000–024F (Basic Latin, Latin-1 Supplement, Latin
Extended-A and -B), U+02B0–036F (modifier letters and combining marks), U+0370–03FF (Greek), U+0400–052F (Cyrillic and
its supplement), U+1E00–1EFF (Latin Extended Additional, for Vietnamese), U+2000–206F (General Punctuation), U+20A0–20CF
(currency), U+2100–214F (letterlike symbols), U+2190–23FF (arrows, mathematical operators, miscellaneous technical),
U+25A0–25FF, U+2600–27BF, U+FB00–FB06 and U+FFFD, plus every non-ASCII character in the app's sources and text
resources. Every layout feature, the kern table, hinting and the name records are kept, so desktop renders are
pixel-identical to the full fonts; only Windows' `LTSH` table, which fontTools can't subset, is dropped. That took the
six fonts from 2,600,072 to 1,605,832 bytes (799,222 with gzip -9). Athlete, plan and workout names come from
intervals.icu in any script, so Greek, Cyrillic and Vietnamese stay whole. `BrowserFontCoverageTest` fails when new text
uses a character neither the subset fonts nor the browser's symbol fallbacks have, or when a font loses any Greek,
Cyrillic, Vietnamese or combining-mark character its original has; re-run the script after adding one to the ranges. The OFL
licences stay beside the fonts in `composeResources/files/font`.

## Shell and frames

Desktop and web enter the same `RunningCoachApp`. JVM and Wasm bootstrap only window or viewport setup, startup
guards, persistent-storage requests, time zones and font preloading; platform files then supply storage, credentials,
write recovery, clock/logging and chrome services. One connected shell owns `AppSession`, `SessionGraph`, every shared
holder, `AppEvents`, the write lock and all five screens.

The frame is selected by window class, never by platform. Expanded uses the sidebar, narrower classes use an icon rail
or compact rail, and phone uses `PhoneFrame` with the bottom bar and athlete sheet. A desktop window at a phone size
therefore gets the phone frame too; normal desktop windows retain the minimum 640×600 render. Keyboard shortcuts are
the one shell capability omitted by the web bootstrap: the web receives no `ShortcutRouter` or `LocalShortcuts`, so it
shows neither the header shortcut button nor the Suggestions key hints.

## Dates

One format wherever a full date is shown: `Mon 14 Dec 2026` (`formatDisplayDate`, `Dates.weekdayDayMonthYear`), in date
fields, the empty preview's checklist, the injury banner ("since Mon 7 Dec 2026") and away-period rows. Shorter forms
are for tight spots where the year is plain: `14 Dec` in charts, chips and tables, `Wed 9` in a week, `Mar 2027` in a
default plan name. Every date field takes the picker or a typed date (`Mon 14 Dec 2026`, or ISO), and an empty one says
"Choose a date"; no field asks for `YYYY-MM-DD`. A suggestion's reason and a revised or realigned plan's name state a
date as `Mon 8 Feb` (`formatShortDate`), as those dates sit near today: "easy running only through Sat 9 Jan",
"Base building · Dec 2026 (realigned Thu 31 Dec)". Form errors read the full form ("The start date Sat 5 Dec 2026 is
before today (Sun 6 Dec 2026).", "The race date Sat 4 Dec 2027 makes a 53-week plan; …"; batch A COR-6). No form
error, notice, suggestion or plan name shows an ISO date; only the verification report's technical details name a
day as intervals.icu stores it.

## Forms

- **Errors wait until a field is left.** A fresh form shows no red: a field's error shows once the user has left it
  (focus lost; pickers, steppers and toggles as soon as they are set) or once they press Create, which shows them all.
  A prefilled field the user has not set since shows its error at once (a run pattern read from an availability with no
  weekday left). The holder keeps every error (`fieldErrors`) and the form shows `shownErrors`, as `FormErrors` says
  from the fields left and `submitted`; a date field's own typing error waits for blur the same way. While a field has
  an error Create still takes a press (`createPressable`), which writes nothing and shows every error, so it is never a
  silent dead end.
- **The plan builder has no help lines under its fields**: only errors, the notices, the start date's week count and,
  under a goal time it leaves blank, one short line saying why ("No goal predicted without a race or hard effort.", "No
  goal predicted until you have the base to race for time."; QA-14). Each warning shows once: the safe-build and
  new-territory notices say why, and their Checks rows only fail, the peak named as the plan's own peak week (QA-26). A
  blank plan name fills in from the race ("Half marathon · Mar 2027") or, for other plan types, from the type and start
  ("Base building · Dec 2026"); a coached athlete's leads with their first name ("Sam · Half marathon · Mar
  2027"), and a name a folder in the owner's library already has takes the first free number ("… (2)"). A calendar
  race's name wins, and an edit is kept. After a Create that failed with its name left taken (a partial folder, or one
  already there), a default name still untouched takes the next free number at once, and the error says so, so Create
  works again without renaming (QA-8).
- **Disabled buttons say why**: a muted reason beside them ("Add a race date to create the plan.") or a tooltip (Realign).

## Plan builder

The form sits on the left and the Preview card on the right (stacked below the Expanded width); there is no bottom bar.
Until the plan can be built the Preview teaches: "The preview builds as soon as the plan has what it needs. Nothing is
written to intervals.icu until you create it.", then a checklist of what the plan has (`✓ Method: Daniels`,
`✓ Fitness anchor: Half marathon 1:38:20, 18 Oct`) and what it still needs (`· Race date — still needed`), from
`previewChecklist` (PreviewChecklist.kt). Create only and the primary Create and apply sit in the card with a muted line
before them, why they cannot write yet (`createBlockedReason`) or, when they can, that Create and apply also puts the plan on
the athlete's calendar: at the card's foot while it is empty, and right under its header once a built preview makes the
card tall, so they stay in reach without scrolling. What Create did, its receipt or its error, shows right under them
in the card, never below the preview (QA-8). Creating over an applied plan still goes through the review sheet.

The built preview hatches weeks held around dated away or limited stretches and return windows, with a "Time off" legend
only when one exists; the down-week bar keeps its separate hairline style. In the week detail, an empty away day says
"Away", a limited day says "Limited" with its cap when known, and ordinary empty days remain "Rest".

The plan is built and written in the display units (QA-6): with Kilometres its titles in the preview, on calendar chips,
in the drawer and in the Dashboard's Next 7 days read `Easy 7.2 km`, `Long Run 16 km` or `Easy 5.8 km + 6 Strides` over
steps of `7.2 km easy`, never a mile title over a kilometre figure, and the Checks card states volumes in km. Its runs
are sized in tenths of a kilometre, so step lists read whole or 0.1 km; a title states a distance to 0.1 km, a whole
kilometre without its decimal. A metric distance reads in metres only below 1 km: `8 x 400 m @ Repetition`,
`2 x 1 km @ Threshold`, never `1000 m`; a step written in km shows in km even in miles (`2 × 1 km T`).
A plan created in miles keeps its mile titles, which are what intervals.icu holds.

## Keyboard shortcuts

The window passes every key to the shell (`ShortcutRouter`), and `shortcutFor` (Shortcuts.kt) maps it to an action;
the composables only dispatch. ⌘ on macOS, Ctrl elsewhere.

| Keys | Action |
|---|---|
| ⌘1–⌘5 | Dashboard, Calendar, Plan, Suggestions, Settings |
| ⌘R | Refresh the current page |
| ⌘/ | Show or hide the "Keyboard shortcuts" list |
| ← → T | Calendar: previous month, next month, today |
| Esc | Close the shortcut list, else end a drag across days, close the span editor, or close the calendar's drawer |
| J K | Suggestions: focus the next or previous row (tinted, scrolled into view) |
| A | Suggestions: open the focused row's card to review it; only its own Accept writes |
| R | Suggestions: reject the focused row |

Single keys never fire while a text field has focus (`TextFocus`, which every `Input` reports to) or with a modifier
held. While a dialog or sheet is open (`OpenDialogs`, which `ConfirmDialog`, the date picker and the review sheet report
to through `DialogShown`) no key is a shortcut: Esc goes to the dialog, which it closes, and nothing behind it moves,
rejects or refreshes. The list's key logic (`TriageListState`, SuggestionTriage.kt) is plain state, tested without a
window. Rejecting the card a threshold confirmation was raised for drops that confirmation, and leaving the page drops
any prompt, so nothing rejected or out of sight stays ready to write. Each page header shows a "⌘ / shortcuts" hint from the Medium width, which opens the list too.

## Accessibility

Every custom clickable states its role (`Role.Button`, `Role.Tab` for the sidebar, filter pills and segmented options,
`Role.RadioButton` for option cards, `Role.Checkbox` for day toggles) and its selection; an icon-only one has a content
description. Every single-line text ellipsizes (`maxLines = 1` with `TextOverflow.Ellipsis`). Users see plain names,
never rule codes such as "§6 rule 1"; the citation inside an opened suggestion card is the one place a source is named.

Page, card, section and sheet titles are headings (`Modifier.asHeading()`); the host pages carry the one level-one
heading, as the browser's mirror of the semantics has no heading levels. A text `Input` inside `Labelled` is named by its
label, after any enclosing one's ("Away, First day"), with its error or else its help ("Goal time, h:mm:ss"), never by
its placeholder, and an error marks it invalid. The loading line and a busy button's spinner are named "Loading". The
Fitness chart is a described image with each day's values as text over it. A calendar chip or agenda card reads its
status in words (`spokenLabel`: done, planned, missed…, then not applied, off target, a restricted day or moving), and
chips, span bars and agenda rows carry the standard selected state rather than a border alone, and their labels end in
"selected" too, as the browser drops that state on a button. Everything a drag or
long press does has a keyboard way: each day's date is a "Mark time off" control (Enter or Space) calling the same day
action as a click on the day's space, which opens the time-off editor, and a chip chosen from the keyboard moves focus
into its detail, so "Move to…" comes next. Every sheet and dialog (`modalContent`) takes focus as it opens, keeps Tab
inside, closes on Esc and leaves focus on what opened it; a bottom sheet has a "Close sheet" control over its handle. Controls
added for the keyboard take no pointer input and draw nothing until focused, so the app looks and behaves as before.

## Suggestions

The Suggestions page is a triage list, not a feed. Its header names the athlete and leaves the plan to the plan picker
beside it, so its actions keep their room at 1440 (QA-25); with no plan applied an empty list says so ("No plan is
applied…"), never that a plan passes every rule (QA-9), and the goal row says a layoff moves the goal only once one has
(QA-23). The write rule is stated once, in a strip under the header that
names the athlete ("Accepting writes to Alex Rivera's calendar in intervals.icu…"), with the list's keys as `Kbd` hints;
a plan whose method is unknown asks it once, as one attention notice. Suggestions that can be accepted (`writable`) are
grouped by kind (`triage`, SuggestionTriage.kt): Realign, Away and Volume first, then any other kind, each a `GroupCard`
of rows behind a row of `FilterPill`s ("To review 13", one per kind, "For information 38"). Only those count, on the
pill and on the sidebar badge (`actionableCount`). Each row is its date `Tag`, its plain title and short reason, and
Review, which opens its card; the rule's citation stays inside the open card as small muted text, never a rule code in
a title or meta line. A week over its volume limit is one card titled by the week ("Week of 8 Feb: 48.2 mi scheduled,
37.5 mi allowed") whose body lists each workout it changes as a plan diff row (date and name, now → after with its
cut), the week total before and after, and any change the athlete must make themselves; one Accept writes them all.
Several such week cards are one row ("Trim 9 easy runs across 4 weeks (−14.6 mi)") whose Review lists them: each week is
accepted on its own, since accepting one changes its week and the later ones are worked out again. The row's total is
the sum of the cuts as the cards' rows show them, each before less after rounded to a tenth, in the plan's own measure,
so an external or pre-QA-24 plan's walks outside repeats count (COR-1).
Advisory suggestions sit in a collapsed "For information" group whose one line says why RunningCoach won't write them
(`informationReason`); a card repeats it only when its own reason differs. Reject and Dismiss are ghost buttons.
Once the last card of the filtered kind is gone the list goes back to To review with a one-line note saying so, and an
Away card's Realign action shows To review, where the Realign card sits.
Calendar workouts that are not part of a plan (DOMAIN "Calendar workouts") are said once, in a notice under the write
rule: "Not part of a plan: method-specific checks don't apply", how many were checked and how, with an attention notice
naming any it couldn't read. Their fixes are one kind, "Calendar workouts", never mixed into a plan's groups; each row's
muted line starts "Calendar workout ·" and its card says Accept edits that workout on the calendar only, or, on a
week card, each workout listed, all at once. With no plan
and nothing to change the empty list says the calendar workouts pass, not that no plan is applied, and the Dashboard's
Suggestions card counts their changes ("6 calendar workout changes").

## Review before writing

A new plan from the plan builder that replaces the applied one first shows `ReplaceReviewSheet`: a caption ("New plan ·
review before applying"), "Apply the new plan to Alex Rivera's calendar?", then its facts, `+` what it adds and the
warning triangle with the deletion sentence (`replacePlanText`: "… 80 planned workouts from Sat 5 Dec on will be deleted
from intervals.icu."). Its primary button names the athlete ("Apply to Alex's calendar"); Cancel is ghost.

An Away or Realign card that revises the applied plan is its own review, with no sheet: its diff, then one line of what
Apply rewrites (`applyRewritesText`): "Applying rewrites "Spring Half" from Wed 9 Dec in Alex Rivera's intervals.icu: 74
planned workouts replaced." That count and its `ReplaceToken` come from a read made as the card is built (with the
analysis for an Away card, as the Realign card opens), bound to that athlete, and Apply, the primary button, writes with
that token. `PlanWriter` reads again under the athlete's write lock and writes only while the workouts it would delete
are exactly the token's; otherwise nothing is written and the card updates in place with the new count under an
attention note ("Your calendar changed since this was shown. Check the updated card, then Apply."). When the read fails,
Apply is off and the card says "Couldn't read your calendar; Analyse again." A successful write shows a
`Receipt`, a `Notice` frame in the success tone ("Applied to Alex Rivera's calendar.", what was written, "Old workouts
from Thu 10 Dec on removed" without a count, since the write reports none, and View in Calendar), the same for a new,
revised or realigned plan; a failure, a verification failure and old workouts left behind stay listed in full, as they
are what to check. A receipt is one row (check, words, button), never a FlowRow with a weighted child, which an
equal-height split held to the check's height (QA-30).

## Compared bars

A chart comparing a plan with its change draws each current week as a dashed outline (`ChartBar.outline`) and the new
week filled inside it in its phase's colour (`phaseColor`), an away week hatched (`ChartBar.hatched`, the `spanHatch`
stripes on the `spanHoliday` tint), the ceiling as a dashed line; its legend reads Now, Base, Build, Peak, Taper and,
when a week is away, Away (`LegendMark.HATCHED`). The Realign card says what it does in one line ("Rebuilds the plan from its next day to fit your current fitness,
keeping its race and rebuilding its taper."; QA-26), then leads with a one-line verdict in the data type (peak,
race, goal), then the chart, then its three biggest changes as chips; the week-by-week table and the workout text are
behind "Show all N weeks" and "Show workout text". Its weeks, chips and verdict come from `realignChart` (RealignWeeks.kt),
computed by `RealignHolder`, never in a composable.

## Dashboard

The Dashboard reads as the season, then the week, then today. Its footer is one line (intervals.icu's figures, which
activity types count); the methods behind the figures are DOMAIN's. A load error is plain words with its HTTP status
and what to do (`loadErrorText`), never the request line; "Updated … ago" shows the last load that read everything, so
a failed read never reads "Updated just now"; with no plan applied Today says so even when the calendar could not be
read, and the Suggestions card says the analysis failed or that no plan is applied rather than "Nothing to change"
(QA-17, QA-26). At 1440 its rows are: the season strip, full width; the
This week headline beside the weekly distance chart; Today, Readiness and Suggestions side by side (5:4:3); then
Fitness, full width at every width; then Recent runs beside Current paces and the next days. Below the Wide width
Suggestions moves under Today and Readiness, and below the Medium width every card stacks.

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
- **Recent runs** heads its time column "Elapsed": the time is the run's elapsed time, stops included, beside its
  moving pace (QA-15, COR-3); the calendar drawer's Done time says so too ("1:10:00 elapsed"). Below the Medium width
  the column drops (DB-8).
- **Today** shows the workout's shape: `WorkoutProfile` blocks as wide as each step's time and as tall as its zone is
  hard, in its zone's colour (the calendar drawer draws the same component), then the steps on one muted line.
- **Readiness** (`ReadinessCard`, data from `readinessView`, DashboardReadiness.kt): one verdict with a badge (check in
  `successText`, warning in `attentionText`, info when unknown), a line saying which fields sit where, then HRV, resting
  HR and sleep as `RangeBar`s, the normal range shaded in `success`, the 7-day value marked (in `attention` when worse,
  its figure then in `attentionText`) and
  right-aligned in the data type. "Show 14-day trends" opens the wellness sparkline tiles below the row.
- **Fitness** (`FitnessCard`, data from `fitnessView`, DashboardFitness.kt; the form block in FitnessFormView.kt, the
  chart in FitnessChartView.kt): Form first, as intervals.icu's own figures for today (or the latest day on record).
  The form block holds the Form caption over today's form in `Typography.formFigure` (a true minus sign, `formFigure`)
  beside a pill tinted by its zone (`formZoneFill`; words in `formZoneText`: High risk `error`, Optimal `successText`,
  Grey zone `onSurfaceVariant`, Fresh `figure`, Transition `attentionText`), one muted line "Fitness 48 · Fatigue 55"
  with each figure in its line's colour, then a zone scale: the five zones as one bar across `FORM_SCALE` (−40 to +35),
  each as wide as its share and named under it, the zone today's form is in drawn fully, a solid marker at today's form.
  Beside it (the chart
  takes the rest of the width) one compact chart, `FitnessSize.chart` tall, draws Fitness (`data1`) and Fatigue (`data2`)
  over six weeks back and two ahead, no axis: days up to today solid with a dot on today's values, later ones dashed and
  lighter on a faintly tinted ground, a hairline at today with "Today" and "Projected" above it, each Monday labelled
  under it, and each line ending in its last projected value ("Fitness 46" in `figure`, the legible `data1`; "Fatigue
  50" in `data2`), pushed apart when close (`spreadLabels`) and kept inside the chart. No legend. Below the Medium width
  the chart stacks under the form block. With no day to show the card says the read failed, is in progress, or found
  nothing. It is display only: no rule or suggestion reads it.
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
- A week's planned, done and missed counts and its planned distance read the same chips: a workout of a plan replaced
  since (a realign's or a revision's old plan) counts with its event's planned distance, and one not run on a day a
  SICK or INJURED span stopped training is "excused", outlined and dimmed, neither missed nor counted (QA-19). The
  chips are made excused in one place (`MonthGrid.entries`), so the Dashboard's This-week card, its missed count and
  the athlete switcher count such a week as the calendar does (COR-2); the switcher reads each athlete's events from the
  same span lookback as the Dashboard, in one request, so an illness that began before Monday excuses this week's days
  it covers. While a
  move is previewed, the week column's planned distance follows the moved sessions (QA-20).
- An activity the intervals.icu API shares without its type (a Strava import) is a "Strava activity" chip, outlined in
  the theme's `outline` with no figure or check, so it never reads as a run; its tooltip and the drawer say its details
  aren't shared through the API.
- A calendar workout that is not part of a plan (DOMAIN "Moving and deleting calendar workouts") says so in a muted
  line in its drawer, "Calendar workout, not part of a plan", above **Move to…** and **Delete workout** side by side, each
  disabled with one muted reason when it can't be used (in the browser, "Coming soon in the browser…"). Its preview is
  laid out as a plan workout's, the week lines, hard blocks as danger notices, then each warning as a `ViolationRow`
  with one muted line saying they only warn; there is no Accept deviation or reason, so Save (or Delete) needs neither.
  Its chip drags onto a day as a plan workout's does, opening the same preview. The picker's range carries the year at
  both ends, as it runs a year on; once deleted, the drawer shows the receipt alone, with no action left.
- Empty day space is for time off: a click (the day number included) opens the span editor in the drawer on that day,
  and a drag past the platform's drag slop marks the days it crosses in the drop-target tint (`DROP_TARGET_ALPHA`) and
  opens the editor on them when let go. A press on a chip or a span bar stays theirs, so chips still drag to move. By
  touch a tap is the click; a drag needs a long press first (the platform's long-press timeout, the day marked as it
  lifts), so a swipe over the grid still scrolls the page, and nothing is consumed before it. A chip likewise lifts by
  touch only after a long press, then moves through the same checked move; the mouse drags both exactly as before. The
  editor is a panel in the drawer: Type and Availability as `Segmented` choices, the first and last day as date fields,
  max minutes only while Limited is chosen, a note, one muted "Overlaps:" line, then Save and Cancel; what a save says
  shows as a notice above the buttons, and a saved span opens in the drawer with a receipt. A span event's detail ends
  with Edit and Delete (Edit disabled, with why, for one with sport limits), Delete asking inline with the span's label
  and dates; an away period's with "Manage in Settings". A span named after its type is labelled by the type alone.

## Settings

- **Time off and injuries** is one list, rows flush and divided by hairlines as the athletes are: the type and dates,
  then a muted line with the availability (or Open / Resolved) and the source (intervals.icu or This app), then the
  note; Edit (ghost) and Delete (danger) sit at the row's end. The open form or confirmation shows directly under its
  row, one at a time, so it opens where it was asked for. The muted line above the list says entries are added from the
  Calendar; there is no add button. Why intervals.icu, or the app's own file, could not be read shows above the list,
  each on its own line, as does the line once an entry changed was no longer in intervals.icu.
  The rows come in groups, each under a small `Cap` heading: "Current and upcoming", then "Past 90 days"; entries
  that ended earlier sit behind a ghost "Show older (N)" button that expands them in place below it (then "Hide older
  (N)"). The older rows collapse again on a reload or an athlete change, but not after an edit among them.

## Narrow windows

- The page header keeps the athlete's name at every width; the detail after it, such as the plan, shortens first.
- The athlete switcher's line under the name is "You" (with "· coaching N" when the owner coaches others) or, for a
  coached athlete, "Coached by you" (QA-29).
- Below the Expanded width the sidebar becomes an icon rail; its athlete button shows the avatar, the first name
  (ellipsized) and the chevron.

## Phones

The browser has two more window classes (`WindowClass`, from `LocalWindowSize`): **phone**, under 600 dp wide, and
**short**, under 480 dp tall and wider than tall, as a phone held sideways. The desktop app's minimum window (640×600) is
neither, so phone layouts never change a desktop render; `Breakpoints` keeps its values. Short counts the window's height
without the on-screen keyboard (`ScreenInsets.keyboardResize`, where Android's `interactive-widget=resizes-content`
shortens the page while typing), so a keyboard never swaps an upright phone's bottom bar for the rail, and its field's
focus with it.

Phone layouts are shared code, chosen by the window's class and never by platform: both desktop and web use the one
`PhoneFrame` (bottom bar or rail, top bar, athlete sheet), the Calendar's agenda pieces
(`CalendarPhone.kt`), `AdaptiveSheet` and the sign-in page (`SignInFrame`), so a desktop window at a phone's size gets
them too. Only platform services stay per platform: the browser's safe area and keyboard (`LocalScreenInsets`, zero on
the desktop), storage, sign-in, and the tooltip primitive (Material's on the web, `TooltipArea` on the desktop). Touch
is told apart from a mouse in shared code (`PointerKind`), from each press's pointer type.

- On a phone the sidebar and footer give way to a bottom bar of four tabs (Dashboard, Calendar, Plan, Suggestions with
  its count), each an icon over its label, 56 dp tall above the safe area. A short window has a compact rail instead:
  the avatar, then the four tabs as icons, scrolling when it is too short, so nothing is clipped.
- Each page's header becomes a top bar that scrolls with the page: the title, the athlete and plan on one muted line,
  and the athlete's avatar at its end, with its attention dot when another athlete needs attention. The page's actions
  sit beside the title when they take little room, else on their own row under it, so none is ever squeezed.
- The avatar opens the athlete sheet (from the bottom): the athletes to switch between, then Settings, Time off,
  Download desktop app and Privacy, then the connection status and when the data was last read. Settings opens only
  from here. "Desktop app recommended" moves to the end of Settings; the Dashboard's note about plan settings known
  only to the desktop app is one line above the page, which ✕ hides for the session.
- The page keeps clear of the browser's safe area (`viewport-fit=cover`, read through `env(safe-area-inset-*)`), and the
  bottom bar gives way while the on-screen keyboard is up or a field has focus, so it never covers what is typed.
- After a touch, hover tooltips stay off (and any showing closes) until a mouse moves again; a tooltip's text is also
  its control's accessible name.

In a phone or short window every control is a touch target (G4): at least 48 dp (`TouchTarget.min`), never under
44 dp (`TouchTarget.floor`).

- `AppButton` is 44 dp tall and 48 dp wide at least, and can fill its row (`fullWidth`); `IconAction` keeps its 36 dp
  face inside a 48 dp hit area; `Segmented` options are 44 dp tall; `SelectButton` is 44 dp; inputs are 48 dp tall,
  and a secret field's eye and a date field's calendar icon take a 48 dp area at the field's end.
- `AppMenu` (so every `Dropdown`) opens as a sheet from the bottom, its rows the full width and 48 dp tall.
- `AdaptiveSheet` is a dialog at desktop sizes and a full-screen sheet in a phone frame: ✕ and the title at the top, the
  content scrolling, and its actions stacked full width in a bar pinned at the foot. ✕, Back and Esc decline, as
  Cancel does. The review before replacing a plan uses it, so Apply and Cancel are always in view.
- A `DataTable` can be a list (`list`): each row its name, with its tags, over the other cells joined by " · ". Recent
  runs and the plan builder's hard efforts are lists on a phone, so no cell is cut to a column.
- On a phone `Panel` padding is 14 dp, the page padding and section gap 16 dp (`PhoneSpacing`), a `PanelHeader`'s period
  takes its own line under the title, the Dashboard is one column (Today, this week, the season, the weekly chart,
  readiness, Fitness, then suggestions, recent runs, paces and the week ahead) with a smaller headline figure and
  countdown, and a bar chart's value labels thin out, counting back from the last bar, rather than meet.
- A short window's page header is the phone's top bar too, so its actions wrap under the title rather than squeeze.
- `ConfirmDialog` is a full-screen `AdaptiveSheet` in a phone frame. A page's notes on what the web can't know fold into
  one `Disclosure` line, "About changes made here". A time-off row keeps its two lines; Edit and Delete are in its ⋮
  menu, and Delete still asks first.
- Suggestions: a card's foot is Reject and Accept (or Apply) side by side, half the width each and 12 dp apart, then
  Copy for AI; the filter pills wrap; the injury report's fields stack full width.
- The plan builder's form folds into Basics (open), Availability, Volume and Fitness anchor, each a 48 dp row with a
  one-line summary; a section holding an error stays open. The hard efforts open as a full-screen list. Create only and
  Create and apply sit in a bar pinned above the bottom tabs (`planActionBar`), with why they can't write yet or the
  preview's weeks and runs; Create and apply still opens the review before anything is written.

The Calendar in a phone or short window is an agenda, day by day (`CalendarAgenda`), with no month grid and no switch
to one; a tablet and the desktop keep the grid.

- The top bar keeps the month, ◀ ▶ and Today, pinned above the agenda, which scrolls under it (`Page`'s
  `pinnedHeader`); Refresh and the plan picker scroll with the agenda. On open, and on Today, today's week is brought to the top of the agenda (unless it is the month's first);
  another month starts at its top. Each week starts with a header: its days ("7–13 DEC"), its distance done against
  planned with the bar between, and "1 of 5", "2 missed" or "Rest week".
- Each day is a row: its weekday over its date, today's in a disc, then its workouts as cards (`AgendaSize`), drawn as
  the grid's chips are: tinted done with a check, outlined planned, dashed and struck through missed; the zone, title,
  kind (and any off-target miss, with its warning triangle) and the distance or time. An empty day of a week with a plan
  says "Rest"; a sick, injured or limited day's workouts are faint, as on the grid. A span's tinted row (its label and
  days, a chevron) stands before the first of its days each week, and the days it covers carry a stripe of its colour.
- A tap on a card or a span's row opens its detail in a bottom sheet (`BottomSheet`, whose `Panel`s draw bare through
  `LocalPanelBare`) in place of the docked or overlaid drawer: the shared workout detail with Move to… and Delete,
  the span's, or the time-off editor. Move to… opens the date picker at once, then the same checked move with Save and
  Cancel. A tap outside, Back or Esc first closes an open picker, check or editor, sending nothing, then the sheet.
- On empty day space a tap opens the day's time-off editor, as a click does; a long press (the platform's timeout,
  nothing consumed before it, so a swipe still scrolls) then a drag marks days, and once let go a bar pinned under the
  page offers them: "12–15 Dec · 4 days", **Mark away** (a Holiday), **Injury** and Cancel, the first two opening the
  editor on those days. A card lifted by a long press and let go on another day's row (tinted while over it) opens the
  same checked move as a drop on the grid: a loose workout's, or a plan workout's with its plan checks. At a tablet's
  width the grid's chips lift the same way by touch.
