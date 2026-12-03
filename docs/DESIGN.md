# Design notes

Colour carries data and state only. Every role keeps one hue in both themes: dark mode keeps the original bright
accents, and light mode uses the matching Catppuccin Latte colour. The values live in
[Theme.kt](/src/main/kotlin/com/runningcoach/ui/theme/Theme.kt); screens read them through the theme, never as literals.

## Colour roles

| Role | Dark | Light | Purpose |
|---|---|---|---|
| `hairline` | #3A3A52 | #DDDDE8 | 1 dp borders and dividers instead of shadows (the Material `outline` slot) |
| `spanInjured` | #FF8A9A | #E64553 | An INJURED calendar span: a tinted bar across every day it covers |
| `spanSick` | #60A5FA | #1E66F5 | A SICK calendar span: a tinted bar across every day it covers |
| `spanHoliday` | #2DD4BF | #179299 | A HOLIDAY calendar span: a tinted bar across every day it covers |

A span bar is the role's colour at 24% behind its label ("Injured · Calf strain"). The label shows on the span's first
day and at the start of each week row it continues into. Planned workouts on a day an INJURED or SICK span covers keep
their chips at 40% opacity; a holiday alone leaves them as they are.
