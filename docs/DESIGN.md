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
| `spanHoliday` | A HOLIDAY calendar span: a tinted bar across every day it covers |

A span bar is the role's colour tinted at `SPAN_TINT_ALPHA` (components/Data.kt) behind its label ("Injured · Calf
strain"). The label shows on the span's first day and at the start of each week row it continues into. Planned
workouts on a day an INJURED or SICK span covers keep their chips, drawn at `DE_EMPHASISED_ALPHA` (CalendarScreen.kt);
a holiday alone leaves them as they are.

## Sizes

Spacing and icon sizes are tokens in [Spacing.kt](/src/main/kotlin/com/runningcoach/ui/theme/Spacing.kt), never
literals: `Spacing` for every padding and gap, and `IconSize.inline` for an icon set in a line of text or a button
(check marks, chevrons, arrows, button icons).
