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
