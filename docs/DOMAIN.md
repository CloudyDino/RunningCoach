# Domain notes

How the coach reasons about plans, paces and the intervals.icu API, in this project's own words. Each entry links
the code that implements it and the test that pins it. Sources are cited by book and chapter only.

## Shared plan details and browser editing requirements

The `runningcoach:v1` folder description block shares plan intent, the selected generated-plan fitness anchor and VDOT,
and plan-specific volume-ceiling overrides across devices. V1 readers accept both the original default-filled payload and
the compact encoding; new shared fields are optional in v1. A strict older reader rejects a block with unknown fields
and will not overwrite it. An older desktop Realign that creates a replacement block without the newer fields can drop
that plan's shared ceiling override and fitness anchor. Moved workout dates, accepted deviations, event-to-workout
dropped-link mappings, deletion bookkeeping and the write journal stay device-local. A record recovered from the folder
is not evidence that local history exists. A differing local goal without an old pending marker is treated as an
unsynced edit and takes precedence on that device; shared ceiling values remain authoritative unless that ceiling has a
pending local edit. Updating the block on subsequent plan-detail edits is guarded and verified; if it fails, local
changes remain and a notice says shared details are stale.

On the web, an owned folder without complete valid shared details can be checked as an external plan after the user
chooses its training method and starts browser-local history. The same external-plan checks and hard blocks as desktop
apply; missing generated intent is not guessed. The workout card explains this limitation. On a later load, complete
valid generated details replace the external intent while keeping that browser's moves, accepted deviations, dropped
links, deletions and history start date. If an upgrade fails, the already-read browser record remains visible and the
upgrade is retried on a later load. Away periods and legacy injury reports remain local and are not migrated
automatically. New Suggestions injury and illness reports are shared SICK/INJURED calendar events whose external IDs
are exactly `runningcoach:injury:v1:active:<id>` while unresolved, or
`runningcoach:injury:v1:resolved:<yyyy-mm-dd>:<id>` after resolution. The event covers its start date through the day
the report is entered. Its availability is NORMAL by default; if the user chooses UNAVAILABLE, that restriction applies
only over that reported span. The active marker, not the event's end date or availability, keeps the report active on
every device; the app does not extend the event or write in the background. Resolving on date D sets its inclusive last
day to max(start date, D minus one day) and records D in the resolved marker. Deleting the event in intervals.icu
deletes the shared report. Marked reports are read back ten years so older unresolved reports can still be resolved;
reports older than ten years are outside the shared history window. Routine analysis, generator and time-off calendar
reads keep their normal date range; a separate SICK/INJURED-category read finds older marked reports without fetching
the full calendar history. Hard-effort ticks and manual results remain local to the plan builder. A generated plan's
shared anchor supplies its plan-pace bands, not the current threshold/realign
fitness; older and external plans retain their local-anchor fallback. Generated-plan ceiling overrides are shared.
Without an applied generated plan, ceiling edits remain a local fallback; legacy local ceilings are not migrated
automatically.

Read-only views use valid shared details when available. Without complete details for the applied plan, the web Dashboard and
Calendar derive planned distances, paces, plan week, season, weekly split and ceiling from the plan's workouts exactly
as the desktop does without a plan record (walks counted, the default method), refined by a valid shared details block
where one exists. A short muted note explains that default-based planned figures may differ. Edits still need the details
or an explicit method choice, as above.

Planned detail edits must PUT only the matching folder's id, name and updated description from a fresh folder-list GET,
then compare every field of the full folder on read-back. Folder responses can include a share token; do not log or persist
the raw document in the recovery journal. The public API schema does not guarantee that omitted fields are preserved.
A user-run disposable-folder check found that the narrow PUT preserved all other fields and both workouts, and the
description read back exactly. A full-document PUT did not apply children but changed `rollout_weeks` from zero to null.
Sending a null description did not clear the existing description; read-back detects that mismatch. This check does not
establish a size limit or byte preservation for every description. Automated tests must not use real credentials or call
the live API.

## Device-local and shared data

| Data | Owner |
| --- | --- |
| intervals.icu profile, athlete list, training-plan application, calendar events, workout library folders/workouts and shared plan-detail block | Shared through intervals.icu |
| New SICK/INJURED reports with `runningcoach:injury:v1:*` identifiers | Shared through intervals.icu calendar events |
| Away periods, rejected suggestion fingerprints, moved/deleted workout bookkeeping, dropped-link mappings, accepted deviations, legacy injury reports, hard-effort ticks and manual race results | Device-local preferences |
| A plan's intent, method, race/volume settings, generated fitness anchor and explicit ceiling in the validated `runningcoach:v1` block | Shared through the plan folder |
| A folder with no `athlete_id` | Unowned on every platform; its stored record and shared details are not read, and it is never eligible for a write |
| Browser write intents, reservations and uncertain-request journal records | Device-local IndexedDB; never proof that a sent request cannot still arrive |
| Display choices and remembered credentials | Device-local; credentials stay in the desktop keychain or browser storage |

| Move and delete input | Required source or conservative treatment |
| --- | --- |
| Owner, athlete, applied folder, sharing, folder start, workouts and linked events | Fresh intervals.icu reads; verify identities and application again under the write guard. Never identify an unlinked event by date or name. If browser history cannot map it, refuse the affected edit. |
| Athlete's today, completed runs, race events and availability events | Read from intervals.icu, using the athlete's valid time zone. Refuse when a required read or the time zone is unavailable. |
| Training method, plan type, race date and walk counting | Read a valid identity-matched folder block; otherwise use local details or refuse web edits that need them. Do not infer missing intent. |
| Device-local settings and shared plan details | Read availability events from intervals.icu and local web Settings. Away periods and legacy injury reports remain local; new Suggestions injury/illness reports use shared marked SICK/INJURED events. Hard-effort ticks and manual race results remain local to plan building; a shared generated-plan anchor supplies plan-pace bands, not current threshold/realign fitness. Generated-plan ceiling overrides are shared in the folder block; no-applied-plan settings and legacy local ceilings remain local fallbacks. Other operations must not treat an empty list as proof the information never existed: use a conservative default only when safe, otherwise refuse. |
| Runs per week, volume ceiling, progression basis and generated intent | Read from the validated folder block or local record. An explicit plan ceiling (including an explicit clear) takes precedence; for older records, preserve the existing local ceiling then stored peak then highest-week fallback. Unknown intent is not a generated plan's default; refuse an operation if its check cannot be made conservative without it. |
| Moved workouts, accepted deviations, dropped-link mappings and deletion bookkeeping | Stay device-local; accepted deviations from another device may be flagged again. Missing prior mappings are not permission to guess event identity. |
| Reviewed state, unfinished writes and verification | Recheck the preview against fresh reads, record a durable reservation before sending, then reconcile without blindly resending. If the journal is lost, a previously sent request may still arrive after a fresh read. |

## Plan rules (§6)

The rules engine only reads; every rule proposes edits that the athlete accepts or rejects one by one. An active
injury report silences every rule except rule 8.

Every automatic trim and rule 8 injury cut takes its reduction from running steps only; walk steps stay as written,
even when the plan's volume measure counts walking.

Decision: plans are read by their step labels, not their paces. A step's zone comes from its label (`easy`, `long`,
`warm up`, `cool down`, `jog`, `walk`, `walk back`, `T`, `I`, `R`, `sub-T`), from rest intensity, or from a `stride`/`hill`
label; its pace is never matched to the nearest band of a guessed anchor. A plan is fully labelled when every paced
step is a rest or carries one of these labels (or `race` or an injury-cut marker), as the app's generator and rules
always write them. Only a fully labelled plan gets writable suggestions. Any other plan (built by a script, imported or
hand-edited) is external: every suggestion on it is advisory, with a note that the app did not build it. A fully
labelled plan whose paces were changed by hand still reads by its labels, and edits use the plan's own labelled
paces. A generated plan's shared details store the chosen anchor (source, date, effort and VDOT); analysis uses that
anchor and VDOT for plan pace advice. A projected anchor is retained for Realign, while threshold advice and writes keep
using a current real effort. Before the requested start, the Dashboard paces card says "Paces from <start date>".
Hard-effort ticks and manual results remain local and are used by the plan builder. Older blocks and external plans without an anchor retain the previous local
anchor behaviour. Verification after an Accept checks labels, structure and units, not anchor bands. See
[WorkoutClassifier.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutClassifier.kt) and
[WorkoutClassifierTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutClassifierTest.kt).

### §6 rule 0: Return after a layoff

After a stretch of run-free days, the same number of days that follow it are a return window. After 6 to 28 days,
each run in its first half is capped at about half of the athlete's usual per-run volume before the break, and in the
second half at about three quarters; after more than 28 days the window runs in thirds, at about a third, a half and
three quarters (see Layoff return and Long-break return below). Paces stay where they were: a short break costs little
fitness, so the goal moves instead of the paces. Without a complete week before the break there is no baseline, and
only advice is given (Daniels' Running Formula, ch. 9).

Decision: a past day is missed when it has no counted run, or when an UNAVAILABLE SICK or INJURED span of the
intervals.icu calendar covers it, whether or not runs were recorded on it; a span without an availability field is
UNAVAILABLE. A counted run is a Run, TrailRun or VirtualRun with a distance. A day holding only another activity is
missed, and so is one holding only a Strava stub (below): it may hide a run, but nothing the API shares says so, and a
layoff card the athlete can reject is the safer mistake.

Decision (user, QA report 2026-12-05): a day the applied plan built here prescribes as rest is not missed when the
athlete did the planned runs around it. From the plan's first day (its requested start, else its first workout; for a
Post-race plan the day after its race, as the recovery's run-free days start there, batch A COR-5), a day
holding no workout of the plan is kept rest when the plan's workout before it, if any, has a counted run on its day,
and so has the one after it, unless that one is due today or later. A Post-race plan's run-free first days and every
rest day of a plan followed as written therefore never make a layoff, while a planned run not done leaves itself and
the empty days beside it missed, so a real layoff counts in full. A plan not built here, or not applied, gets no such
reading. SICK and INJURED days stay missed whatever the plan says. `app default (no book source)`

Decision (user report, 2026-12-05): intervals.icu's API returns an activity imported from Strava as a stub: its `id`,
`start_date_local`, `source` `STRAVA` and a `_note` that Strava activities are not available via the API, with no type,
name or figures. An activity without a type is never a run: it is left out of Recent runs, run counts, volume, the
hard-efforts list, anchors and the analysis, and pairs with no planned workout (a stub has no `paired_event_id`). The
calendar shows it as a neutral "Strava activity" chip that says its details aren't shared through the API. Recent
runs lists runs only (Run, TrailRun, VirtualRun), never a typed walk, yoga or strength session. `app default (no book
source)`. The layoff is the latest stretch of six or more consecutive missed days, so a span counts together with
the run gap it lies in or touches, and separate stretches never add up. With no runs from 20 to 30 Nov and SICK 24–27
Nov that is 11 days; with a run every day it is 4, too few to trigger the rule. A NORMAL or LIMITED illness span, a
HOLIDAY span and an away period add no days of their own, and neither does an away stretch the plan was built around.
A plan realigned around a layoff, whose record stores it, already returns from it, so rule 0 then gives only its goal
card. A plan built after a layoff ended was built from the fitness the layoff left, so it has nothing to return from:
its record stores the day it was created or rebuilt by a Realign card (a shifted plan and an Away card's revision,
which change only some weeks, keep the replaced plan's), and a layoff that ended, a day before today following it
unmissed, and whose last day is before that day gives no rule 0 card and no Realign card. A layoff through yesterday
may still be running, so it still does whatever that day, as does one running on to that day or starting after it,
and a record from before that day was stored returns from every layoff.

Decision: a plan's race goal is an optional time kept in the app's plan record and in shared folder details; the
intervals.icu race event is never changed. A goal edit is saved locally first, then a guarded folder update preserves
the other folder fields and verifies the complete read-back. If it cannot be verified, the local edit remains and a
quiet notice says the shared details are out of date. With a goal set, the rule's goal card moves it 1% per full week
missed, rounded half-up to the whole second (52:00 after a 10-day layoff becomes 52:31); pace bands never move. The move
is always taken from the goal as it stood before that layoff: the plan
record keeps that goal with the first and last day of the layoff it was moved for, and any layoff sharing a day with
those moves from it again. So accepting again, a layoff that runs on, or one whose first day shifts (a SICK span added
later, a run arriving late) never moves the goal twice for the same days. Past four weeks the card asks for a new race
instead. With no goal set there is no goal card: the rule's other cards say nothing of a goal, and a goal can be set
or changed at any time from the plan view on the Suggestions page. A goal is at most 24 hours.

The browser goal-edit primitive reserves both the plan's local record and the folder before checking the reviewed record;
it saves locally under that reservation, then journals the folder PUT before sending. A changed record is
refused, and an uncertain folder PUT keeps both resources reserved until the user checks and releases it.
On the web, Suggestions offers manual goal editing and the goal-adjustment card. A pending folder change is listed
there for every athlete; only the selected athlete's change can be released after checking intervals.icu. The panel
warns that the earlier request could still arrive after release. A local goal may already be saved even if syncing fails.

Source: [LayoffRule.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/LayoffRule.kt),
[CalendarMonth.kt](/src/commonMain/kotlin/com/runningcoach/ui/CalendarMonth.kt),
[DashboardHolder.kt](/src/commonMain/kotlin/com/runningcoach/ui/DashboardHolder.kt)
Test: [LayoffRuleTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/LayoffRuleTest.kt),
[MonthGridTest.kt](/src/test/kotlin/com/runningcoach/ui/MonthGridTest.kt),
[DashboardHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/DashboardHolderTest.kt)

### §6 rule 1: Weekly volume ceiling and progression

Each week from today is held to the effective ceiling and to the volume the progression rule below allows it, races
left out of the latter; a race longer than the athlete's current week is left out of the ceiling too (see Low-volume
race week). For an applied generated plan, an explicitly set plan-specific ceiling takes precedence. An explicit clear
ignores the local setting and falls back to its recorded peak, then its highest week; without an explicit setting, the
same peak-then-highest-week fallback applies. An applied external or older plan without a configured override uses the
existing local ceiling, then its stored peak, then its highest week. A non-applied plan sets no ceiling. Without an
applied generated plan, a Settings ceiling remains local and is the fallback when a later plan has no explicit
override. Never use the athlete's past maximum. The allowed volume depends on the plan:

- A plan the app generated stores the progression basis it was built from: current volume, the longest recent run
  and whether the user typed the starting weekly volume. Rule 1 rebuilds the generator's levels from that basis, holds
  included, from full week 1, so the app's own step-ups are never flagged, and later changes in the athlete's history
  (a lower current volume, an edited current volume) cannot flag them either. A plan built before 2026-12-15 keeps the
  levels it stored, but its weeks are held to the weekly build-rise cap like any other, with no exemption for its
  older, faster rises.
- An external plan, or a generated one whose record predates stored bases, is judged by the basis computed at
  analysis time, walked from the first week ending today or later. The athlete starts at current volume, held long
  enough to rise once; a week may rise past its level only after the level's hold, and by at most one level, so a plan
  rising a step every week is flagged from its second rise. A week over its allowance counts as cut to it, a rise
  starts a new level, and a lower week counts toward the hold. Without a current volume the first week sets the level.
  A partial lead-in counts as if it had every weekly run. Its suggestions are advisory when the plan is not fully
  labelled, as for every rule.
- Either way, a full week is also held to 30% over the full week before it as planned, a down week counting as the
  week it replaced (see Weekly build-rise cap), and each level rises at most 30% of the one before. A week rule 1
  does not judge (a calendar week the schedule only partly covers, a down week or the week after it), an empty week
  and a week holding an unreadable run set no cap for the week after them. Walked from a basis, a week rises from the
  larger of the week before and the level going in, so a cutback no record marks as a down week is read as one (user
  review 2026-12-14).

Decision: a plan the app built records its intent: its down weeks and its away, limited and return-window days. Rules
1, 2 and 5 leave out each down week, the week after it and every week holding one of those days, since the generator
shaped them on purpose (the move check holds a down week and the week after it to rule 1, see Moving workouts); a
limited weekday of the run pattern exempts no week. A revised or realigned plan's record stores the levels rule 1
holds it to (see Revised folders).

A week passes its allowed volume, and the ceiling, by at most the rounding tolerance below. Decision (QA report,
2026-12-05): the ceiling used to allow nothing, and a plan the app built with its peak weeks exactly on the ceiling was
then cut on its first analysis, as its timed steps (strides, recoveries) read back at the whole-second paces the
workout text states measure a few metres longer than the generator's estimate.

Decision (user, 2026-12-07): a week over its limit gets one card, titled by the week ("Week of 8 Feb: 48.2 mi
scheduled, 37.5 mi allowed"), that brings it down to the limit itself and lists every workout it changes, each with its
cut, before and after, and the week total before and after; one Accept applies them all. Its reason names the week by
weekday and date and how far over the limit it is ("Week of Mon 8 Feb has 48.2 mi scheduled, 10.7 mi over the 37.5 mi
ceiling"), then says in plain sentences why that limit holds: the weekly level going in and whether the progression
rule holds it or allows one step up and by how much, a part week's share and its races on top, or the ceiling and the
racing it leaves out. The cut is spread in a fixed order, one tenth (a minute in a time plan) of easy running at a time,
so the week lands on the limit itself: never over it, and under it by less than the last tenth taken. First, what a run
must lose anyway: on a calendar schedule, a run over the per-run step; and a long run rule 2 would flag (a plan week
past the method's non-consecutive exceptions, or a calendar week of 4 or more runs over the share) is cut to the share
of the limit. Then the easy runs, in proportion to their size, none below 2 mi in a mile plan or 3 km in a kilometre
plan (app default (no book source); never below the method's shortest run, which is a time plan's floor); an easy run
already at or below it is left alone, and one that stops at its floor leaves the rest to the others. Then the long run.
Then the sessions, each keeping its work and at least the method's shortest run of warm-up and cool-down. Decision
(review RR-1): a step's zone is read exactly as the schedule was classified, its label first: a T, I, R or sub-T step
is work at any pace, and an easy, long, warm-up or cool-down step is easy running at any pace, so an easy run paced
like a marathon is still an easy run and is trimmed as one (its pace card says the pace is too fast); on a calendar
schedule only an unlabelled step is read by its pace, so an unlabelled tempo is work and is never cut.
No cut leaves the week's longest run shorter than a later week's run, within its per-run limit now, steps up from: the
week's own runs, cut by the same card, never stand in for it. A long run is never left over its share of the week as
cut: when the cuts so far leave it over, it gives up more, and the other runs get back what the week then no longer
needs to lose; the card says the long run is cut alongside the easy runs for its share. When the long run can't get
there (its floor, steps that never shrink, or a later week's step-up), the card says so and rule 2's own card on it
still shows, though no rule 1 card on it does, as the week card already makes its cut. Its figures add up as shown: each row's cut is its before less its after, each to a tenth, the card's cut
their sum, and the week it comes to the scheduled week less that cut; the spread keeps cutting until that shown week,
too, is at or under the limit as shown. A plan week rule 2 excuses (an exception or a recorded away week) is held only to its long run's share
now, so the cut never makes it worse but need not fix what rule 2 allows; a lead-in, a plan type without long runs or
a week of too few runs is held to no share. Every run loses only its top-level easy running; races and the workouts
the rules never edit are left alone. A rule 1 or rule 2 card about a run a week card still shown changes is dropped, as
the week card already cuts it; once the athlete dismisses the week card, those cards come back, and a plan's checks
(the plan builder's and Realign's) always report rule 2 by its own finding. Only when the runs left cannot take the
rest, every one at its floor, held for a later week, or without steps to edit, does the card say what is left over and
why, and with no run to cut it is advice alone (Daniels ch. 4; Copeland ch. 4; Daniels ch. 13). A change whose text can't be rewritten exactly is
listed for the athlete to make in intervals.icu, and the card says how far short of the full cut Accept leaves the
week until they do. Decision (user): the rebuild-style single card was chosen over one card per workout; fingerprints
hash every change, so a card dismissed before this change, of one trim, does not hide the new week card. A run longer than the
per-run step allows, from the same basis, gets an advisory only; without a current volume only earlier plan weeks
bound it. A down week counts as the week it replaced, and a week an accepted Away card changed as running at least the
longest run it held before, which the revised plan's record keeps: the weeks the card left were built from it.

Source: [VolumeRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 2: Long-run share

A long run should stay within a fixed share of its week. A plan may break that limit in a couple of weeks as long as
they are not next to each other; any other offending week has its long run shortened to the share of the rest of
the week, or gets an advisory when easy running cannot absorb the cut. A low-volume week of too few runs is held to
an even split instead (see Low-volume long-run share). A week of three or more runs with no long run labelled takes its
strictly largest easy run as its long run; the race week of a plan RunningCoach generated does not, as its runs are
known easy runs and shakeouts, while an external plan's race week does, so a real unlabelled long run there is judged
(here and by rule 8).

A Daniels plan built by the mileage bands (see Daniels mileage bands) stores the longest run any of its runs may take:
150 minutes at the slow end of its E band, or, where that is less, its current weekly volume shared over its runs. In
every week, rule 2 holds such a plan's long runs to that run, and in a week of 40 mi or more, with at least 4 runs not
held to a day's cap, to 25% of the week, give or take the rounding tolerance (Daniels DRF ch. 4), on top of the 35%
share; its cut names whichever limit binds. Every other plan, existing ones and Singles plans included, is judged by the 35% share alone.

Source: [VolumeRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Source: [WorkoutClassifier.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutClassifier.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt),
[WorkoutClassifierTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutClassifierTest.kt),
[DanielsBandsTest.kt](/src/test/kotlin/com/runningcoach/domain/DanielsBandsTest.kt)

### §6 rule 3: Per-session quality caps

For the distance-based method, a single session's threshold, interval and repetition work are each capped at a share
of that week's distance, and threshold work also has a time cap per session. An over-cap session loses repetitions
until it fits; when no repetition count fits, an advisory is given instead (Daniels ch. 4; Copeland ch. 4).

Source: [QualityRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 4: Phase order before the race

The training block moves from fast repetitions through intervals to threshold and race-pace work. Interval work
planned in the last few weeks before race week is re-paced to the plan's own threshold pace, so there is no VO2max
peak right before the taper (Daniels ch. 13). Only a Race plan's Checks card shows this check, as no other plan type
has a race week.

Source: [QualityRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 5: Peak then taper

Volume should peak in the week before the plan's taper weeks and fall every week after that, while intensity stays;
how many weeks out that is follows the race distance (see Taper by race distance), and the Checks card names it, as in
"Volume peaks 2 weeks out". A week that builds past the peak, or a taper week that does not drop, gives one advisory;
matching the peak is fine (Daniels ch. 13). Race week is judged by its training, the race left out, and another race
only when it is longer than the athlete's current week (see Low-volume race week). The plan's record stores its taper
weeks; a plan that states none, an external plan or one with no record, is judged by the peak 3 weeks out. Only a Race plan's Checks card shows this check.

Source: [VolumeRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 6: Quality days per week

Hard days need easy days between them. The distance-based method allows one quality day a week; the time-based
method allows two, or three for athletes running six or more days. Extra quality sessions become easy running of the
same duration; races do not count (Daniels ch. 13; Copeland ch. 3).

Source: [QualityRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 7: Hill sprints and niggles

When the morning after a recent hill-sprint workout shows a raised injury score, the coming workouts drop their hill
sprints and keep their strides: hill sprints are the first thing an injury-prone runner gives up (Hudson &
Fitzgerald, Run Faster; Copeland ch. 7).

Source: [InjuryRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/InjuryRules.kt)
Test: [InjuryRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/InjuryRulesTest.kt)

### §6 rule 8: Train around an injury

While an injury report is open, the week's quality sessions become easy running of equal duration, hill sprints go
while strides stay, and the next long run is shortened by a fixed amount. A recent raised injury score with no report
prompts the athlete to file one (Copeland ch. 7).

Decision: an UNAVAILABLE SICK or INJURED span of the intervals.icu calendar (a span without an availability field is
UNAVAILABLE) that covers today counts as an open report from its first day, and its reasons say "from your
intervals.icu calendar". A NORMAL or LIMITED one gives no rule 8 suggestion and no override. Once the span has ended
it counts as resolved. A span that an open in-app report starts within gives way to that report, so one injury never
gives two sets of suggestions; a resolved in-app report does not stop a span that still covers today. HOLIDAY spans
never count.

Source: [InjuryRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/InjuryRules.kt)
Source: [RulesEngine.kt](/src/commonMain/kotlin/com/runningcoach/domain/RulesEngine.kt)
Test: [InjuryRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/InjuryRulesTest.kt)

## Pace maths

### §6 rule 9: Single-run spike guard

Each run from today longer than 1.3 times the longest run of the 30 days before it (see Single-run spike guard) is
flagged. Its 30 days read the runs the plan's record stores, the athlete's activities up to today and the plan's runs
from today on by date; a planned run before today counts only as the activity it became. The Checks card and a move
preview read no activities, so there a planned run before today stands in for what was run that day. It holds a
Post-race plan's runs too, though rule 1 holds that plan's volume to nothing. Each run is judged after the runs before
it as the cards that can be written whole cut them, so accepting such a card raises none in a later week; a run a card
only advises on, which the athlete may never shorten, leaves every later run judged as written, as the verifier judges
it. Within a week, the card is first built with every easy or long run over the guard cut, and the week is judged
again, assuming only the cuts the card does make, while it would leave one of them uncut; that set only shrinks, so
the week settles. A week's easy and long runs over it get one card ("Run spike · week of 8 Mar") that trims each to
its limit, the stricter of the guard's and rule 1's per-run limit, and moves what it cuts onto the week's other easy
runs from today, each only as far as its own limits allow: its guard limit with the runs before it as edited, rule 1's
per-run limit, Daniels' longest run, a limited day's cap, and the week's longest other run, so the long run stays the
longest. What no easy run can take leaves the week smaller. Rows show a cut as − and an added amount as +. A session
or race over its limit, a run the rules never edit or whose text cannot be rewritten, and a run with no easy run to
take any of its cut get advice only. Rule 1's per-run advisory on a run the card covers is dropped, and while a rule 1
week card changes any run the card would change, the rule 1 card stands in for it; the card returns if the run is
still over once that card is accepted or dismissed. A card is written whole: when any of its changes can't be written
exactly it has no Accept, and its note asks the athlete to make every change themselves. Accept writes the card as
every week card is written, on desktop and in the browser alike. The Checks card's rule 9 row fails on an easy or long
run over the guard, not on a session or race; the verifier's run-spikes check FAILs on one and is INFO for a session
or race, and after a move or Accept only a week with a run over the guard that had none before fails it. A move
preview flags a week the move puts a run over the guard in. Shift later in Realign shortens each easy and long run its
return would put over the guard.

Source: [VolumeRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/VolumeRules.kt),
[PlanVerifier.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanVerifier.kt),
[Realigner.kt](/src/commonMain/kotlin/com/runningcoach/domain/Realigner.kt)
Test: [RunSpikeRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/RunSpikeRulesTest.kt),
[MoveCheckTest.kt](/src/test/kotlin/com/runningcoach/domain/MoveCheckTest.kt),
[RealignerTest.kt](/src/test/kotlin/com/runningcoach/domain/RealignerTest.kt)

### Pace: VDOT from a race

A race's distance and time give an average velocity. The oxygen cost of running at that velocity, divided by the
share of VO2max a runner can hold for that race's duration, is the race's VDOT (Daniels ch. 5). Paces and race
times are solved from the formulas at any VDOT the solver reaches, below Daniels' published table (VDOT 30–85, 4th ed.,
Table 5.2) too, so a slow runner is paced however slow. Only a VDOT below 10 or above 100 is refused, as no runner's
fitness: goal prefills return no prediction for it and plan validation points to the fitness anchor, naming the
10–100 range. User decision (no book source).

Source: [Vdot.kt](/src/commonMain/kotlin/com/runningcoach/domain/Vdot.kt)
Test: [VdotTest.kt](/src/test/kotlin/com/runningcoach/domain/VdotTest.kt)

### Pace: Zone paces

Each training zone runs at a fixed fraction of VO2max. Solving for the velocity whose oxygen cost equals that
fraction of the athlete's VDOT gives the zone's pace; easy and recovery are deliberately wide bands, while marathon,
threshold, interval and repetition paces get narrow bands around their centre (Daniels ch. 5).

Source: [Vdot.kt](/src/commonMain/kotlin/com/runningcoach/domain/Vdot.kt)
Test: [VdotTest.kt](/src/test/kotlin/com/runningcoach/domain/VdotTest.kt)

### Pace: Singles sub-threshold equivalents

The time-based method has no VDOT table of its own. Its short, medium and long sub-threshold reps are paced from the
predicted race pace over a matching race distance, with the band running from that pace to slightly slower; easy and
recovery bands come from the VDOT tables (Copeland ch. 4).

Source: [TrainingMethod.kt](/src/commonMain/kotlin/com/runningcoach/domain/TrainingMethod.kt)
Test: [TrainingMethodTest.kt](/src/test/kotlin/com/runningcoach/domain/TrainingMethodTest.kt)

### Pace: Anchor normalisation

A fitness anchor is a race, a run the athlete marked as a hard effort, or a result entered by hand; easy-run pace
never is one of those candidates. An effort close to a standard race distance is rescaled to that distance in
proportion to its time, so a slightly long course does not understate fitness.

Decision (user, QA report 2026-12-05): a Race plan needs no race result or hard effort. With no candidate, the plan
builder estimates the paces from the athlete's easy running. Their typical easy pace is the median moving pace of the
last 8 weeks' runs that are not likely efforts (races, marked hard efforts, workout names, or an average heart rate at or
above the threshold heart-rate floor, batch A COR-3), each at least a mile and 10
minutes, from at least 3 of them; the estimate is the lowest VDOT whose easy band holds that pace, so the pace is the
band's fast edge and the conservative side is taken. Daniels DRF ch. 4 puts E running at about 59 to 74% of VO2max and
ch. 5 sets the E band by VDOT, while ch. 2 and ch. 11 set paces from races and, without one, from a conservative
estimate. The estimate is the 5K that VDOT predicts, dated today, and always marked: the anchor section and the
checklist say "estimated from your easy runs", the preview shows the VDOT as estimated with a note, the plan record
stores it, and the Dashboard's Current paces says so, and that a new plan or Realign sets them from a race or hard
effort once there is one (a tick changes no written workout; batch A COR-4). No goal time prefills from an estimate, a
race result entered or a hard effort ticked replaces it, and the threshold card never reads it. A Realign rebuild of a
plan built from an estimate reads the same estimate while there is still no race or effort, so its card can be
accepted, the rebuilt plan marked as estimated too; a real race or effort, once there, takes precedence (batch A
COR-1). The 8 weeks, 3 runs, mile and 10 minutes are app defaults (no book source).

Decision (user, QA report 2026-12-05): a ticked hard effort that looks like an easy run shows "This run looks like an
easy run; paces from it may be too slow." beside it in the anchor list: its moving pace is within 30 s/mi (about 19
s/km) of the athlete's typical easy pace, also a moving pace, or slower, as a ticked 3 mi long run at 10:20/mi is for a
runner whose easy runs are at 10:00/mi (VDOT 27.9, easy from 12:36/mi). A race, flagged or entered by hand, never
warns: a novice's race can be run near their easy pace (batch A COR-2). It only warns; the athlete's choice stands. The
30 s/mi margin is an app default (no book source).

Decision (user, 2026-12-02): the default anchor is the best recent effort. Among the races, marked hard efforts and
hand-entered results of the last 12 weeks it is the one with the highest VDOT; with none there, the highest of the last
26 weeks (`LOOKBACK_WEEKS`). On equal VDOT the newer effort wins. The newest effort used to be the default, which let a
newer race-flagged run below race effort (a progressive or partial 10K, say) displace a faster 5K. The plan builder's
default, the threshold card and the current-fitness advice of the analysis all use this one default
(`AnchorSelector.defaultAnchor`); the user can still pick any candidate in the plan builder. `app default (no book
source)`.

Hard-efforts list: the plan builder lists the lookback's runs to tick as hard efforts, collapsed to the likely races
and workouts whatever their date (`AnchorSelector.likelyEffort`). A flagged race or tick always shows. Otherwise a run
shows for a workout-name hint (parkrun, TT, time trial, attempt, tempo, threshold, interval(s), rep(s), "N x",
fartlek, track, sub-T, VO2, progression, hill repeats/sprints, a counted hill workout, or the standalone name "Hills"),
unless its only race hint is in an easy-sounding name; a flagged race still shows. Easy-name hints are easy, recovery,
"long run" (not bare "long"), shakeout and walk. Those names do not veto hard pace or heart-rate evidence: the run also
shows when its average pace is at or faster than the slow edge of the anchor's marathon-pace band, or its average heart
rate is at or above the floor of the athlete's first intervals.icu heart-rate zone named for threshold (SubThreshold by
default). Runs under 1 mi or 10 min are also hidden without a positive cue; without an anchor the pace test is left out, and
without heart rate or zones the heart-rate test.
"Show all" lists every run. Thresholds and name hints are app defaults (no book source).

Source: [Anchor.kt](/src/commonMain/kotlin/com/runningcoach/domain/Anchor.kt)
Test: [AnchorTest.kt](/src/test/kotlin/com/runningcoach/domain/AnchorTest.kt)

### Pace: Recovery stripping

Standing or jogging recoveries inside a recorded effort are not race time. Their distance and elapsed time come off
the activity's distance and elapsed time, like from like; taking them off moving time would remove standing twice and
inflate the VDOT.

Decision (user report, 2026-12-05): an activity whose recorded intervals are all recoveries is taken whole.
intervals.icu types intervals by intensity against the athlete's threshold setting, so a steady time trial slower than
that setting comes back lap by lap as RECOVERY; stripping them left nothing, and a ticked effort silently gave no
anchor. Only an activity with at least one other interval has its recoveries removed. `app default (no book source)`.

Source: [Anchor.kt](/src/commonMain/kotlin/com/runningcoach/domain/Anchor.kt)
Test: [AnchorTest.kt](/src/test/kotlin/com/runningcoach/domain/AnchorTest.kt)

## Threshold setting

The threshold card compares the athlete's Run threshold pace in intervals.icu with the T pace of the current fitness
anchor's VDOT (Daniels ch. 5). It shows what it rests on: the anchor's name, date, normalised distance and time and
VDOT, that VDOT's T pace, the analysed plan's own labelled T band (left out with no plan analysed or no T-labelled
step) and the current setting.

Decision: the anchor is the default fitness anchor (see "Pace: Anchor normalisation"): the best race, marked hard
effort or hand-entered result by VDOT of the last 12 weeks, else of the last 26, timed by elapsed time, the same default
the plan builder offers. A slower newer race-flagged run (a progressive 10K, say) therefore no longer displaces a faster recent race the
plan and setting came from. The card names the effort, so the athlete can see which run it is and decline.

Decision: Accept writes the setting only after a confirmation that says workouts keep their explicit pace ranges and
only the zone colouring of past runs changes. It is offered only when the anchor is a race or marked hard effort
recorded as an activity in the last 26 weeks (a hand-entered result never changes the setting) and the athlete has a
sport-settings record covering `Run`. The write is `PUT /api/v1/athlete/{athleteId}/sport-settings/{id}` with
`recalcHrZones=false` and the body `{"threshold_pace": <m/s>}`, where `{id}` is the numeric id of that first `Run`
record (one record is shared by Run, TrailRun and VirtualRun) and only the fields sent change. It runs under the
athlete's write lock with the usual retry. Before the PUT, still under the lock, the write checks that the card is not
out of date: the athlete it was analysed for is still selected, the first `Run` record is still that id with the
threshold pace the card was built from (a change made in intervals.icu since is never overwritten), and the default
anchor as of today is still the card's (not unmarked, displaced by another effort or a hand-entered result, or past
the lookback). Otherwise nothing is sent and the card is analysed again. After the PUT,
`GET /api/v1/athlete/{athleteId}/sport-settings` must read back the sent value within 0.001 m/s; a value that differs is
reported as written but failing verification, like any other write. `threshold_pace` is always metres per second, whatever `pace_units` the athlete displays.
Sources: the intervals.icu OpenAPI at https://intervals.icu/api/v1/docs (`updateSportSettings`, `listSportSettings`,
`SportSettings.threshold_pace`); forum.intervals.icu "API access to Intervals.icu" (t/609, the partial-body PUT by id
or type), "[Not a bug] Run threshold_pace units" (t/123710, m/s) and t/130706 (a `{"threshold_pace": …}` PUT sets it).
In the browser the threshold card uses `WebThreshold.write` after the same
confirmation. It reserves the athlete's sport-settings record and preference partition, and records the change before
the PUT. A lost answer or a read-back that differs keeps it pending. Suggestions lists every athlete's pending
threshold changes with Check again and the explicit release, for the selected athlete only, and the record is not
written again until it is released.
See [QualityRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/QualityRules.kt),
[ThresholdWriter.kt](/src/commonMain/kotlin/com/runningcoach/app/ThresholdWriter.kt),
[RulesEngineTest.kt](/src/test/kotlin/com/runningcoach/domain/RulesEngineTest.kt) and
[ThresholdWriterTest.kt](/src/test/kotlin/com/runningcoach/app/ThresholdWriterTest.kt).

## Progression and volume

How far a plan may build each week, and the history figures it builds from. Every item names its book source (book
and chapter) or is marked as the app's own choice.

- **Future-start projection**: when a plan starts in a week after the current week, its starting history includes completed
  activities through today and the run workouts on the athlete's intervals.icu calendar from today through the day before
  the start. Calendar events are authoritative: moved workouts use their new dates and deleted workouts are absent;
  applied-plan workouts and loose planned runs both count. An event paired to an activity already completed today is not
  counted twice. Projected runs are measured like completed runs, then current volume, the recent longest run, the
  past year's biggest week and the run pattern use the same history rules below; calendar SICK, INJURED, HOLIDAY and
  away spans therefore keep their existing effects. History is measured as of the Monday on or before the start,
  dropping that partial start week. Coverage is contiguous from the current week: it counts when completed or planned
  runs exist.
  Restricted weeks are skipped without ending coverage; planned runs in a restricted week count, while an empty
  restricted week does not. An empty unrestricted week stops coverage, so later runs remain unknown rather than filling
  intervening weeks with zeros. The Monday after the last covered run week is the projection's as-of date, capped at
  the Monday on or before the plan start. At least one future week must be covered to use the projection; otherwise the
  app falls back to today's history. Completed and planned weeks can therefore combine in the four-week current-volume
  window. This contiguous-coverage rule and the partial-week choice are app default (no book source).
  When applying a later-starting plan, the replace confirmation uses the Monday on or before its requested start as the
  delete boundary, except that today's first changeable day takes precedence when later. Earlier workouts stay on the
  calendar so the athlete can complete them first; their calendar chips say "From <old plan name>" and remain uneditable.
  Today's-week and earlier starts use today's history without projection.
- **Starting weekly volume**: for a future start with at least one contiguous covered future week, the Starting weekly
  volume field shows the projected value as a hint and remains editable; a typed value overrides it. The longest recent run is calculated
  from the same history and used by the per-run progression guard and plan basis, with no user input. The run-pattern
  fields use the projected pattern until the user edits them. If the user selects a measured anchor, that selection is
  used as-is. A stored projected anchor keeps the measured anchor's source and has a separate `projected` flag, default
  false. app default (no book source)
- **Projected VDOT**: Daniels' Running Formula, 4th ed., ch. 2, “The Principles of Training,” advises raising VDOT by
  about one point only once the current paces feel comfortable, generally after 4–6 weeks. The app cannot know whether
  workouts feel comfortable, so its conservative app default is to show at most a one-point projected increase after six
  distinct planned quality-training weeks before the start; weeks overlapped by a restricting span do not count. It never
  compounds multiple increases from one plan, never raises an easy-run estimate, and never raises VDOT without a real
  fitness anchor. The candidate keeps the base anchor's date and source and is labelled projected, not measured; a newer
  real effort takes precedence in Realign. The six-week cutoff, one-point cap and assumption of comfortable planned
  quality workouts are app default (no book source).
- **Current volume**: the mean weekly volume, in the method's unit, of the last 4 completed Monday–Sunday weeks. A
  week that overlaps a LIMITED or UNAVAILABLE span (an away period, or a sick, injured or holiday event of the
  intervals.icu calendar) is left out whatever its volume, and so is a zero week that overlaps an in-app injury report.
  A week under only NORMAL spans counts, a zero one included; with no run in those weeks, or every week left out, there
  is no current volume. app default (no book source)
- **Recent run pattern**: the plan builder's runs per week, available days and long-run day start from the last 8
  completed Monday–Sunday weeks, counting at most one run a day. A week overlapping a LIMITED or UNAVAILABLE span, or
  with no run, is left out, and a week under only NORMAL spans is kept; with fewer than 3 weeks left the fixed defaults
  (5 runs, every day, Sunday) stand. The athlete's weekday availability, when it limits any weekday, comes first (see
  Training availability). Runs
  per week is the median of those weeks' run days, rounded half-up and held to 3–7. A weekday run on in at least 25%
  of the weeks is available; the long-run day, the weekday most often holding a week's longest run by distance (the
  latest of equal ones), is too. Too few available days for the runs a week adds the most-run other weekdays. They
  only fill fields the user has not set since choosing the athlete. app default (no book source)
- **Build from current volume**: every plan that builds starts full week 1 at the current volume (the starting weekly
  volume), holds each level its build hold (4 weeks, or 3 where a Daniels race plan shortens it), then rises by one
  build step: the least of the weekly runs times the per-session step, 30% of the level before and 10 steps. So 8.5 mi
  over 4 runs is held 4 weeks, then rises 2.55 mi to 11.05 mi, and 10 mi over 5 runs goes 10, 13 and 16.9 mi, 4 weeks
  each, whatever bigger weeks the athlete ran earlier in the year; only the new-territory cap reads those. User
  decision (2026-12-15): regain toward established volume removed; plans ramp from current volume (Daniels'
  return-after-a-break schedule remains in Layoff return). app default (no book source)
- **Build step**: a rise adds at most one per-session step per weekly run, and never more than 10 steps (Daniels
  ch. 13; ch. 4's "1 mile per run" a week, a Singles step being a mile's time at the E band's fast end), and never more
  than 30% of the level it rises from (see Weekly build-rise cap).
- **Weekly build-rise cap**: no full week rises more than the lesser of its runs' per-session steps (at most 10) and
  30% of the full week before it (30% cap: user decision 2026-12-14), in Daniels and Singles plans alike. A 6 mi week
  over 7 runs rises to 7.8 mi, not 13; each level is still held its weeks. The generator caps both: each build level
  rises at most 30% of the level before it, and each full week lands at most 30% over the full week before it as built
  (a down week counts as the week it replaced, so the week back from a down week is not held back by the down week's
  own, lower volume). The cap bounds where a week lands rather than lowering its target, so a
  week whose capped runs take volume is still raised toward its level. Exempt: full week 1, which rises from no full
  week; a week holding or after time away, a limited day or a return window, whose graded return sets it; a week after
  one the spike guard held after time away; a Post-race plan's recovery and rebuild; and the partial lead-in, taper
  and race weeks, which do not rise.
  Rule 1 holds every week to the cap too, reading the weeks as planned. A generated plan with stored levels rises from
  the full week before it as planned, so a week built at its level after a week cut by hand is flagged (user decision
  2026-12-14). An external plan, a calendar schedule and a generated plan without a stored basis are walked from the
  athlete's basis, and a week of theirs rises from the larger of the full week before it and the walked level going
  in, so a cutback no record marks as a down week (30, 21, 30 mi) is not flagged, while a jump past 30% of the level
  still is (user review 2026-12-14). A week rule 1 does not judge (a calendar week the schedule only partly covers or
  whose runs cannot all be read, a down week or the week after it), a week with no volume (a gap, or runs deleted in
  intervals.icu) and a week holding a run whose steps cannot be read set no cap for the week after them, as their
  volume understates the athlete's. The cap skips the week after an empty week, with no card ahead of it, since the
  athlete may still run that week unplanned; a real layoff is handled by rule 0 once it has passed (user decision
  2026-12-15). Rule 1's card cuts the week back within the cap ("The week before holds 6.0 mi, and no week may rise
  more than 30% over the week before it."), and the move preview flags a move that breaks it. The cap only lowers
  what a week may hold, so it adds no loop: the passes' bounds still only fall, and the spike guard's rebuilds still
  each lower a run's limit. A plan none of whose weeks or levels rises past 30% is built exactly as before. app default (no book source) for how the plan keeps it.
  Source: [ProgressionRule.kt](/src/commonMain/kotlin/com/runningcoach/domain/ProgressionRule.kt),
  [PlanGenerator.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanGenerator.kt),
  [VolumeRules.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
  Test: [BuildRiseCapTest.kt](/src/test/kotlin/com/runningcoach/domain/BuildRiseCapTest.kt),
  [ProgressionTest.kt](/src/test/kotlin/com/runningcoach/domain/ProgressionTest.kt),
  [MainPlanEqualityTest.kt](/src/test/kotlin/com/runningcoach/domain/MainPlanEqualityTest.kt)
- **Build hold**: each build level is held 4 weeks from the week it was first reached, the longer end of the book's
  range (Daniels ch. 4; Daniels ch. 13). A Daniels race plan whose 4-week plan falls short of its race's needs (see Plan
  fit) holds each level 3 weeks instead, the shorter end of the same range ("at least 3 or 4 weeks", Daniels ch. 4),
  when that plan, at its own default ceiling for a blank field or at the typed one, fits and builds further toward a
  need the 4-week plan misses (a higher peak counts only while the peak need is unmet), and, when a run cap keeps the
  long run short of its need (see Plan fit), only while the peak need is missed, the long run then counting as missed
  only below that cap, as more volume past the peak need cannot lengthen it to the need (user decision 2026-12-09); a
  level above the past year's biggest week still holds 4 weeks (see New territory), so the plan passes its own
  new-territory check, and a 3-week plan whose held weeks would break the away share (AC 29) is not chosen. The plan
  stores the levels it was built with, which rule 1 reads. Singles plans always hold 4 weeks. Choosing the shorter hold
  only when needed is a user decision (2026-12-08); the rest is the book's.
- **Daniels mileage bands**: a Daniels plan builds each week by its band, read from the week's target (its ceiling,
  level and per-run guard; a taper or race week takes the peak week's): under 25 mi a week is the Starter band, 25 to 40
  the Standard band, 40 and over the Upper band (Daniels ch. 4 and ch. 13 change the structure with weekly mileage; the
  25 mi edge is Pfitzinger FRR ch. 9's lowest tier, which readiness already uses). A Starter week holds a T session only
  once it has Daniels' minimum of 3 mi of T work (Daniels ch. 4); with T at most 10% of the week, no Starter week does,
  so its T sessions are run easy at the same volume, keeping the week's shape, and its R and I sessions stay. A Standard
  week is built as before. In every band, no run, session included, goes past 150 minutes at the slow end of the E band
  (Daniels ch. 4; applying it below the Upper band is a user decision, 2026-12-09, as going past it "is just increasing
  the likelihood of injury"). An Upper week also holds its long run to 25% of the week (Daniels ch. 4), rounded up to
  the next tenth where runs held to it rounded down could not carry the week, within the rounding tolerance rule 2
  allows; when the generator weighs whether a race plan's layout fits, it holds its weeks to the 25% only through the
  peak, as the taper and race weeks shrink around a kept long run (the weeks it builds still keep it); the long run
  still starts at 30% of the week and grows only as far as the easy runs need, each cap on top. The week's target is
  capped by what its runs can hold, never cut further: a week its cap holds under its target keeps what it holds, its
  sessions sized for that. A plan never cuts below current volume (user decision 2026-12-09): when current volume is
  more than its runs × 150 minutes, the cap is waived only as far as current volume shared over the runs needs, and the
  note adds "To keep your current [volume] a week on [runs] runs, this plan's runs go past Daniels' 150-minute cap,
  [cap] at your easy pace. With [n] runs a week, every run could stay within it." ("Freeing more days to run would bring
  them within it." where that is more runs than the weekdays not marked unavailable, "More runs a week would bring them
  within it." past 7 runs). A plan of 3 runs cannot keep each run under 25% of a 40 mi week, so it builds to just under
  40 mi, or, already at 40 or more, holds its current volume with the 25% waived (user decision 2026-12-08). The longest
  run the plan's runs may take is stored with the plan, so rule 2 and the Checks card judge it by the cap it was built
  with. Singles plans have no bands and no cap. The edges, reading a band from the target, running a Starter T session
  easy, rounding the 25% up, weighing the 25% only through the peak, and judging 25% within the rounding tolerance are
  app default (no book source)
- **New territory**: the biggest week of the past year is the largest completed Monday–Sunday week of the last 52,
  runs only; sick, injured and away weeks count like the rest, since time away only lowers a week. A Race or Base
  plan's default target stops at 1.5 × that week, as a training cycle's peak should rise no more than half over the
  last one's (Hudson RF ch. 6; Hudson RF ch. 7), but never below current volume; with no run in those weeks it is the
  safe-ramp peak alone, and a Maintenance plan stays at current volume. A notice and failing Checks row appear only when
  the plan's actually reached peak week rises above both 1.5 × the past-year peak and current volume, beyond rounding
  tolerance. A typed target above the cap alone does not warn if the plan cannot reach it; current volume already above
  the cap does not warn unless the plan rises above current volume. Each level above the biggest week is held 4 weeks
  before the next rise, the build hold above: hold a new load about a month before raising it (Daniels ch. 4; Copeland
  NSM ch. 4), and step into new territory, then hold there (Pfitzinger AM ch. 1). The Checks card confirms it on the
  plan's built levels, capped by the ceiling. The biggest week changes only the default target, never a plan built for
  a given target.
- **Per-run step**: no run is longer than the larger of the athlete's longest run of the last 4 completed weeks and
  the longest run in earlier plan weeks, plus one per-session step: 1 mi for Daniels, the Singles time step below
  for Singles, nor than the single-run spike guard below allows. The plan builds its long runs up from the per-run baseline, so full week 1's longest run may sit below
  that recent run. Decision (user, QA report 2026-12-05): that conservative start stays, and a Race or Base plan whose
  week-1 longest run is more than the rounding tolerance below the recent longest run says so in the preview: "Long
  runs start below your recent 3.0 mi and build up." app default (no book source)
- **Single-run spike guard**: no run may be longer than 1.3 times the longest run of the 30 calendar days before it:
  the runs completed before the plan (the 30 days of runs the plan's record stores) and, in a distance plan, a
  Post-race plan's race, then the plan's own earlier runs by date, those earlier in the same week included. Daniels
  compares distance, Singles moving duration; nothing compares load. A run with no run in its 30 days has no
  reference and only the per-run step holds it, so for a runner with no recorded run the plan's first run is free
  and every later one is held to the runs before it. The study found more injuries once a run passed the longest of
  the 30 days before it by more than 10% (Brandt Frandsen et al., *BJSM* 59(17):1203–1210, 2025, PMID 40623829);
  1.3 is the user's chosen limit, not a threshold the study set. Decision (user, 2026-12-14): the generator folds it
  into the per-run limit, the stricter of the per-run step above and 1.3 times the reference. A week is built as
  before; only when a run of it passes the guard is it built again under the stricter limit, at the most its runs can
  reach each at that limit (the weekly target's runs-per-week term with the folded limit), so the week is aimed at a
  volume it can hold, and a Daniels week reads its band from that target. Its limit is the lesser of a unit under the
  limit before and the limit of its first run over the guard, and 1.3 times the longest run before the week as of its
  first run day when a run can keep that; a later day's 30 days hold the week's own earlier runs, so a long run leaving
  the window then blocks nothing those runs cover. Each rebuild lowers the limit a whole unit or more, so the rebuilds
  end. The weekly level is not lowered: the
  next week returns to its level as far as the guard then allows. Weeks are guarded one by one from what was built,
  lead-in, down weeks, taper and race week (its kept long run too) included; a week as built before time away reads
  the plan without its time away, and a week as run reads the runs as dated, so a week after a long stretch away or a
  down week may be held lower than without it, and is then left out of the plan's shape and long-run share checks as
  the weeks around time away are; the plan stores those weeks, so rule 5 leaves them out of its peak's shape too, while
  rule 1 still holds them to their rise. Post-race recovery runs are shortened to the guard by date. A plan none of
  whose runs passes the guard is built exactly as without it: the weeks' shape bounds (no week above the peak) are first
  settled without the guard and the guarded build starts from them, so an earlier pass's run over the guard that the
  shape then lowered changes nothing. When the athlete's recent runs hold a run under the method's
  shortest run, no plan is built: "Your runs of the past 30 days allow no run longer than 18 min, as no run may be
  more than 1.3 times the longest of the 30 days before it, and this method's shortest run is 20 min. Run a little
  longer first." The analysis applies it as §6 rule 9. app default (no book source) for how the plan keeps it.
  Source: [RunSpikeGuard.kt](/src/commonMain/kotlin/com/runningcoach/domain/RunSpikeGuard.kt),
  [PlanGenerator.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanGenerator.kt)
  Test: [RunSpikeGuardTest.kt](/src/commonTest/kotlin/com/runningcoach/domain/RunSpikeGuardTest.kt),
  [RunSpikeExamplesTest.kt](/src/test/kotlin/com/runningcoach/domain/RunSpikeExamplesTest.kt),
  [MainPlanEqualityTest.kt](/src/test/kotlin/com/runningcoach/domain/MainPlanEqualityTest.kt),
  [PlanGeneratorPropertiesTest.kt](/src/test/kotlin/com/runningcoach/domain/PlanGeneratorPropertiesTest.kt)
- **Rounding tolerance**: the generator sizes runs in tenths of the plan's unit (Daniels: 0.1 mi, or 0.1 km in a
  plan written in kilometres) or whole minutes (Singles) and floors them, so a week may land up to 2 of those units
  from the volume its level gives it; the tolerance is 0.2 mi or 2 min in either unit. Rule 1
  lets a week pass its allowed volume and the ceiling by that much, and the safe-build warning treats a ceiling within
  it of the safe-ramp peak as that peak. It is a fifth of a 1 mi step and under any time plan's one-step rise, so a
  real step is never inside it. app default (no book source)
- **Partial first week**: a plan that starts after a Monday is still dated from the Monday on or before its start, as
  intervals.icu requires, and opens with a lead-in week: easy runs on the scheduled run days from the start date on, a
  long run only when its day is one of them, no quality session, and full week 1's volume prorated by the runs it
  keeps over the weekly runs, as rule 1 prorates it. Runs that cannot keep the method minimum drop as in a low-volume
  week, and the lead-in is prorated again by the runs left, its long run included (see Low-volume weeks). The
  lead-in is not a build week: its runs do not raise the per-run step, its long run is not held to the long-run share,
  and the peak and taper count full weeks from the Monday after it. app default (no book source)
- **Low-volume weeks**: a week whose volume cannot give every run the method minimum (1 mi for Daniels, 20 min for
  Singles) keeps the most quality sessions that fit, then the most easy runs that each keep the minimum, those spread
  furthest from the long run and sessions; the kept runs share the week's volume. A full week keeps its long run and
  one easy run: a session drops before that last easy run would, and with no session left the week is easy-only. A run
  too short to carry strides beside the minimum goes without them. Distance volume is running distance: a walk step
  (strides' and hill sprints' walk backs, a session's walks) counts no distance, so a strides run's figure is its easy
  running and strides, as its title says, and week totals hold no walking (QA-24); a time plan's volume is time on
  feet and keeps its walks, as Copeland counts session minutes. A plan is measured as it was sized (COR-1): its record
  stores `walksCounted: false` when generated in running distance; a record from before QA-24 has no such field, and
  its plan, sized with its walk backs counted, is measured with walks counted, as is an external plan. Every reading
  of a plan's volume uses its own measure: rules 1, 2 and 5, the verification, the move check, its revisions and the
  calendar's and Dashboard's chips and week totals. An Away revision or a shift keeps its replaced plan's measure with
  its workouts; a rebuilt plan is generated anew, in running distance. A current volume too small for a long run and an
  easy run at the minimum gets no plan. A partial lead-in week keeps as many runs as its prorated volume holds at the
  method minimum each, so at least one whenever one run's share of full week 1 (full week 1 over the weekly runs, in
  whole 0.1 mi, 0.1 km or minute units) reaches the minimum: Daniels 5 mi over 5 runs keeps 1 mi runs from any start weekday.
  One run sits on the long-run day, as the lead-in's long run, when that day is on or after the start, else on the
  earliest run day left. Below that share the lead-in is rest: rule 1 holds a lead-in to that share per run it keeps,
  and a minimum run would pass it (Singles 80 min over 5 runs: 16 min a run, under 20 min). The plan preview then
  shows the week as "Lead-in: rest, plan starts Monday" and its date. app default (no book source)
- **Low-volume long-run share**: a week of too few runs to keep the 35% share (two) splits its volume evenly, and
  its long run is not held to the share when another of its runs is as long (rule 2, and the generator's own check).
  A run held to a limited day's or a return window's cap counts as a run fewer, so a week left with two uncapped runs
  splits evenly too, and carries no strides or hill sprints on them. app default (no book source)
- **Low-volume per-run baseline**: the per-run baseline is never under the method minimum, whatever the recent
  longest run; with no recent run, or a typed starting weekly volume, it is also at least current volume over runs per week.
  app default (no book source)
- **Low-volume race week**: race week's easy days share its budget as a training week's do: as many as keep the
  method minimum each, those nearest the race; a budget under one minimum run leaves race week shakeouts at the method
  minimum on its days nearest the race, as many as the method's shape and the ceiling hold, else the race alone; no
  race-week run is longer than the last training week's longest easy run (a Copeland race week's, the normal easy
  run; see Taper by race distance), sessions included: a session is shortened to it, or dropped, its day easy, when not
  one rep fits, and a sharpener longer than it is dropped. Trimmed further
  to keep the long-run share, it drops the run furthest from the race first, so it keeps the same days. A race longer
  than the athlete's current week is left out of its week where the ceiling is checked (generator and rule 1), so
  race week may be the race alone, above it; the ceiling bounds training volume, and race week's running is still held
  to it. A race no longer than the current week counts, so a runner whose race fits their week keeps a ceiling that
  holds the race too. The Daniels taper (generator and rule 5) always judges race week without the race (see Taper by
  race distance).
  app default (no book source)
- **Singles time conversion**: the Singles per-session step is the time to run 1 mi at the fast edge of the easy band,
  rounded to the nearest whole minute and at least one minute; with no easy band a 10:00/mi pace stands in.
  app default (no book source)
- **Taper by race distance**: a race plan peaks the week before its taper weeks, which come before race week, and
  each method sets them, and what race week runs, by race distance.

  | Method, race | Taper weeks before race week | Race week before the race | Source |
  |---|---|---|---|
  | Daniels, 10K or shorter | none | one T session about 4 days out, on the run day nearest it at least 4 days out, then easy days; with the race, at most half the peak | Daniels DRF ch. 13 (phase IV race weeks keep a single quality session about 4 days before the race) |
  | Daniels, 15K or half | one at 70% of the peak, sessions kept | easy runs; with the race, at most half the peak | Pfitzinger FRR ch. 6 (Table 6.1: 30-40% off the second week before the race, 40-60% off race week) |
  | Daniels, marathon | two, at 88% and 76% of the peak | easy runs; with the race, at most half the peak, so mostly shakeouts | Pfitzinger AM ch. 6's 3-week taper, at gentler shares |
  | Singles, 5K | none | a normal week: the race takes one of its sub-T days, the other sessions and normal easy runs stay; the normal long run stays as built when its day is 2 or more days before the race, the race then counted within the normal week, else it is dropped, the race not counted | Copeland NSM ch. 4 (a 5K counts as one of the week's sub-T days, the long run as usual) |
  | Singles, 10K | none | Table 3.3: a normal sub-T session early in the week; a sharpener 2-3 days out, 6 x 3 min around half-marathon pace with the last 2 at goal 10K pace; normal easy runs, the last two 40% and 30% shorter, nearest the race first; all of it within the normal week less those cuts, the race, in the long run's place, not counted | Copeland NSM ch. 5 (Table 3.3) |
  | Singles, 15K or half | none | Table 3.5: as the 10K, its sharpener around marathon pace with the last 2 at goal race pace, the last three easy runs 40%, 40% and 20% shorter | Copeland NSM ch. 5 (Table 3.5) |
  | Singles, marathon | by the peak's weekly hours, at 70% of the peak | easy runs; with the race, at most 60% of the peak, so mostly shakeouts | Copeland NSM ch. 5 (load-scaled taper after Morton and Busso), ch. 6 (a sharp marathon taper) |

  Race week's budget is the method's own. Daniels' counts its race: its share of the peak (half; 60% for a Singles
  marathon) holds the race, and its runs before the race, sessions included, take what the race leaves, so race week
  is a sharp cut of short easy runs and shakeouts (DRF ch. 13 and 16, AM ch. 6, FRR ch. 6), none longer than the last
  training week's longest easy run. Race week is judged by its training, the race left out, wherever a taper must fall
  every week (the generator's shape check, Daniels' too, and rule 5), as FRR Table 6.1 and AM ch. 6 cut training
  volume; the ceiling still counts a race no longer than the athlete's week (see Low-volume race week). Copeland's
  tables keep the normal week's structure and cut only the last easy runs before the race (30-40% for the 10K's, 20-40%
  for the half's), not race week as a whole, the race in the long run's place: a Singles 5K, 10K or half race week's
  budget is the normal training week, the peak, less those cuts, each a share of the normal easy run (the peak week's
  longest), the race not counted. It runs normal easy runs otherwise, its normal session sized as the peak week's, and
  no run longer than the normal easy run; where it does not fit, the session and sharpener stay and the easy days share
  what they leave. A Singles 5K race week is the exception (ch. 4 keeps the long run as usual): its race is in a
  sub-T day's place, so when the long run's day is 2 or more days before the race (an app default, the day before kept
  clear as for a session) it keeps the peak week's long run as built, labelled long so rules 2 and 8 judge it, on one
  of race week's run days, no session beside it, and its budget counts the race; a long run due the day before the race
  or after it is dropped, the race in its place as above. Pfitzinger AM ch. 6 cuts the marathon harder
  (20-30%, 40%, then 60% in race week): the app's 88% and 76% are gentler than those ranges, a deliberate app choice. A Singles marathon tapers about 7 days at 6 h a week or less
  and 14 at 10 h or more, linear between, from the peak weekly hours of the plan as built with race week its only taper
  week (Copeland NSM ch. 5 scales the taper with the load being shed: about 5 days at 4-6 h, 14 at 12-14 h); whole weeks
  past race week's 7 days come before it, so a marathon peaking at 8 h or more tapers a week before race week. Singles
  has no marathon-pace band, so the half's sharpener runs its marathon-pace reps at the method's slowest sub-T band,
  the 10-minute reps' 30K pace, a little quicker. A taper in race week alone gains the week before it for a race on
  Monday to Friday, which the 6-day taper windows reach into (a Singles 5K's 2-day windows only from a Monday): that
  week stays a unit under the peak and only the windows cut it. A race week around time away or limited days is easy only, at what it keeps of the race week planned without
  them. A plan that states no taper, an external plan or one with no record, reads as the 3-week taper. app default (no book
  source) for the 70% Daniels and Singles taper weeks, the half-peak and 60% race weeks, the marathon shares, the hours
  interpolation, the sharpener's 6 reps and 1 min walks, its 30K-pace stand-in, the peak week's longest easy run as
  Copeland's normal easy run, and the early-week race's added week.
- **Taper windows**: Daniels turns a long run fewer than 6 days before the race and a quality session fewer than 4 days
  before it into a shakeout, in the spirit of Pfitzinger's progressive two-week taper; Singles keeps the 6-day long-run
  window and allows quality up to 2 days out, as Copeland's sharpener does, so only a session 1 day out is cut. A
  Singles 5K, whose race week keeps the long run, holds the long run to that race week's 2-day window instead. Race
  week's own sessions keep these windows too, and the Away card and the move check judge a placed long run or session
  by the same windows.
  app default (no book source)
- **Race-pace band**: the race step's band is the predicted race pace ±1%. app default (no book source)
- **Elapsed-time anchor**: race and hard-effort anchors use elapsed time, stops included, less any recorded recovery
  intervals; this keeps paces on the slower, safer side and matches the time base recoveries carry. It is also the one
  time basis an activity is shown in (QA-15): wherever the app shows an activity's time (Recent runs, the hard-efforts
  list, the fitness anchor, the calendar drawer's Done column) it is the elapsed time, so a race reads one time
  everywhere; a run without an elapsed time shows its moving time. Pace shown is the moving pace, as intervals.icu
  shows it, and time-based volume and the typical easy pace count moving time, so a stop at a crossing never slows a
  run's pace or adds volume. Where the elapsed time sits beside that pace it says it is elapsed (COR-3): the Recent runs
  column is headed "Elapsed" and the calendar drawer's Done time reads "1:10:00 elapsed", so a 6.0 mi run with a
  10-minute stop reading 1:10:00 at 10:00 /mi is not a contradiction. The hard-efforts list shows no pace.
  app default (no book source)

Source: [ProgressionRule.kt](/src/commonMain/kotlin/com/runningcoach/domain/ProgressionRule.kt),
[NewTerritory.kt](/src/commonMain/kotlin/com/runningcoach/domain/NewTerritory.kt),
[Analytics.kt](/src/commonMain/kotlin/com/runningcoach/domain/Analytics.kt),
[WeekVolume.kt](/src/commonMain/kotlin/com/runningcoach/domain/WeekVolume.kt),
[VolumeHistory.kt](/src/commonMain/kotlin/com/runningcoach/domain/VolumeHistory.kt),
[PlanGenerator.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanGenerator.kt),
[TrainingMethod.kt](/src/commonMain/kotlin/com/runningcoach/domain/TrainingMethod.kt)
Test: [ProgressionTest.kt](/src/test/kotlin/com/runningcoach/domain/ProgressionTest.kt),
[NewTerritoryTest.kt](/src/test/kotlin/com/runningcoach/domain/NewTerritoryTest.kt),
[AnalyticsTest.kt](/src/test/kotlin/com/runningcoach/domain/AnalyticsTest.kt),
[PlanGeneratorPropertiesTest.kt](/src/test/kotlin/com/runningcoach/domain/PlanGeneratorPropertiesTest.kt),
[PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

## Plan types and adjustments

How plans adapt to the athlete's goal, time away and availability, and what the plan builder fills in. Book
abbreviations: DRF Daniels' Running Formula, FRR and AM Pfitzinger's Faster Road Racing and Advanced Marathoning, RF
Hudson and Fitzgerald's Run Faster, HHM Humphrey's Hansons Half-Marathon Method, NSM Copeland's Norwegian Singles
Method. Every item names its book source (author, book and chapter) or is marked as the app's own choice.

- **Down-week frequency**: neither method schedules down weeks by default. Daniels recommends holding a weekly mileage
  level for about four weeks before increasing (Daniels DRF ch. 2), and his marathon templates vary weekly volume within
  roughly 80–100% of peak (Daniels DRF ch. 16). Copeland NSM ch. 4 favours a slow, steady ramp without scheduled down
  weeks. The Down weeks select remains optional for runners who want them: "Every 4th week", "Every 5th week" and
  "Every 6th week" (N = 3, 4 and 5 build weeks, then the down week), or Off. Pfitzinger AM ch. 3 and Hudson RF ch. 7
  describe recovery-week patterns such as 3-on/1-off or every fourth week.
- **Down-week size**: a down week is 80% of the full week before it, and its long run at most 80% of that week's long
  run (Pfitzinger FRR ch. 2, the most a recovery week should keep; the light end of Hudson RF ch. 7's 20–30% cut). No
  down week is placed where 80% of the week before cannot hold a long run and an easy run at the method minimum; that
  week stays as built. app default (no book source) for that skip.
- **Down-week intensity**: a down week drops its hard session and is easy running, with strides in Daniels plans only,
  as Pfitzinger FRR ch. 2 and AM ch. 3 drop the hard work. Hudson RF ch. 7 disagrees: his recovery weeks keep the same
  sessions in the same order, only shorter.
  A Daniels Base plan's hill-sprint count pauses on a down week.
- **Down-week placement**: down weeks fall on full weeks N + 1, 2(N + 1) and so on. In a Race plan they run through
  the second week before the peak, never on the lead-in, the week just before the peak, the peak, a taper week or race
  week. A Base plan has no peak to rest for, so its cycle follows through the week before its last (a 17-week Base plan
  at N = 3 has down weeks 4, 8, 12 and 16), never its last week. A plan of 8 weeks or fewer has none, and Maintenance
  and Post-race plans have none. A week holding, or following, away, limited or return-window days takes none, and the
  weeks after a down week return to the levels of the same plan without down weeks, so the progression levels never
  change. app default (no book source)
- **Away periods**: each athlete's away periods are kept in the app (listed, edited and deleted in Settings → Time off
  and injuries; new entries are added from the calendar as intervals.icu events instead): first and last day,
  availability (Unavailable by default, Limited with an optional cap of 1 to 600 minutes a day, or Available) and an
  optional note. intervals.icu SICK, INJURED and HOLIDAY events count the same way, by their own availability, and a
  day takes the most restrictive of every span covering it. An unavailable day holds no run; its week keeps its volume
  in proportion to the run days left (n − k of n), its long run moves to the nearest open run day, the earlier on a tie,
  and its sessions to other open days. Away days in a partial first week drop those runs. A race date inside an away
  period never blocks the plan: a note says so. The calendar shades away periods hatched in the holiday colour. Daniels
  DRF ch. 9 treats a planned break like any other; no book gives rules for travel, so the day-by-day handling is an app
  default.
- **Training availability**: intervals.icu's `training_availability` is read, and written only on the sick, injured
  and holiday events the calendar adds or edits (Availability from the calendar). An event's NORMAL,
  LIMITED or UNAVAILABLE applies to its days; a missing or unknown value is UNAVAILABLE, and LIMITED with a
  `can_train_sports` list naming no running sport is UNAVAILABLE too; `max_training_time` is the day's cap in seconds,
  the smallest winning where caps overlap. NORMAL has no planning effect: it only lightens the calendar shading and
  keeps a sick or injured day's workouts undimmed. The athlete's per-weekday list (see the `day_of_week` trap) is the
  plan builder's default run pattern when any weekday is LIMITED or UNAVAILABLE: unavailable weekdays are off, limited
  ones are marked with their cap, runs per week are capped by available days but never below three, and the long run
  sits on the recent long-run day when it is open, else the last open weekday. If fewer than three days are available,
  the form keeps three runs and reports that the count exceeds the available weekdays. A missing list leaves every weekday NORMAL and the recent
  run pattern stands. app default (no book source)
- **Short-break return**: 1 or 2 days away only take their runs out of the week, and the plan resumes (Hansons HHM
  ch. 5). After 3 to 5 days away, as many days again are easy running only, their volume unchanged (Hansons HHM ch. 5;
  Daniels DRF ch. 9).
- **Layoff return**: after 6 to 28 days away, as many days again form the return window: easy running only, each run
  capped at half the week before the break over its runs per week in the window's first half, and three quarters in
  the second (Daniels DRF ch. 9). The week before the break, V_pre, is the last planned week before it that holds no
  away, limited or return-window day, so a week holding an earlier break's return window is skipped too; a down week
  stands for the week it replaced (app default for that choice). Rule 0, the generator, the Away card and realignment
  share this one function. A set goal moves 1% per full week away (Daniels DRF ch. 9).
- **Long-break return**: after more than 28 days away the return window runs in thirds, at a third, a half and three
  quarters of V_pre per run, with strides allowed in the last third only (Daniels DRF ch. 9). Rule 0 uses the same
  thirds for layoffs that long. The book's longer schedule for breaks past eight weeks is not used.
- **Later-race note**: when a return window reaches a race plan's peak week, a taper week or race week, the plan
  builder and the Away card add a note suggesting a later race and the earliest date whose peak week starts after the
  return, the peak as many weeks before race week as the plan's taper puts it (see Taper by race distance). It never
  blocks (Hansons HHM ch. 5; Pfitzinger FRR ch. 7).
- **Base building**: 10 full weeks by default, 6 to 30 (Pfitzinger FRR ch. 8), building along the progression rule to
  a target weekly volume that defaults to the safe-ramp peak (app default). Daniels plans add strides from week 2
  (Daniels DRF ch. 10). One quality session runs every other week from week ⌊N/2⌋ on (Pfitzinger FRR ch. 8 brings
  threshold work into the second half). Singles plans have no strides or hill sprints (Copeland NSM ch. 4) and take
  their one sub-threshold session on the same weeks, an app mapping. Every week is shown as Base.
- **Base hill sprints**: Daniels Base plans only, from week 3 on a week with at least two easy runs besides the long
  run: 2 × 10 s at the R band, one more each later week up to 6, each with a 90 s walk back down (Hudson RF ch. 4's
  ramp; the cap of 6 is the project's rule 7). The week-3 start, the 10 s length (user decision 2026-12-08, within
  the 8–15 s range of short hill sprints) and the 90 s walk back are app defaults. The reps ride inside the easy run's
  units and their walk backs count no distance, so that run comes out a little shorter; a week whose reps would then
  leave any run of the plan over the single-run spike guard (a long run held to 1.3 times that shorter run) carries none,
  as a week whose long run they would take past the share carries none, and the count goes on from the last week that
  carried them. app default (no book source)
- **Maintenance**: 16 full weeks as four 4-week blocks (Daniels DRF ch. 8), held flat at the smaller of the ceiling and
  current volume, starting where the athlete is (Copeland NSM ch. 4), with no down weeks. Daniels plans hold one
  quality day a week, threshold in weeks 1 and 3 of a block and repetitions in weeks 2 and 4, plus strides, an app
  default on Daniels DRF ch. 2's point that keeping fitness takes less than gaining it; Singles plans keep their
  build-week sub-threshold days (Copeland NSM ch. 4). The 16-week horizon is an app default; Realign rebuilds it.
- **Post-race recovery**: easy running only, no long run, sized as shares of the weekly volume before the race. After a
  mile, 5K or 10K, 7 days (Pfitzinger FRR ch. 9–10); after a 15K, 14 days (Pfitzinger FRR ch. 11); after a half, 35
  days, the first 5 without running and the last 16 back at full volume (Hansons HHM ch. 11); after a marathon, 35 days,
  the first 2 without running (Pfitzinger AM ch. 9–12), with 3, 3, 4, 4 and 5 runs in its recovery weeks (an app
  interpolation of the book's 3 to 5). Daniels plans add strides in the last week (Pfitzinger FRR ch. 9). The 50% then
  75% shares map Daniels DRF ch. 9's return onto the recovery, an app default, and so is taking the pre-race volume from
  current volume as of race day, else the plan record's basis. The shares are per run (a share of the pre-race week
  over the weekly runs), so a first calendar week cut short by the run-free days or a late start (a lead-in) holds only
  the runs left: a half run on a Sunday and a plan starting the next Sunday opens with one 50% run, about a tenth of the
  pre-race week, which is the recovery's shape, not a lower share.
- **Post-race hand-off**: from the day after an applied race plan's race until the day before its last recovery day,
  the plan builder preselects Post-race recovery and says why. Picked with no race day yet, the form takes the most
  recent race-flagged run on record (QA-16): its day as the race day and the nearest race run it offers as its distance,
  moving the start only when it would fall before the day after the race. From a week before to a week after the recovery's last day
  it offers Maintenance first, or Base building toward the pre-race volume, starting the day after, as the athlete
  returns to normal running before structured training (Hansons HHM ch. 11). The offer windows are app defaults.
- **Realignment**: a race plan is generated again from today to the same race date, which the card lets the user move,
  from today's basis and anchor, returning first from rule 0's layoff and from every recent away stretch of 3 days or
  more. It keeps the usual shape, peaking before the race distance's taper (see Taper by race distance), and a short
  block gives up interval weeks before threshold weeks, keeping at least three threshold weeks (Daniels DRF ch. 10).
  Fewer than 6 weeks to the race gives no rebuild until the race moves. A Base or Maintenance plan is rebuilt from
  today by default; after a layoff that began on or after the plan's first day it may instead have its workouts moved
  later by whole weeks, the second option, and moved workouts follow the away and limited rules. A plan that started
  after the layoff began, a realigned one among them, missed none of its workouts, so it is only rebuilt, and the same
  volumes are never shifted later twice. A Base
  rebuild lowers a target above the default today's basis gives (the safe-ramp peak held to the new-territory cap) to
  that default, and the card shows both; a lower target stays. On the too-hard card a Race rebuild lowers its target
  the same way, keeping its race distance and date; elsewhere a Race target stays as typed. A race inside an away
  stretch stays. Post-race plans are not realigned. Once the athlete has a run dated today, the realigned plan starts
  tomorrow instead. app default (no book source) for the 6-week floor, the whole-week shift and the rebuild.
- **Too-hard plan**: once an applied Race, Base or Maintenance plan built here has a completed full week and weeks
  left, the Realign card offers to rebuild it from today, or tomorrow once today's run is done, when it is above the
  athlete's recent running, with or without a layoff. Any one of three checks is enough. One of the plan's next 4
  weeks, races left out, is more than one build rise above the most the progression rule allows from current volume,
  counting current volume as already held so one rise may come at once, then the build rises and holds; this check is
  skipped while the athlete ran at least 85% of the plan's completed weeks in the current-volume window, as current
  volume trails a plan that has just risen. Or the plan's
  highest remaining week passes the new-territory cap, from the larger of the past-year peak the plan was built under,
  which its record stores, and today's, so a peak that has since left the 52 weeks still counts; a record from before
  that peak was stored skips this check. Or each of its latest two completed full weeks ran half its planned volume or
  less, a week the plan leaves empty never counting. A week that current volume leaves out (limited or away days, or a
  zero week under an injury report), or that the plan was built around time away, a limited stretch or a return
  window, says nothing of how the plan fits, so it is left out of the 85% share and of the two weeks, which must still
  be consecutive. The volume checks allow the rounding tolerance. Pre-plan weeks count toward current volume and the
  past-year peak, never toward how the plan was run, and a lead-in week is not a full week. Holding a level for some
  weeks before raising it follows Daniels DRF ch. 2 and Daniels DRF ch. 13, and raising volume in steps rather than
  every week follows Pfitzinger FRR ch. 8; half of the planned volume is the first level of a return after a break
  (Daniels DRF ch. 9). A too-hard plan after a layoff gets one card, with the too-hard reason, whose rebuild still
  returns from the layoff; a rejected card stays away for that plan, a layoff then getting its own Realign card unless
  the plan was built after it, and a freshly rebuilt plan has no completed week to judge. Decision (QA report,
  2026-12-05): the card says why, first in its reason and its notes, by the first check that holds: "You ran about 45%
  of the last two weeks' plan" (the share run of those two weeks' planned volume), "The plan rises faster than your
  recent running", or "The plan's peak is more than 1.5 times your biggest week of the past year". Its rebuild never
  peaks above the plan's own highest Monday–Sunday week left from the rebuild's first day, races left out, when a plan
  held to it validates; the card notes the lowered target and what lowered it (the safe default, or that week) only
  when the figures shown differ, never "Target 28.0 mi → 28.0 mi". The 4-week window, the 85%
  share and the two-week persistence are app default (no book source).
- **New-race threshold**: time away of more than 28 days asks for a new race instead of moving the goal, on rule 0's,
  the Away card's and the Realign card's text (Hansons HHM ch. 5, where Daniels DRF ch. 9's middle return band ends).
  Pfitzinger FRR ch. 7 is stricter, about 21 days without cross-training. It is advice only and never blocks a plan or
  an Accept.
- **Completion readiness**: once a race date after the start is set, the plan builder's readiness note always opens with
  whether the athlete is in a good spot to finish the race, never blocking. It joins a book's finishing plan at the last
  week whose volume and long run, and every earlier week's, the athlete already runs (the current weekly distance and
  the longest run of the last 8 weeks), as Pfitzinger FRR ch. 8 tells runners to join his base schedules where their
  mileage is; the weeks needed are the plan's length less that week, plus one. An athlete who already runs every
  week of it, its peak included, already has the base, and the line says so rather than "a beginner's plan takes 1
  week" (QA report, 2026-12-05; app default, no book source). The plans are Humphrey HHM ch. 4's Just
  Finish plan (Table 4.4, 7 mi a week and a 3 mi long run up to 32 mi and 10 mi over 18 weeks, for the absolute novice)
  for the half and the 15K, and Hudson RF ch. 12's level-1 plans for the 5K and the mile (12 mi and 4 mi up to 26 mi and
  6 mi over 12 weeks), the 10K (16 mi and 4 mi up to 29 mi and 8 mi over 14 weeks) and the marathon (15 mi and 3 mi up
  to 50 mi and 23 mi over 20 weeks). Where fewer, the weeks Daniels DRF ch. 16's novice plan (Table 16.2) takes from
  run-walking apply: a steady 10K in its 9th week, which the 5K and the mile take too, and the marathon in 18. The race
  is a good spot when the full weeks to it, race week included, are at least the weeks needed; else the note names the
  longest shorter race whose plan fits, only when the plan has the shortest plan's 6 weeks, and the first race date on
  the same weekday that gives the weeks, and says to focus on finishing. It reads distance whatever the method, since
  the signals carry distance for Singles too. Hansons Table 4.4 and every long run were checked against the book's table
  images; Hudson's first and peak volumes are as his plans print them, and his other weekly volumes are estimated from
  the day cells, a timed stretch at 10 min a mile, rounded to the mile (unverified).
- **Plan fit**: once the preview is built, the note also judges the plan it shows (user decision 2026-12-08): the plan's
  peak week before the taper and its longest run (the long run, else, with none labelled, its longest run) against what
  finishing the race needs. The needs are one table, app default (no book source) figures chosen by the user
  (2026-12-09): the 5K and the mile 12 mi a week and a 4 mi long run (Hudson RF ch. 12, the level-1 5K plan's first
  week); the 10K 20 mi and 6 mi (a long run near the race distance); the 15K and the half 30 mi and 10 mi (Humphrey HHM
  ch. 4, Table 4.4, whose Just Finish plan peaks at 31–32 mi with 10 mi long runs); the marathon 40 mi (Daniels ch. 16,
  Table 16.3, the lowest-mileage marathon plan) and 16 mi. A Singles plan's needs are those distances at the middle of
  its E band. A figure that shows as the need, to one decimal, meets it. A plan that meets its needs leaves the note as
  it was. One that falls short replaces both lines with one that never reads as a good spot: a half or 15K whose long
  run reaches 8 mi expects walk breaks (Humphrey HHM ch. 4's 8 mi long runs); a marathon may not get the runner to the
  finish comfortably; any other is not yet in a good spot. It gives the plan's peak and long run against the needs, then
  its fix. When the plan's run cap is under the long run's need, at any distance (150 minutes at the runner's easy pace,
  Daniels ch. 4, or the plan's own cap where holding current volume waives it; the sentence names whichever binds),
  wherever the long run is now, the runner may not finish comfortably and more runs, mileage or weeks cannot help, so
  the fix is only "plan walk breaks, choose a shorter race, or come back to this distance once your easy pace is faster"
  (no shorter race for the 5K or the mile; user decision 2026-12-09). Otherwise: one more run a week when that plan, at
  its own default for a blank ceiling, within 7 runs and the days free, meets them; else a typed ceiling named when it
  holds the plan back (only when the plan at the blank field's default ceiling builds further toward an unmet need), and
  the earliest race on the same weekday whose plan meets them, within the 30-week longest plan, never a shorter race for
  the 5K or the mile; with no such date found the note offers only what is left. While a preview for the inputs on
  screen is coming, including while the athlete's data loads after an edit or an athlete switch, a good-spot line reads
  "Checking whether this plan builds to the race's needs." instead and no good performance line shows; with an invalid
  form no preview is coming and the note is as before. The judgement runs after the preview shows, one plan per variant,
  yielding between variants so the web page stays responsive and a newer edit cancels it. The 8 mi walk-break floor and
  the fix order are app default (no book source).
- **Race readiness**: the note's second line says whether the athlete has the base to train to improve at the distance.
  With the base it shows once the completion line is good. Under the tier it shows only when the user typed a goal time
  (a prefilled goal is the app's, and none prefills under the tier), as a time to race for is what it advises on: with
  the completion line good it says to build the base first, and short of that to focus on finishing this race first,
  naming the weekly mileage and long run to build to for racing the distance for time later. A base already there adds
  nothing to a completion line that falls short, so the line never says the athlete is ready to train to improve while
  that line says not yet. A distance with no tier, the 5K or the mile, still needs a base from the running on record
  before the line says the athlete is ready to improve: at least its finishing plan's first week (12 mi with a 4 mi long
  run, Hudson RF ch. 12), so an account with no recent running never reads "with no recent running" beside "ready to
  train to improve" (QA report, 2026-12-05; the threshold is the book plan's, the rule an app default). Before a race
  date is set, the note is this line's base advice alone, when the athlete is under the tier and typed a goal. A 10K to
  marathon needs Pfitzinger's lowest tier of 25 mi a week and a recent long run near the week-1 long run of his
  schedules, 9, 10 and 12 mi for the 10K, half and marathon (Pfitzinger FRR ch. 10 and ch. 12, AM ch. 9); a marathon
  also needs 4 runs a week (Daniels DRF ch. 16). Singles plans also need 4 h a week, Copeland NSM ch. 4's gateway, and
  7 h for a marathon with a run in each of the last 26 weeks (Copeland NSM ch. 6). Under the tier the line says to build
  the base first, naming the weekly mileage and long run to reach before focusing on improving the distance. With the
  base, a plan needs at least 12 weeks for a marathon (Pfitzinger AM ch. 9), 8 for a 10K to a half (Pfitzinger FRR
  ch. 9–12), and 6 for shorter races; fewer, and the line names a shorter distance that passes and fits the weeks, and the
  earliest race date on the same weekday.
- **Readiness tolerance**: the long-run thresholds are the books' week-1 long runs less 1 mi, so 8, 9 and 11 mi; the
  15K takes the half's plans and thresholds; "consistent" history is a counted run in each of the last 26 weeks; the
  longest run is read from the last 8 completed weeks; and a finishing plan is joined only once every week to the join
  point is within reach, so a lighter week after a bigger one never lets the athlete skip it. app default (no book
  source)
- **Race distance default**: the race distance prefills from the athlete's next goal race on the intervals.icu
  calendar, a run or untyped RACE_A event, else RACE_B, never RACE_C, whose date gives a 6 to 30 week plan, using its
  distance, else its target distance, snapped to a standard distance within 5%. A distance the user picked is
  remembered with that calendar race, and wins until a different race appears. Without either, the readiness
  suggestion applies: the longest of the marathon, half and 10K whose race readiness tier (Pfitzinger's lowest, with
  the marathon's 4 runs a week and, for Singles, Copeland's hours and history) the athlete already meets; else the
  longest of the marathon, half, 10K and 5K whose finishing plan the athlete already joins and whose weeks needed are
  at most 12, the length of Pfitzinger FRR ch. 9–12's schedules; else, as with no recent running, the 5K. So, for
  Daniels, 40 mi a week with a 13 mi long run and 44 mi with a 20 mi one suggest the marathon, and 26 mi with an 8 mi
  one the 10K. The finishing plans read no hours, so a Singles athlete under Copeland's 4 h a week, who meets no tier,
  is still suggested the marathon when they already join its finishing plan: 45 mi with a 10 mi long run on 3.5 h a week
  suggests the marathon to Singles and the half to Daniels. Decision (user, 2026-12-05, replacing the earlier
  re-suggestion on a method switch): a method switch never changes the race, suggested or chosen, distance or date, as
  the race the runner aims at does not depend on the method; the suggestion stays the one made for the method it was
  first made for, through later reloads, and only the goal and the method's defaults (Down weeks, ceiling) follow the
  switch. Both methods plan every standard distance, so no switch has to change it. app default (no book source)
- **Goal-time gain**: the goal time prefills with the time the selected anchor's VDOT predicts, plus 1 VDOT per 8 full
  weeks to the race, race week included (Daniels DRF ch. 16), at most +2, rounded up to the whole second; full weeks
  away slow it 1% each (Daniels DRF ch. 9), with both away-adjustment paths rounding up to the slower whole second.
  Without an anchor there is no prefill, and a typed goal is never replaced.
  Nor is there one for a distance whose race readiness tier the athlete does not meet for the method: a goal there is
  theirs to type, and only then does the readiness note advise on it. An untouched goal follows the distance and method.
  The +2 cap and the rounding are app defaults.
- **Limited days**: a LIMITED day holds one easy run, never a long run or session, capped by its time cap converted at
  the slow edge of the easy band and floored to 0.1 of the plan's unit, mile or kilometre (Daniels), or a whole minute
  (Singles); a cap under the method
  minimum holds no run, and a limited day adds no return window. A limited weekday of the run pattern caps that
  weekday's run in every week but is not a dated limited day: it never moves a down week or exempts a week from the
  rules. On an existing plan the Limited card turns a long run or session on a limited day into an easy run of at most
  the cap and the largest other easy run of its week, and shortens an easy run over the cap to it. app default (no
  book source)
- **Race exemption**: the race workout is exempt from every away, limited-day and return-window rule: it stays on race
  day as written, is never removed, moved, capped or converted, and counts as neither a long run nor a session. app
  default (no book source)
- **Revised folders**: applying an Away card or a Realign card writes a new folder and applies it in place of the
  current plan, replacing what the card shows it replaces; the folder starts on the Monday on or before today and holds workouts from today on, so
  nothing before today changes. Once the athlete has a run dated today, today's planned workout is kept as it is and
  the new plan starts tomorrow. The replaced folder and its record are never touched or deleted; once the new plan is
  applied, the replaced plan's planned workouts from the new plan's first day on are deleted from the calendar (see the
  trap on replacing a plan), which the card says, with their count. Each written plan gets a fresh record whose stored
  levels let rule 1 judge it. app default (no book source)
- **Recovery labels**: a recovery after 20 s strides or 10 s hill sprints is labelled `walk back`, and every other
  walked recovery, such as between Singles sub-threshold reps, is labelled `walk`. app default (no book source)

Source: [Availabilities.kt](/src/commonMain/kotlin/com/runningcoach/domain/Availabilities.kt),
[GradedReturn.kt](/src/commonMain/kotlin/com/runningcoach/domain/GradedReturn.kt),
[DownWeeks.kt](/src/commonMain/kotlin/com/runningcoach/domain/DownWeeks.kt),
[HeldDays.kt](/src/commonMain/kotlin/com/runningcoach/domain/HeldDays.kt),
[PostRace.kt](/src/commonMain/kotlin/com/runningcoach/domain/PostRace.kt),
[PlanGoal.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanGoal.kt),
[Realigner.kt](/src/commonMain/kotlin/com/runningcoach/domain/Realigner.kt),
[RealignRule.kt](/src/commonMain/kotlin/com/runningcoach/domain/rules/RealignRule.kt),
[RaceReadiness.kt](/src/main/kotlin/com/runningcoach/domain/RaceReadiness.kt),
[GoalPrediction.kt](/src/main/kotlin/com/runningcoach/domain/GoalPrediction.kt),
[UpcomingRace.kt](/src/commonMain/kotlin/com/runningcoach/domain/UpcomingRace.kt),
[PlanRevision.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanRevision.kt)
Test: [GradedReturnTest.kt](/src/test/kotlin/com/runningcoach/domain/GradedReturnTest.kt),
[PlanGeneratorPropertiesTest.kt](/src/test/kotlin/com/runningcoach/domain/PlanGeneratorPropertiesTest.kt),
[NonRacePlanTest.kt](/src/test/kotlin/com/runningcoach/domain/NonRacePlanTest.kt),
[RaceReadinessTest.kt](/src/test/kotlin/com/runningcoach/domain/RaceReadinessTest.kt),
[RealignerTest.kt](/src/test/kotlin/com/runningcoach/domain/RealignerTest.kt),
[TooHardPlanTest.kt](/src/test/kotlin/com/runningcoach/domain/TooHardPlanTest.kt)

## Moving workouts

The calendar drawer's **Move to…** action, or dragging a chip onto another day, moves a planned workout of the selected
plan, today or later and not the race, to another date of the plan. The plan must have a plan record, not be applied to
another connected athlete, and the athlete's time zone must be known. Every write goes through one path that checks the
move again under the athlete's write lock and stops, with a fresh preview, if anything it read has changed.

- **Move and swap**: a move changes the folder workout's `day` and the date of the athlete's existing calendar event for
  it, in place, keeping its time of day; a date holding one plan workout swaps the two sessions instead: both workout
  slots and both events keep their ids and dates and take each other's name and description, as written, so a plan in
  kilometres stays in kilometres. A move never re-applies the
  plan, and never creates or deletes a workout or event; an unapplied plan's move writes the folder only. A failed write
  restores what was already written, last first, as does a save cancelled or stopped by an unexpected error, which
  finishes restoring before another write may start; the plan picker and the athlete switcher unlock however a save
  ends. app default (no book source)
- **Hard blocks**: no move is saved, and no deviation is offered, to a date before today ("Dates before today can't be
  changed."), before the plan's first day (its stored requested start, else its first workout) or after its last day
  (its race, else its last workout), onto the race date ("The race is fixed."), onto a RACE_A, RACE_B or RACE_C event,
  onto a day holding two or more plan workouts, onto today once the athlete has run today ("You've already run today;
  today's workout stays."), or without the athlete's time zone ("Set your time zone in intervals.icu to move
  workouts."). app default (no book source)
- **Violations**: a move may break a training rule, listed one per row with its date or week: "Unavailable day" and
  "Limited day" (availability resolved as plans resolve it, a limited easy run only past its cap), "Back-to-back hard
  days", "Down week" (a session moved into a planned down week; not for an external plan), "Race taper" (a long run or
  session inside the taper windows before the race, see Taper windows), and each plan check that the moved plan fails
  in a week where the current plan passes it, judged as the plan builder judges a plan. A finding the plan had already
  is not listed. A failed plan check's warning names the problem, not the check: "Weekly volume above the ceiling",
  "above the safe build rate" or "above the ceiling and the safe build rate" for the limit the week passes, "Run above
  the safe build rate" for a run past the per-run limit, "Long run over its share of the week" and so on; a stored
  accepted deviation keeps the check's name, and its line reads as that rule's problem ("Weekly volume above its
  limits" for rule 1). Decision (QA report, 2026-12-05): a move is the user's change, not the generator's shape, so
  rule 1 judges it without the down-week exemptions: a down week and the week after it are held to their progression
  levels (a down week to the level of the week it replaced) and to the ceiling like any other week, and a long run moved
  into a down week that makes it bigger than the build weeks around it is "above the safe build rate". Analysing the
  generator's own plan keeps the exemptions. app default (no book source)
- **Back-to-back hard days**: a moved long run or quality session may not sit the day before or after another long run or
  session, across week boundaries too; a pair of hard days the move does not touch is never reported. app default (no
  book source)
- **Accepted deviations**: with a violation and no hard block, Save needs **Accept deviation** and a reason of at most
  200 characters. The plan record stores each accepted violation for the slot that holds the session, with its date,
  label, week and reason, and for a plan check the workouts that check's suggestions in that week are about (say the
  week's long run, when moving an easy run out left it over its share). It applies while every workout it involves is
  on its stored date, lapses while any of them is elsewhere (and applies again once it returns), and a swap takes it
  along. While it applies, the analysis leaves out the matching suggestion, an advisory that cannot edit its workout
  included: rule 2, 3 or 6 for the workouts it covers (those targets, else the moved session), rule 1 for its week, rule
  4 for its workout by "Race taper"; an "Unavailable day" keeps Away cards from changing its workout and a "Limited
  day" keeps Limited cards from changing it, each only cards of its own kind, while other workouts keep theirs. Every
  verification report lists each one as an INFO `accepted-deviation` check. The long-run check reads INFO with the
  reason when the weeks over the share that no deviation covers fit what the check allows (after a create, none; after
  an accept or a move, the method's exceptions or the count before it); a structural or move check is never waived.
  Accepting a suggestion drops the deviations involving the workout it rewrites before its read-back, and a revision
  keeps a deviation only when it leaves each of its sessions unchanged, and lists each one it drops. app default (no
  book source)
- **Dropped-link fallback**: the move reads back the folder and the moved events with GET only (`move-workout`,
  `move-event`, `event-link`, `duplicate-event`, and the folder's checks, whose id order leaves out moved workouts and
  whose calendar check compares only the dates the move left or entered). A folder check or `duplicate-event` failing
  only on problems the plan, as read before the move, already had is INFO "pre-existing", so a correct move still
  succeeds; the move's own slot and event checks always count. An
  event read back without `plan_folder_id` or `plan_workout_id`, or not read back at all, is mapped in the plan record
  from its event id to its workout, on that athlete's calendar; the map is read only for an event without a plan link
  of its own (one linked to another folder or to a workout is that one's), and only from the owner's record naming that
  folder. The calendar and the dashboard find a chip's workout (and its planned volume) through the map, the calendar
  leaves it out as the applied plan's while another plan is shown, the analysis and the dashboard's easy/hard split pair
  a run with it, the verifier counts it as the plan's, and replacing the plan deletes it as it deletes
  the plan's linked workouts: once, only a WORKOUT dated today or later (not today after today's run), and never
  without the athlete's time zone. Accepting a suggestion on a moved workout edits the event its link or the map finds,
  in place, as for any workout of the applied plan (see the `day` trap); nothing re-applies the plan, so no event is
  added twice. app default (no book source)

**Browser recovery.** A move is reserved in the browser's write journal before its first read: its plan slots' folder
workouts and the plan record, the only preferences it writes. Once checked, the reservation adds each event it writes,
by its plan link, and records every PUT with the fields it sends and replaces, before the first is sent; if that record
fails, the reservation is released, as nothing was sent. A PUT that fails is read once: shown landed, the move goes on;
otherwise nothing is restored or sent again, and the move stays pending, blocking any other write to those slots, events
and plan record and that plan's previews; previews of other plans and athletes go on. A swap is four PUTs, so it can
stop part-way. The next review settles every athlete's pending moves, each under that athlete's write lock, from GET
requests alone: nothing sent releases it, and every write reading back as sent records the move (moved workouts,
deviations and the event map, applied once) and releases it. Anything else stays pending until the user checks
intervals.icu and confirms; the app then maps any written event that lost its plan link, releases the move with no
write, lists each object as moved, as before or changed, and warns that the original request could still arrive. Desktop
keeps the restore behaviour above. app default (no book source)

**Manual check M3** (for the user to run in intervals.icu, on a scratch synthetic athlete only; never run by the tests):
apply a small plan built by the app, then (1) move one future workout to an empty date and confirm the event keeps its
id, has the new date, keeps both `plan_folder_id` and `plan_workout_id`, and the folder workout's `day` moved with it;
(2) swap two future workouts and confirm both events and workouts keep their ids and dates while names, descriptions and
steps follow the other session (a swap whose folder `workout_doc` did not follow reads back as `move-workout` FAIL
"written but steps did not follow"); (3) replace the plan and confirm the moved events are deleted. Note whether the
event PUT kept or dropped the plan links and whether steps followed.

**Manual check M4** (kilometre plans; for the user to run in intervals.icu, on a scratch synthetic athlete only; never
run by the tests): with Display units set to Kilometres, Create and apply a short plan, then confirm (1) in
intervals.icu a workout's text reads `- easy 7.2km …/km Pace` (distance in km, pace per km); (2) the workout exported
to the watch shows km and min/km; (3) the app's post-write verification passes (every check, `pace-target` included).
Note the `units` intervals.icu returns in the workout's `workout_doc` pace target. Until M4 has passed, verify a km
plan this way before relying on it.

Source: [MoveCheck.kt](/src/commonMain/kotlin/com/runningcoach/domain/MoveCheck.kt),
[MoveService.kt](/src/commonMain/kotlin/com/runningcoach/app/MoveService.kt),
[MoveRecovery.kt](/src/commonMain/kotlin/com/runningcoach/app/MoveRecovery.kt),
[BrowserMoveRecovery.kt](/src/wasmJsMain/kotlin/com/runningcoach/app/BrowserMoveRecovery.kt),
[PlanDeviation.kt](/src/main/kotlin/com/runningcoach/domain/PlanDeviation.kt),
[PlanVerifier.kt](/src/commonMain/kotlin/com/runningcoach/domain/PlanVerifier.kt)
Test: [MoveCheckTest.kt](/src/test/kotlin/com/runningcoach/domain/MoveCheckTest.kt),
[MoveServiceTest.kt](/src/test/kotlin/com/runningcoach/app/MoveServiceTest.kt),
[PlanVerifierTest.kt](/src/test/kotlin/com/runningcoach/domain/PlanVerifierTest.kt),
[CalendarEditWritePathTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/testing/CalendarEditWritePathTest.kt),
[BrowserCalendarEditsTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/app/BrowserCalendarEditsTest.kt)

## Deleting workouts

The calendar drawer's **Delete workout** action deletes one planned workout of the athlete's applied plan, shown with
that plan selected, dated today or later in the athlete's own time zone, with no paired run. It is not offered for a
completed or past workout, a note or race event, an unplanned run, another folder's workout, or a plan that is selected
but not applied. A calendar workout that is not part of a plan has its own move and deletion (Moving and deleting
calendar workouts). It is shown disabled, with the reason, for the race ("The race is fixed."), today's workout once the
athlete has run today, a plan without a plan record, a plan also applied to another connected athlete, and an athlete
without a valid time zone. Past workouts stay missed; there is no skip and no undo. app default (no book source)

- **Check**: choosing it shows the workout and its date, "Deletes it from your calendar and the plan. Can't be undone.",
  the planned volume of its Monday–Sunday week with and without it, in the move preview's format, and each plan check
  the plan without it fails in a week where the plan with it passes, judged as a move's are (Moving workouts,
  "Violations"), or "No rule problems.". Findings warn and never block, and there is no reason field. Producing the
  check sends only GET requests; Cancel or Esc closes it. app default (no book source)
- **Confirmation**: Delete runs under the athlete's write lock and reads everything again first: the applied plan, the
  folder's workouts, the plan record, the athlete's events, today and today's run. The confirmation is bound to what
  was shown: the athlete and the selection epoch, the plan, the workout and its date, the matched calendar event and
  its plan links, today and the run status, and the volume and findings. Any difference sends nothing and shows the
  check again ("This changed since you looked; check it again."); a read that fails sends nothing. The event is the
  athlete's `WORKOUT` event on the workout's date whose `plan_folder_id` and `plan_workout_id` name it, or, for an
  event a move left without a link, the one the plan record maps to it; with none, nothing is sent. app default (no
  book source)
- **Order and recovery**: the plan record first stores the deletion as pending, with the deviations its check
  accepts. Then `DELETE /athlete/{athlete}/events/{eventId}`, then `DELETE /athlete/{owner}/workouts/{workoutId}`, each
  by id with no query and no body, never the `others` or `notBefore` options. While it is sent, the plan picker and the
  athlete switcher are locked ("Deleting…"). Answered or not, the removal is then read: the workout's events are
  looked for on every date the app reads events for, ten years either side of today and the workout's date (linked,
  mapped or with the deleted id; the client has no single-event read), as an event moved to another date is not gone.
  The event still there stops everything and drops the pending entry; another event of the workout still there records
  the event removed but leaves the folder workout, for **Retry** once it is gone; unreadable, the deletion stays
  pending and its workout stays in the plan everywhere, while the calendar page offers **Check again**. Once the event
  is known gone, whichever read finds it,
  the deletion is recorded (workout id, date, athlete, event id), the workout's moved entries and the deviations
  involving it are dropped, and each finding the check listed is stored as an accepted deviation with the reason
  "Deleted workout", so the same suggestion does not return; a finding about no workout (rule 5's peak) is stored for
  the plan's next workout and keeps its card away while that workout stays on its date, and only the card of the
  check it names, the plan's own taper's; a Realign that changes the plan type, the taper or the goal race does not
  carry it. A folder removal that fails
  leaves the workout in the folder: the calendar page lists it with **Retry**, which reads again first and sends
  nothing while the workout's event is still there on any date (linked, mapped or with the deleted id), nor for the
  race, a past workout or today's once run; a leftover whose date has passed says "This workout's date has passed;
  remove it in intervals.icu." and its Retry is off. A GET-only read-back (`delete-event`, `delete-workout`) marks the deletion
  complete only when both are gone, the event by the same read of every date. When the calendar first loads for an
  athlete, on an athlete switch and on **Check again**, a pending deletion is settled from reads alone: an event of the
  workout still there on any date means nothing was removed, none means the event was; one whose folder workout is gone
  is complete only once that read finds no event of it either. A settling that changes anything marks Suggestions out
  of date. app default (no book source)
- **Everywhere else**: a recorded deleted workout (its event gone) is left out of the plan by the analysis, the Dashboard, the
  calendar's folder view, moves (a move onto its date is a move, not a swap), Realign and the verifier, whether or not
  its folder still holds it, so its date is a rest day and it is never missed. Accepting a suggestion on the applied
  plan edits its workout and that workout's event in place and never re-applies the plan, so it cannot bring a deleted
  workout back. A revised or
  realigned plan carries no deletion, and its preview lists no dropped "Deleted workout" deviation. app default (no
  book source)

**Browser recovery.** A deletion is reserved in the browser's write journal before its first read: the folder workout,
its calendar event by its plan link, and the plan record. Before each removal is sent the journal records which one may
be in flight, the calendar event's or the folder workout's; if recording the first fails, the reservation is released,
as nothing was sent. A removal whose outcome stays unknown is never sent again: it stays pending, and an event still
there no longer drops the pending deletion, since the request could still arrive. Nothing runs past a cancellation; the
recorded phase covers a closed or crashed tab instead. The next review settles every athlete's pending deletions, each
under that athlete's write lock, from GET requests alone: nothing sent releases it, an event found gone records the
deletion as above (then **Retry** removes the folder workout), and a folder workout found gone completes it. When
intervals.icu no longer lists its plan folder, it is settled once its event and folder workout are both gone, and
otherwise released only by the user's confirmation. Anything else stays pending until the user checks intervals.icu and
confirms: an event still there then drops the pending deletion, a folder workout still there is left for Retry, and the
app warns that the original request could still arrive. Unfinished deletions the plan records hold without a browser
reservation, such as one imported from desktop, are then settled as on desktop, each reserved while it is read and
released however that ends. Each plan's record is read on its own for that, so a pending write elsewhere does not hold
it back; a plan with a pending write of its own waits for it. app default (no book source)

**Manual check M5, items 6 and 7** (for the user to run in intervals.icu, on a scratch synthetic athlete only; never run
by the tests): (6) delete a future workout of an applied app plan and confirm both the calendar event and the folder
workout are gone; on another workout, delete only the event in intervals.icu and confirm the folder workout stays, and
the other way round, so neither removal takes the other with it; (7) accept a suggestion on another workout of that
plan and confirm only that folder workout and its event change, the event keeping its id, date and plan links, and
the deleted workout stays gone. Accept never re-applies a plan, so this item no longer gates it.

Source: [WorkoutDeleteService.kt](/src/commonMain/kotlin/com/runningcoach/app/WorkoutDeleteService.kt),
[WorkoutDeleteRecovery.kt](/src/commonMain/kotlin/com/runningcoach/app/WorkoutDeleteRecovery.kt),
[DeleteCheck.kt](/src/commonMain/kotlin/com/runningcoach/domain/DeleteCheck.kt),
[AnalysisService.kt](/src/commonMain/kotlin/com/runningcoach/app/AnalysisService.kt)
Test: [WorkoutDeleteServiceTest.kt](/src/test/kotlin/com/runningcoach/app/WorkoutDeleteServiceTest.kt),
[PlanDeletionRecordTest.kt](/src/test/kotlin/com/runningcoach/app/PlanDeletionRecordTest.kt),
[CalendarDeleteHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/CalendarDeleteHolderTest.kt),
[CalendarEditWritePathTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/testing/CalendarEditWritePathTest.kt)

## Calendar workouts

Some athletes have no plan: an outside tool (an AI chat, a coach's spreadsheet) puts a week of workouts straight on
their intervals.icu calendar. The analysis reads those calendar workouts as an ad-hoc schedule and checks them with the
plan rules that need no training method, race or plan intent, judged against the athlete's own recent running; a fix
is an edit of that calendar event, accepted as plan edits are. app default (no book source) for each decision below
unless a rule names its source.

- **Which workouts**: WORKOUT events of a run type (Run, TrailRun, VirtualRun) dated from today through the analysis
  window (366 days), with no plan link (`plan_folder_id` and `plan_workout_id` empty) and not mapped by the applied
  plan's record to a workout it moved. Notes, other sports and events with no type are not read. Races (RACE_A/B/C
  events of a run type or none) are hard days for the hard-day check but never load. A WORKOUT named or labelled a
  race, or dated on a race event's day whatever its name (review RR-2), is that race: counted as rule 1 counts races,
  a hard day, and never edited.
- **Reading**: each event's steps are the `workout_doc` intervals.icu parsed from its description, mapped as a plan
  workout's are. A step is zoned by its label as a plan's are (`easy`, `long`, `warm up`, `T`, `I`, …), else by the
  band of the athlete's current fitness (the default anchor's VDOT) nearest its pace, else easy; kinds (easy, long,
  quality) and volume follow as for an external plan, walks counted. A workout whose steps can't be read (no steps, or
  a step with neither a distance nor a time) is listed as "couldn't read" and skipped, never guessed at. A pace target
  given as one value (`{"value": …, "units": "secs/km"}`, as a step written `- 8km 5:00/km Pace` may be stored) reads as
  a band 1% either side of it, as the race-pace band, for its volume and zone; the pace check judges and quotes the
  pace as stated, not the band's fast edge (review RR-1). A trim that leaves its pace keeps the single pace as written,
  and a re-pace writes the band. A target in units that name no distance (a pace zone, a percentage) stays unread.
  Only calendar events are read so (review RR-3): a plan's folder workouts read a single value as no pace target, as
  they always have.
- **Schedule**: the athlete's run workouts from this week's Monday, calendar and plan alike, dated from the week of the
  first of them, in the method of the applied plan (Daniels with none) and its unit (the display unit with none). Runs
  per week is the busiest week's count, as for an external plan.
- **Whole weeks** (review LC-1): the list's span runs from its first loose workout from today, or that week's Monday
  when the Monday is today or later (the list opens its week with rest), through as many whole 7-day periods as reach
  its last loose workout. Only a calendar week wholly inside the span, with every run in it read, is judged for weekly
  volume (rule 1) and long-run share (rule 2); a partial week, such as the rest of this week for a list starting
  Thursday, or both weeks of a "next 7 days" list from Thursday to Wednesday, gets only the per-run, hard-day, pace and
  availability checks, and never sets the level rule 1 holds later weeks to, as its other days are unknown, not rest.
  A 10-day list counts its second week's empty days as rest.
- **Beside a plan**: decision (request 2026-12-07, its recommended default): with a plan applied the loose calendar
  workouts are analysed too, as extra load. The plan's workouts on the calendar count in every week's volume,
  long-run share, hard-day spacing and per-run baseline, but only a loose workout is ever edited, and only suggestions about a loose workout are shown;
  what concerns the plan's own weeks stays with its rules, which are unchanged and never count the loose load. Each
  plan week is held to the volume the plan's own rule 1 holds it to (its stored levels for a plan built here, its
  ceiling and walked rise for an external one, its own volume where rule 1 holds it to nothing), never to a walk of the
  athlete's history (review LC-3); a week whose plan workouts already pass that limit is held to what they hold, so a
  cut is only ever the load the loose runs add, and never the plan's own excess. Weeks outside the plan are held to the
  plan's effective ceiling and the walked rise. A folder picked that is not the applied plan is analysed alone.
  On the web, this picked plan's supported workout Accept, goal edit and Calendar move are writable through the same
  folder-scoped browser recovery as desktop; they never re-apply the plan or create/update calendar events.
- **Rules applied**, each exactly as its plan rule defines it, unless noted:
  - Rule 0, return after a layoff, and the Limited card on LIMITED days (see Availability from the calendar), and rule
    8 while an injury report or an UNAVAILABLE SICK or INJURED span is open, which silences the rest as for a plan.
  - Away and unavailable days: a loose workout on a day an away period or an UNAVAILABLE SICK, INJURED or HOLIDAY span
    covers gets an advisory to take it off the calendar or move it; no edit makes a day free.
  - Rule 1, weekly volume: each week held to the athlete's ceiling override (beside a plan, its effective ceiling)
    and to the safe build rate walked from the athlete's current volume, as for an external plan; one week card spreads
    the cut over the loose runs as for a plan, a run over the per-run step cut to it first, and the long-run share held
    only in a week of 4 or more runs, as rule 2 holds it here (Daniels ch. 13; Daniels ch. 4).
  - Rule 1, per-run step: a run longer than the athlete's longest recent run (or earlier schedule week's) plus one step
    is shortened to that limit by its easy running; where that can't take enough off it gets rule 1's advisory. Unlike a
    plan's long runs, which the generator builds up over weeks, a calendar workout is cut. Decision (review LC-2): the
    limit chains from the proposed lengths, a loose run over its limit counting as cut to it, so each week steps up one
    step from what the athlete runs once the earlier cards are accepted; a recent longest run of 10 km with long runs of
    14, 16 and 17 km in three weeks proposes 11.6, 13.2 and 14.8 km. Chaining was chosen over a cap of the recent
    longest run plus one step per week elapsed, which would let a week with no long run bank steps.
  - Rule 2, long-run share: every whole week of 4 or more runs has its long run held to the method's share, with none of
    a plan's two non-consecutive exceptions, which suit a plan's build and no list of workouts (Daniels ch. 4). A week of
    fewer runs is not held to it: with 3 runs even equal ones make the long run a third of the week. app default (no
    book source)
  - Back-to-back hard days: a long run, session or race the day after another one: a loose session becomes easy running
    of the same duration, as rule 6 makes an extra session, the later one when both are loose; a loose long run gets an
    advisory to move it (Daniels ch. 13: hard days need easy days between them; spacing as the move check's). Races of
    the calendar and race-named workouts are hard days here, never edited.
  - Paces for current fitness, with a current VDOT only: a step faster than its band at that VDOT by more than 5 s/mi
    (the calendar's off-target tolerance) is re-paced to the band. Its band is its labelled zone's, easy for a warm-up
    or cool-down, and for an unlabelled step the fastest, R, so only a pace beyond all of the athlete's training paces
    is flagged; recoveries, strides and hill sprints are never judged (Daniels ch. 5).
- **Not applied**: rules 3 to 7, the threshold card, Away and Realign revisions, down weeks, tapers and every plan
  intent need a method, a race or a plan, and the page says "Not part of a plan: method-specific checks don't apply".
  Readiness stays advice only (see Wellness readiness), so it adds no caution here either.
- **Accept**: a fix is a `CalendarEdit`, or a `TrimWeek` week card (rule 1). A week card's Accept, under the athlete's
  write lock, re-reads every event it changes first and writes none unless each is still a loose run WORKOUT on its own
  day holding the name and text the card showed (else the card is analysed again, Stale); it PUTs them one by one by date, then reads
  all of them back. A failed PUT, one whose response was lost, a read-back that differs, or a cancellation restores the
  ones already sent, the last first, under `NonCancellable`, each only while it still holds its edit, by the same rules
  as one event's restore below; the receipt lists each workout as written, restored, not restored or uncertain. A
  read-back GET that fails leaves them written but unverified. In the browser, batch recovery journals every target before
  the   first PUT and never compensates with restore writes; see Browser recovery below. A move of a picked non-applied plan
  journals and reserves its folder, plan record and workout before writing; it has no calendar-event PUT. A single fix's Accept writes, under the athlete's write lock, one
  `PUT /athlete/{athlete}/events/{eventId}` with the event's new `name` and `description` alone: no date, category or
  plan link is sent, and no plan, folder or workout is created or changed. The event is read again first and written
  only while it is still a run WORKOUT on its day with no plan link and the name and text the card showed, and the
  athlete's settings are those analysed, else nothing is sent and the card is analysed again. It is read back; a PUT
  that failed after it may have landed, a read-back that differs, or a stop restores the name and text it had, only
  while the event still holds the edit, as the plan's in-place Accept restores. An edit keeps the event's own text,
  rewriting only the changed step lines (`WorkoutTextEditor`), and its name unless the edit changes its title, as for
  an external plan. An event whose text can't be rewritten exactly (steps with no description, a step without a
  distance or time and a pace, as by heart rate) gets its warning with no Accept.

**Manual check M7** (for the user to run in intervals.icu, on a scratch synthetic athlete only; never run by the
tests): add a WORKOUT through the API with only a description, and confirm `GET /athlete/{id}/events` returns its
`workout_doc` with the parsed steps; then accept a calendar workout's fix and confirm intervals.icu re-parses the new
description into `workout_doc` and keeps the event's date, type and category. Also add a WORKOUT whose step has one
pace (`- 8km 5:00/km Pace`) and note the shape of its `pace` target in `workout_doc`: the API's OpenAPI schema types
`workout_doc` as an untyped object, so the step target shape is not documented there; the app reads `start`/`end` or
`value` with `units`, as intervals.icu's forum shows for power targets. Until then, a calendar without `workout_doc`
reads every workout as "couldn't read", and a single pace in another shape as no pace.

Source: [CalendarWorkouts.kt](/src/main/kotlin/com/runningcoach/domain/CalendarWorkouts.kt),
[CalendarRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/CalendarRules.kt),
[RulesEngine.kt](/src/main/kotlin/com/runningcoach/domain/RulesEngine.kt),
[AnalysisService.kt](/src/main/kotlin/com/runningcoach/app/AnalysisService.kt),
[AcceptService.kt](/src/main/kotlin/com/runningcoach/app/AcceptService.kt)
Test: [CalendarWorkoutsTest.kt](/src/test/kotlin/com/runningcoach/domain/CalendarWorkoutsTest.kt),
[CalendarWorkoutsServiceTest.kt](/src/test/kotlin/com/runningcoach/app/CalendarWorkoutsServiceTest.kt),
[CalendarSuggestionsTest.kt](/src/test/kotlin/com/runningcoach/ui/CalendarSuggestionsTest.kt)

## Moving and deleting calendar workouts

Decision (user request, 2026-12-07): a calendar workout that is not part of a plan (Calendar workouts, "Which
workouts": a run WORKOUT event with no plan link that the applied plan's record does not map to a moved workout), dated
today or later, can be moved to another date or deleted from the calendar drawer, which labels it "Calendar workout, not
part of a plan" and offers **Move to…** (the date picker, from today through the analysis window, or a drag of its
chip) and **Delete workout**. The preview, Save or Delete, Cancel, Esc and the receipt work as a plan workout's do
(Moving workouts, Deleting workouts). Nothing touches a plan, a folder, a workout or a plan record. app default (no
book source) for each decision below.

- **Hard blocks**: no edit is saved to or from a date before today ("Dates before today can't be changed."), to or from
  today once the athlete has run today, onto a day covered by a RACE_A, RACE_B or RACE_C event or holding a race
  workout ("Race day (…)"), onto a day already holding a WORKOUT, or without the athlete's time zone ("Set your time zone
  in intervals.icu to move workouts.", "… to delete workouts."). A race-classified loose workout (named or labelled a
  race, or on a race event's day, as the analysis reads it) is fixed: "The race is fixed.". One that is no longer loose
  when read again is refused.
- **Swaps**: decision (request 2026-12-07, its recommended default): a day holding exactly one other loose workout, not
  a race, swaps the two, each event moving to the other's date. The partner lands on the workout's own day, which is held
  to the same blocks as a destination (review LEC-1): no race event or race workout there, and no WORKOUT but the two.
  Its refusal names that day, not the one chosen (review RR-1): "Swapping would put Tempo on Tue 9 Mar, which holds a
  plan workout; move this workout to a free day instead.", "… which holds another workout; …", or "… on a race day
  (Parkrun, Tue 9 Mar); …".
  A day holding a plan workout is refused ("That day holds
  a plan workout, which a calendar workout can't swap with yet; choose another day."), as is one holding any other
  WORKOUT or more than one ("That day already has a workout; choose another day.").
- **Warnings**: the preview lists each finding of the calendar-workout checks (Calendar workouts, "Rules applied") that
  the calendar as the edit would leave it has and the calendar as read does not: back-to-back hard days and an away,
  unavailable or limited day (each by its workout and date), a week over its volume limit and a long run over its share
  of the week (each by its week), and a run over the per-run step (by its workout). Both are judged by one analysis of
  the calendar read now, beside the applied plan as Suggestions judges it, with no rejection applied. Paces, a layoff's
  return and an open injury do not depend on the date and are left out. Decision: these are warnings only, with no
  "Accept deviation" and no reason: a calendar workout has no plan record to keep a reason in, and once the edit is
  saved Suggestions lists what to change, so Save stays enabled whatever they say. The preview also shows the planned
  distance of each week it touches before and after, as the calendar's week column reads it.
- **Move write**: under the athlete's write lock the event (and a swap's partner), the dates it leaves and enters
  (with the events of a year before them, as a plan move reads, so a race that began earlier and still covers a date is
  seen; review LEC-2), today, today's run and the plan record's map are read again; a hard block now refuses it, and any other difference
  from what the preview read sends nothing and shows the preview checked again ("This changed since you looked; check it
  again."). Then one `PUT /athlete/{athlete}/events/{eventId}` per event (the client's own retries of that same request
  on a 429, a 5xx or a transport failure aside; the app never issues it again once the client gives up; review LEC-4)
  carries its `start_date_local` (and an
  `end_date_local` it has) the same days later at the same time of day, and nothing else: no name, description,
  category or plan link. A swap writes the moved event first, then its partner. On desktop, a PUT that fails, or whose answer is
  lost, is read once: an event that holds the move is put back on its old date, one on its old date was not moved, one
  elsewhere changed since and is left, and one that cannot be read is reported as unknown and never sent again; a swap's
  first event is restored the same way once its second PUT fails. Once every PUT landed the events are read back: each
  must be on its new date and time with its name, description, type and category as read and still no plan link, else
  the move is restored the same way; a read-back that fails leaves it written and says it is unverified. A stop
  restores what it may have written before the lock goes.
- **Delete write**: under the write lock the event is read again and must match the preview, as for a move; an event
  already gone sends nothing ("This workout is no longer on your calendar on that day; refresh the calendar."). Then one
  `DELETE /athlete/{athlete}/events/{eventId}`, by id with no query and no body (the client's own retries of that same
  request aside), and, answered or not, one read of the athlete's events ten years either side of today and its date:
  gone is deleted, still there (on any date) is not, and a read that fails says it couldn't tell. The app never issues
  it again once the client gives up.
- **Browser**: the web app enables these actions with durable, cross-tab reservations and a journal. With an applied
  plan it refuses unlinked workouts if that plan's browser history is missing or belongs to another athlete; without
  an applied plan the user confirms starting browser history. The browser records the intended event writes before
  sending. After interruption or a lost response, Check again reads only; it never resends or restores a partially
  completed swap. An unverified change remains reserved until read-back settles it or the user explicitly releases it
  after checking intervals.icu, acknowledging that the earlier request could still arrive.

Source: [CalendarWorkoutEdits.kt](/src/commonMain/kotlin/com/runningcoach/domain/CalendarWorkoutEdits.kt),
[CalendarWorkoutEditService.kt](/src/commonMain/kotlin/com/runningcoach/app/CalendarWorkoutEditService.kt),
[CalendarLoose.kt](/src/commonMain/kotlin/com/runningcoach/ui/CalendarLoose.kt)
Test: [CalendarWorkoutEditsTest.kt](/src/test/kotlin/com/runningcoach/domain/CalendarWorkoutEditsTest.kt),
[CalendarWorkoutEditServiceTest.kt](/src/test/kotlin/com/runningcoach/app/CalendarWorkoutEditServiceTest.kt),
[CalendarLooseHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/CalendarLooseHolderTest.kt)

## Availability from the calendar

Sick, injured and holiday days are added on the calendar and written to intervals.icu as SICK, INJURED and HOLIDAY
events, one source of truth that the analysis already reads; the app edits and deletes such events whoever made them.
app default (no book source)

- **Gestures**: a click on empty day space (anywhere in a day cell but a chip or a span bar, the day number included),
  or a press that moves less than the platform's drag slop, opens the editor on that day; past the slop it is a range
  drag, which marks the days from the press day to the day under the pointer and opens the editor on them when let go.
  Let go outside every day, or ended by Esc, it opens nothing. A press on a chip is the chip's, so a drag still moves a
  workout; a click on a span bar opens its detail. Nothing opens while a move or a delete check is open. app default (no
  book source)
- **Editor**: type Sick, Injured or Holiday (Holiday preselected for an entry starting after today, else Sick);
  Unavailable, Limited or Available (Unavailable preselected); a Limited cap of 1 to 600 whole minutes or none; a note.
  At most 366 days. Spans and away periods it overlaps are named on one "Overlaps:" line, and saved anyway: the rules
  already take the most restrictive span on each day. An entry identical to one already there (category, days, name,
  note, availability and a Limited cap) is not sent again. app default (no book source)
- **Encoding**: `POST /athlete/{athlete}/events` or `PUT /athlete/{athlete}/events/{eventId}`, no query, with
  `category`, `start_date_local` = `{first}T00:00:00`, `end_date_local` = `{last+1}T00:00:00` (the exclusive midnight
  end the app reads, the convention of real one-day events), `name` (the type's name for a new entry; an edit keeps the
  event's name unless the type changed and the name was the old type's), `training_availability` (always),
  `max_training_time` (minutes × 60 for Limited with a cap; on an edit JSON null otherwise, and an untouched cap keeps
  its seconds) and `description` (the trimmed note; on an edit `""` when blank). `can_train_sports`, `plan_folder_id`
  and `plan_workout_id` are never sent, so the app reads back exactly what it wrote. The calendar labels an event named
  after its type by the type alone. app default (no book source)
- **Safety**: every write runs under the athlete's write lock, for the athlete and selection epoch the editor opened
  on, checked again just before the write. A GET of the athlete's events comes first and a failed read sends nothing:
  a new entry's over its days, an edit's or delete's over the event's days and a year either side, in which the event
  is looked up by id, so one moved in intervals.icu is still found (the client has no single-event read). An edit or
  delete is sent only while the event is still there, still SICK, INJURED or HOLIDAY, and reads exactly as shown
  (category, days, name, note, availability, cap, sport limits), else the editor reloads it, or says it is gone. An
  event with sport limits (`can_train_sports`) set in intervals.icu is not edited in the app, as a PUT may not keep
  them, whether they were there when the editor opened or were set since; it can be deleted. A delete is by id with no
  query and no body. A POST retried after a transient failure is answered by an event already there only when it
  holds every field sent (cap and note included) and the read before the POST did not list it, so an existing entry
  is never taken for the new one. app default (no book source)
- **Read-back**: a GET after every write finds the event by id, over its days and the days the write's answer holds,
  a year either side. Saved as sent, the drawer shows it with "Saved to intervals.icu."; otherwise it names what
  differs (type, dates, availability, cap, note) and the dates intervals.icu shows, and the editor stays open on the
  event as read, or as the write answered when the read misses it, so Save again edits that event rather than adding
  another. A new entry with no event known stays new, and Save gives way to Check again, which looks for the entry as
  sent before anything is sent again. A delete whose answer failed counts as done once the GET no longer finds the
  event; one answered but not read back closes its confirmation and says so. app default (no book source)
- **Settings**: Time off and injuries lists the athlete's span events from 365 days before today to 730 after it, the
  away periods and legacy injury reports, with Edit and Delete; away periods and legacy reports stay in the app.
  New Suggestions reports create a SICK or INJURED event through the span editor, and Mark resolved edits that event's
  last day. An unmarked SICK or INJURED event from intervals.icu is never deleted silently: resolving it on its start day
  opens the ordinary delete confirmation, while resolving it later shortens it to the day before resolution. Existing
  local injury reports remain readable, editable, and part of analysis without automatic migration.
  Each source is read on
  its own, so one that fails leaves the others listed. An away period is deleted by its stable id, and an injury report
  edited or deleted only while it still reads as listed. A change made there, or on the calendar, reloads the plan
  builder and stales Suggestions. The list shows first the entries whose last day is today or later (an open injury
  report always), then those that ended in the last 90 days (`RECENT_DAYS`) against the athlete's today, and keeps
  older ones behind "Show older (N)", so years of history stay out of the way. app default (no book source)

**Manual check M5, items 1 to 5** (for the user to run in intervals.icu, on a scratch synthetic athlete only; never run
by the tests): (1) add Sick, Unavailable, Mon 7 – Wed 9 Dec in the app and confirm intervals.icu shows exactly 7–9 Dec,
noting `end_date_local` from `GET /athlete/{id}/events/{eventId}`; until then, verify a multi-day entry in intervals.icu
before relying on it; note too whether that GET answers 404 once the event is deleted: the app does not call it yet,
and looks an event up by id in a list of the year either side of its days, so one moved further reads as gone; (2)
create a SICK event through the API without `training_availability` and note what intervals.icu stores (the app always
sends it); (3) edit it to Limited 45 min, then to Limited with no cap, and confirm `max_training_time` is cleared, and
that a GET returns the cap and description exactly as sent: a retried POST's duplicate check compares them, so one
stored otherwise is posted again; (4) change its type to Holiday and confirm the same id is now HOLIDAY; (5) edit the dates
of an event made in intervals.icu with `can_train_sports` set and confirm its list and name are unchanged; until then
the app refuses to edit such an event. A failure of 1 changes the end-date convention; a failure of 3 or 4 shows as a
read-back difference.

**Browser.** The web calendar and Settings → Time off and injuries share the desktop editor, list and drawer. A new
entry's editor keeps one create identity from opening to closing, sent as `external_id`. Each create, edit and delete
is recorded in the browser's write journal before it is sent. An answer that is lost keeps it pending, and the Time off
list and the calendar list every pending entry, by athlete, on load and on Refresh. Each has Check again, and
"I've checked intervals.icu — release" with the warning that the earlier request could still arrive; both act for the
selected athlete only. A create found by its own `external_id` settles on any read: as sent, it is saved; changed in
intervals.icu since, it is shown for review with a note that it changed outside RunningCoach. The editor keeps that
match key, so its Check again finds the event even after the create settled elsewhere. Otherwise nothing settles
without that release, and nothing is sent again before it. A new entry or edit over days that another pending change
holds is refused with "A change on these days is still pending; check it first." Away periods and injury reports are kept in the browser's own record, in the
athlete's partition, never in desktop's file. The list says that those kept only in the desktop app aren't known
there. The browser creates its record for them when it has none. A pending write that reserves the athlete's
partition, such as a threshold change, refuses their saves until it is settled. Suggestions reports use this journaled
span path; legacy local injury reports remain visible and editable, and resolving one of those changes its local record.
app default (no book source)

Source: [AvailabilityService.kt](/src/commonMain/kotlin/com/runningcoach/app/AvailabilityService.kt),
[SpanEditorHolder.kt](/src/commonMain/kotlin/com/runningcoach/ui/SpanEditorHolder.kt),
[TimeOffHolder.kt](/src/commonMain/kotlin/com/runningcoach/ui/TimeOffHolder.kt),
[BrowserTimeOff.kt](/src/wasmJsMain/kotlin/com/runningcoach/web/BrowserTimeOff.kt)
Test: [AvailabilityServiceTest.kt](/src/test/kotlin/com/runningcoach/app/AvailabilityServiceTest.kt),
[BrowserTimeOffTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/web/BrowserTimeOffTest.kt),
[CalendarSpanEditHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/CalendarSpanEditHolderTest.kt),
[CalendarSpanEditUiTest.kt](/src/test/kotlin/com/runningcoach/ui/CalendarSpanEditUiTest.kt),
[TimeOffHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/TimeOffHolderTest.kt)

## Wellness readiness

The Dashboard's Readiness card reads HRV, resting heart rate and sleep (intervals.icu's `hrv`, `restingHR` and
`sleepSecs` wellness fields). Each field's recent value is the mean of the last 7 days, today included; its normal
range is the mean of the 28 days before them, less and plus one sample standard deviation. That half-width is never
less than the field's day-to-day noise: 3 ms for HRV, 2 bpm for resting heart rate and 20 min for sleep, so a steady
or whole-number baseline (every day at 48 bpm) does not shrink the range to a point that one beat more falls outside.
app default (no book source) for those floors. A field is judged only with at least 3 recent values and 14 baseline
values. The verdict is "take it easier" when any judged field is outside its
range on the worse side (HRV or sleep below it, resting heart rate above it), else "ready" when at least two fields are
judged, else unknown. A value outside the range on the better side never counts against the athlete. Readiness is
advice only: it never changes the plan or a suggestion. app default (no book source)

Source: [WellnessReadiness.kt](/src/main/kotlin/com/runningcoach/domain/WellnessReadiness.kt)
Test: [WellnessReadinessTest.kt](/src/test/kotlin/com/runningcoach/domain/WellnessReadinessTest.kt)

## Fitness, fatigue and form

The Dashboard's Fitness card shows intervals.icu's own figures, never the app's: `ctl` (Fitness) and `atl` (Fatigue)
from the wellness records of today − 6 weeks through today + 2 weeks, today being the athlete's, read with the
readiness tiles' wellness in one request. Form is `ctl` − `atl`. Days after today are intervals.icu's projection from
the planned workouts, drawn dashed; a day without both `ctl` and `atl` is left out, so with no projection the chart
ends at today. Figures round to whole numbers after calculation. Settings → Display → **Form shown as** offers
**Follow intervals.icu** (default), **Percent of fitness**, and **Absolute**. Follow reads the owner's
`icu_form_as_percent` boolean from the athlete profile; that is the actual field in the
[OpenAPI](https://intervals.icu/api/v1/docs) `GET /api/v1/athlete/{id}` response schema (`WithSportSettings`), not
`measurement_preference`. The [Fitness page guide](https://forum.intervals.icu/t/fitness-page-a-guide-to-getting-started/17702)
describes choosing absolute or percentage of Fitness. If the profile field
is missing or cannot be read, Follow safely shows Absolute until a later successful read. An explicit choice overrides
the owner's setting and is stored only on this device (desktop preferences file or browser local storage); it does not
change intervals.icu. Selecting Follow again resumes the owner's preference.

In Percent of fitness mode, Form is `(ctl − atl) / ctl × 100`; where `ctl ≤ 0`, Form is `—` on the card/text and that
day is omitted from the Form plot and zone scale. The chart caps plotted points at ±100%; the card, labels and
accessible text keep the true value. Form is rounded to a whole percent before zone classification, matching the
displayed number; the bands and colored line split at the corresponding half-point boundaries. The five percentage
zones are Transition `> +20%`, Fresh `+5%…+20%`,
Grey zone `−10%…+5%`, Optimal `−30%…−10%`, and High risk `< −30%`. Since classification uses the displayed whole
percent, the continuous chart bands and line splits fall at the corresponding half-point boundaries: +20.5, +4.5,
−10.5 and −30.5. The exact percentage cutoffs are listed in the Intervals.icu forum post
([post 49](https://forum.intervals.icu/t/any-reviews-or-comparisons-of-the-wealth-of-ai-tools-for-intervals/123739/49));
Intervals.icu's author also confirms that its Form % uses the same zone cutoffs as absolute Form
([reply 2](https://forum.intervals.icu/t/zones-of-form-in-fitness-chart/3623/2)). The user's `icu_form_as_percent`
setting is evidence for choosing the display, not for thresholds.

Absolute mode retains today's `ctl − atl` values and zone boundaries exactly: Transition from +25, Fresh from +5,
Grey zone from −10, Optimal from −30, High risk below. The setting is display-only: no rule or suggestion reads Form.
The Dashboard card, chart text/point alternatives and plan-builder projection (including its line colors, band labels,
and text alternatives) use the same selected mode.

**Manual check M6** (for the user to run against intervals.icu's Fitness page; never run by the tests): on the
Dashboard, note the Fitness card's Fitness, Fatigue, Form and form zone for today, and the figures of its last
projected day (the chart's end labels for Fitness and Fatigue); compare the displayed Form and zone with intervals.icu
using the same selected Form display. In percent mode, check the ratio and percentage zone cutoffs above. A mismatch
means the card reads another field or rounds differently.

Source: [DashboardFitness.kt](/src/commonMain/kotlin/com/runningcoach/ui/DashboardFitness.kt),
[DashboardHolder.kt](/src/commonMain/kotlin/com/runningcoach/ui/DashboardHolder.kt),
[Display.kt](/src/commonMain/kotlin/com/runningcoach/ui/Display.kt),
[AthleteDto](/src/commonMain/kotlin/com/runningcoach/data/Dtos.kt)
Test: [DashboardFitnessTest.kt](/src/test/kotlin/com/runningcoach/ui/DashboardFitnessTest.kt),
[FitnessChartProjectionTest.kt](/src/test/kotlin/com/runningcoach/ui/FitnessChartProjectionTest.kt),
[DashboardHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/DashboardHolderTest.kt)

## Plan builder estimate

The plan builder automatically calculates starting Fitness (CTL) and Fatigue (ATL) values and shows them in an
estimate-only Fitness/Fatigue/Form chart; they are not form inputs. For a future start it uses intervals.icu's complete
`ctl`/`atl` wellness pair on the day before the plan starts; for a start today or earlier it uses today's pair. If that
future day is missing and projected history has enough calendar coverage, it carries the latest complete pair forward
using the estimated loads of those projected calendar runs. With no complete pair, it starts at zero and applies those
estimated loads. Wellness-unavailable remains distinct from no history. Without a usable history projection, it decays
the latest complete pair without training:
`value × exp(−days / τ)`, with `τ = 42` days for CTL and `τ = 7` days for ATL. With no pair and no projected loads, or if
the wellness read fails and no projection is usable, both values default to `0`. These fallback choices are app defaults
(no book source).

When the builder creates a folder, it sends the calculated CTL/ATL values as the intervals.icu folder fields
`starting_ctl` and `starting_atl`. The OpenAPI `Folder` and `CreateFolderDTO` schemas for
`POST /api/v1/athlete/{id}/folders` define both fields as integers
([OpenAPI](https://intervals.icu/api/v1/docs)). The schema does not specify a rounding direction, so the app rounds
these values directly to the nearest integer before sending. If an anchor is marked unavailable, omit its key. The app includes
these fields only on the folder-creation POST; it does not rewrite
the full folder document, so rollout settings and other existing folder fields stay untouched. Away and Realign
replacements read wellness again and calculate the values for their requested start date with `FitnessProjection`,
falling back field-by-field to the source folder's values, then omitting a missing field.

Intervals.icu cannot calculate load for these not-yet-written workouts, so each preview workout gets an app estimate from
its generated steps. A time step uses its stated duration; a distance step derives duration from its distance and target
pace. Target paces come from the plan's VDOT bands, and the threshold reference is that VDOT's T pace (also for Singles
plans). Each step contributes `duration in hours × (T pace / step pace)² × 100`; workout steps and repeat counts are
summed. The intervals.icu OpenAPI `Activity` schema exposes `icu_training_load` on activity summaries. The app calibrates
raw estimates by the median of
`intervals.icu icu_training_load / raw pace-load estimate` for recent completed running activities with distance, moving
time and an upstream load. At least three valid runs are required for an athlete-specific scale; below that the app uses
the unscaled estimate. The preview identifies estimates with its "Fitness projection" title and per-workout "Est. load"
chips. Planned workout load and the projected chart are estimates, not inputs to plan generation, checks or writes.

Starting from the calculated values, the chart applies each plan day's total estimated workout load with the exponential recurrence
`next = previous + (daily load − previous) × (1 − exp(−1 / τ))`, using the same 42-day CTL and 7-day ATL constants.
When the plan starts today, the values still use today's intervals.icu wellness, but the chart's anchor date is yesterday
so today's estimated workout load is included in its first projected step.
Fitness and Fatigue share a chart; Form is plotted beneath in a second chart with its own value range, so the difference
remains legible rather than being compressed against CTL and ATL. The Dashboard keeps its dashed style for future
projection days. The plan preview draws its estimated lines solid and omits the Start/Estimated callouts above its
charts. Its x-axis selects one fitting cadence—weekly, every two weeks, then every
four weeks or a wider multiple of four—and labels every selected Monday tick without overlap.

The plan preview follows the same device-local Form display choice as the Dashboard: absolute mode keeps the existing
`ctl − atl` values, bands and range exactly; percentage mode uses `(ctl − atl) / ctl × 100`, skips points with
`ctl ≤ 0`, caps plotted percentage points at ±100% while keeping their displayed values exact, and draws the percentage
bands at the rounded-zone transition boundaries. Its legend runs from Transition down to High risk
and names each zone only, without its range, in both modes. Each Form line segment is split and colored by its selected mode's zone at
interpolated threshold crossings, using the theme's existing error, success, neutral, data and attention roles. Its
screen-reader description uses the same mode and gives the zone at the start, highest-Form day and end. The Dashboard
keeps its existing Fitness/Fatigue graph and Form scale; it does not draw this Form line chart.

Load-estimation choices above are app defaults (no book source). Source: [TrainingLoad.kt](/src/commonMain/kotlin/com/runningcoach/domain/TrainingLoad.kt),
[SharedGeneratorHolder.kt](/src/commonMain/kotlin/com/runningcoach/ui/SharedGeneratorHolder.kt).
Tests: [TrainingLoadTest.kt](/src/commonTest/kotlin/com/runningcoach/domain/TrainingLoadTest.kt),
[FitnessProjectionTest.kt](/src/commonTest/kotlin/com/runningcoach/domain/FitnessProjectionTest.kt),
[GeneratorPrefillTest.kt](/src/test/kotlin/com/runningcoach/ui/GeneratorPrefillTest.kt),
[GeneratorHolderTest.kt](/src/test/kotlin/com/runningcoach/ui/GeneratorHolderTest.kt).

## Plan writes in the browser

Creating, applying, replacing, revising or realigning a plan is many requests: the folder, each workout, the apply,
and the removal of each replaced workout. Desktop sends them in one go. In the browser a tab can close or crash part
way and a request can land without its answer, so the browser records each step and finishes the plan from fresh
reads rather than starting again. The browser's New plan screen and Suggestions screen use this recovery for
creating, applying, replacing, revising and realigning plans. Suggestions offers
the Away card's review and Apply flow, including its confirmed replacement
preview, and the Plan header offers Realign for a supported applied plan.
Both revisions keep the shared folder-details block in sync. Their journal
reserves the replaced plan, confirmed events and affected calendar spans, as
well as the plan record and athlete preferences; conflicts with moves, loose
edits, Accept, time off, threshold and plan-details writes are checked in both
directions. A lost or partial write stays pending for Check again or explicit
release after checking intervals.icu; the recovery panel warns that an earlier
request could still arrive. The web uses only its own away periods and
intervals.icu availability events, so desktop-only away periods remain unknown. New injury or illness reports on
Suggestions are SICK or INJURED calendar events shared by desktop and web; Mark resolved edits their last covered day.
Older local `injuryReports` remain readable and continue to drive analysis, but are not automatically migrated.

Before creating a plan, the browser checks for local safety history. If the applied plan has no browser record, the
user must acknowledge that history starts here; an owned outside plan also needs a method choice. A later complete
shared details block upgrades the outside record without discarding browser-local history. The screen warns that
device-local away periods, legacy injury reports and builder-only effort marks may differ across devices, and that
edits from another device can race with a checked write.
The athlete's time zone must be valid before the form is offered. New plans use the selected display units. The
recovery panel lists unfinished plan writes for all connected athletes, with their dates, since an unfinished write
for another athlete can also block a plan using the same folder name.

- **Reserve first**: under the athlete's and the owner's library write locks, before anything is read for the write,
  the browser saves its intent, reserving a create identity for the athlete, the whole plan it replaces and every
  calendar event the confirmed replace prompt counted, linked or not. Another operation on any of these is refused
  until the write ends. Once the new folder exists, the reservation grows to cover it and its record. A write that
  sent nothing is released.
- **One step at a time**: before each request the intent records that it is being sent; once answered, the next
  record holds its result (the folder or workout id, the apply, the removed event). The plan's record is stored after
  the apply, as on desktop, and a write ends only when the folder, its workouts and the applied plan read back as sent.
- **Unfinished writes**: a request with no clear answer stops the write and keeps it, and another plan write for that
  athlete or folder name is refused. **Check again** reads intervals.icu and counts as landed: the one folder of the
  same name and start, only while it is empty, not applied and has no plan record (the write sends no workout before
  it records its folder, so one holding any of these is someone else's); the one new workout of the expected day and
  name; the new plan applied; or the removed event gone. The remaining steps are then sent. Anything else, several
  folders or another workout, leaves it unresolved. One not found may still arrive, so nothing is sent until the
  user, having checked intervals.icu, chooses to send it again, accepting it could duplicate, or abandons the write,
  which leaves what was created in place (a complete folder keeps its record; a partial one keeps its name taken).
  The folder name is only a best-effort match key.
- **Removals on a later day**: a write finished on a later run first reads today and the replaced plan's workouts
  again, as the first run did just before its removals, and removes only those still dated today or later (today's
  kept once run). The rest are kept, or all of them without the athlete's time zone, and the result counts every
  workout kept over all its runs. A removal whose DELETE was sent but not answered is never kept this way: Send again
  sends it only while its workout may still be removed, and otherwise the write stays unresolved, as the first DELETE
  may still arrive.
- **Scoped history**: each safety-history read and write names only its athlete, plan and folder, so a pending plan
  write blocks only those reads that depend on what it reserves.

Source: [PlanWriter.kt](/src/commonMain/kotlin/com/runningcoach/app/PlanWriter.kt),
[PlanWriteRecovery.kt](/src/commonMain/kotlin/com/runningcoach/app/PlanWriteRecovery.kt),
[PlanWriteMatching.kt](/src/commonMain/kotlin/com/runningcoach/app/PlanWriteMatching.kt),
[BrowserPlanWriteRecovery.kt](/src/wasmJsMain/kotlin/com/runningcoach/app/BrowserPlanWriteRecovery.kt)
Test: [PlanWritePathTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/testing/PlanWritePathTest.kt),
[PlanWriteFaultTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/testing/PlanWriteFaultTest.kt),
[BrowserPlanWriterTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/app/BrowserPlanWriterTest.kt),
[BrowserGeneratorTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/web/BrowserGeneratorTest.kt),
[BrowserGeneratorSetupTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/web/BrowserGeneratorSetupTest.kt)

## intervals.icu traps (§8)

### Trap: `day_of_week`'s numbering is unstated

Unverified: the athlete's `training_availability` list numbers its weekdays in `day_of_week`, which the OpenAPI
schema (`AthleteTrainingAvailability`) types as an integer without saying which day is which. The two usual
numberings, ISO 1 = Monday through 7 = Sunday and 0 = Sunday through 6 = Saturday, agree on 1 to 6 and differ only on
Sunday. The app reads 1 to 7 as ISO and 0 as Sunday too, so Sunday is right under either. Any other value, or none,
is ignored and logged once per profile read. The list itself may be missing or null; either leaves every weekday
NORMAL.

Source: [DtoMapping.kt](/src/commonMain/kotlin/com/runningcoach/app/DtoMapping.kt)
Test: [DtoMappingTest.kt](/src/test/kotlin/com/runningcoach/app/DtoMappingTest.kt)

### Trap: `day` is an offset from the folder start

A plan workout's `day` counts from the folder's start date, so day 0 is the start date itself. A folder that does not
start on a Monday cannot be laid out in weeks and is reported instead of being guessed at.

Decision: intervals.icu places an applied plan's workouts from its `training_plan_start_date`, which the athlete may
have chosen in intervals.icu, not from the folder start. An Accept on the applied plan therefore never re-applies it,
which could also add a moved workout's event again or bring a deleted one back: under the athlete's write lock it reads
the athlete's events from today on and finds the workout's one WORKOUT event, linked to the folder and workout or, with
no link of its own, mapped to it by the plan record. With none, two or more, or an unreadable calendar, it is refused
before anything is written; so is an event whose name or description no longer matches the workout the user previewed
("this workout was changed in intervals.icu; analyse again"). So is a workout of steps alone whose encoded text would
not read back, as the app reads intervals.icu's steps, as the very same steps: every time and distance (a paced step's
derived one too), pace band, label, intensity and repeat ("this workout can't be edited safely from RunningCoach; edit
it in intervals.icu"), as it could not be restored exactly. A km distance to three decimals, a pace with a fraction of a
second, or a pace per km (the restore text is written per mile) is refused; a workout with a description, as every
workout the app writes has, is not. Known limit: the app reads step times in whole seconds, so a step of steps alone
timed to a fraction of a second (e.g. 600.4 s, which intervals.icu itself never writes from text) passes the check and
would be restored as 600 s. It PUTs the folder workout, re-reads the applied plan, reads the event again, then
PUTs that event in place with the new name and description, its id, date and category kept and its plan links sent as it
holds them, and reads both back. An event whose name, description or plan links changed since the first read, other than
to the edit itself, or that cannot be read again, is not written: the workout is restored ("This workout was changed in
intervals.icu; analyse again"). A workout PUT that failed but may have landed (5xx, transport, unreadable 2xx), a plan
applied or restarted since the first read, a failed event PUT, a read-back that reports a mismatch, or a cancellation
restores what was written, last written first, under `NonCancellable`. A restore reads each object first and writes back
the exact text it was read with (its description, or its steps encoded as the app writes them, from which intervals.icu
rebuilds them), its name always sent, only while it still holds what the Accept wrote, an event its name, description
and plan links alike; one changed since is left and reported as not restored. A read-back GET that fails restores
nothing: both objects are reported as written but unverified, in a Failure naming that GET. An Accept on a plan that is
not applied edits the folder workout only, and its receipt names the folder, not the calendar. A rule 1 week card's
Accept checks every workout it changes this way before writing any, then writes them one by one by date, each as above
(workout, plan, event, read-back); once one fails, it restores itself as above and the workouts written before it are
restored too, the last first, under `NonCancellable`, by the same rules, and the read-back verifies all of them, failing
if any written workout is missing from the folder. A read-back GET that fails restores nothing, as for one workout and
for a calendar week card: the workouts before it, already read back, and that one stay written, the last unverified,
and the ones after it are not sent; the receipt says which. The accepted deviations of every workout it wrote, the
unverified one too, are dropped as after a full Accept, as for a single Accept whose read-back GET fails.
Decision (user, 2026-12-07): the in-place pattern was chosen over a Realign-style new plan version, as a week's trims
change no dates or structure, an external plan has no revision, and a revision would delete and re-create every
planned workout from today. See
[AcceptService.kt](/src/commonMain/kotlin/com/runningcoach/app/AcceptService.kt) and
[AcceptServiceTest.kt](/src/test/kotlin/com/runningcoach/app/AcceptServiceTest.kt).

**Browser recovery.** An Accept is reserved in the browser's write journal before its first read: its folder, plan/workout
targets, applied-plan resource where applicable, athlete preferences and analysis calendar window. Folder and whole-plan
reservations conflict symmetrically with every other pending browser write. A picked non-applied plan has no calendar
event target; its single-workout and week Accepts update only the folder workout. Once checked as above, the reservation
adds every discovered calendar event by ID and plan link, and journals every intended PUT with its before/after fields
before the first request. The batch advances its durable progress before each PUT; it never blindly resends a request,
and it never sends compensating or restore writes. A response that is lost, a read-back that differs or fails, a
selection change, or a stop leaves the batch pending and blocks conflicting writes to its targets, plan, preferences
and date span. The next review checks every athlete's pending Accepts under that athlete's write lock using GET requests
only. If every target reads as written, plan Accept drops deviations involving those workouts with scoped preferences
access and releases the journal. Otherwise it remains pending for Check again or explicit release after the athlete
checks intervals.icu; explicit release performs no writes, keeps deviations for targets not known to be written, lists
each target's read-back state and warns that an earlier request could still arrive. The same rules apply to a single
unplanned calendar workout, a calendar week card and a plan week card. Desktop retains its restore behavior above.
If a plan-week read-back GET fails, deviations for workouts already written and the current in-flight workout are
dropped immediately, matching desktop; workouts not yet sent keep their deviations.
The web Suggestions page checks these records on entry and lists unresolved Accepts with Check again and explicit
release controls. It offers single-workout plan edits for the applied or picked plan, plan-week and calendar-workout
Accepts, and threshold changes; unsupported writable suggestions direct the user to the desktop app. Reject and Dismiss save the suggestion fingerprint in
this browser's athlete settings, not in intervals.icu; a rejection on another device is not shared. A pending write
explains why analysis is unavailable and keeps Analyse again available; checking or releasing an Accept refreshes setup
and analysis.
Desktop keeps the restore behaviour above. See
[BrowserAcceptRecovery.kt](/src/wasmJsMain/kotlin/com/runningcoach/app/BrowserAcceptRecovery.kt) and
[AcceptWritePathTest.kt](/src/wasmJsTest/kotlin/com/runningcoach/testing/AcceptWritePathTest.kt). app default (no book
source)

Source: [FolderCalendar.kt](/src/commonMain/kotlin/com/runningcoach/domain/FolderCalendar.kt), [CalendarEvent.kt](/src/commonMain/kotlin/com/runningcoach/domain/CalendarEvent.kt), [CalendarSpan.kt](/src/commonMain/kotlin/com/runningcoach/domain/CalendarSpan.kt), [CalendarMath.kt](/src/commonMain/kotlin/com/runningcoach/domain/CalendarMath.kt), [DateStretch.kt](/src/commonMain/kotlin/com/runningcoach/domain/DateStretch.kt), [EventStatus.kt](/src/commonMain/kotlin/com/runningcoach/domain/EventStatus.kt)
Test: [CalendarTest.kt](/src/test/kotlin/com/runningcoach/domain/CalendarTest.kt)

### Trap: Whole seconds, never fractional minutes

The workout text parser silently misreads fractional minutes. Durations are written as whole minutes when long enough
and otherwise as whole seconds.

Source: [WorkoutEncoder.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Every step needs a target

A step without a pace target is accepted but loses its intensity on the calendar. The encoder refuses to write a step
without a pace or without an amount.

Source: [WorkoutEncoder.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Label before the amount

A step label written after the duration or distance is read as part of the amount. Labels always come first.

Source: [WorkoutEncoder.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Kilometres are written `5km`

Metric distances are written with the `km` unit attached to the number; other spellings are taken for a different
unit or ignored.

A plan is written in the athlete's display unit when it is built (QA-6), which its record stores (`distanceUnit`:
`KM`, or none for miles, as every plan written before units were stored is). In kilometres its titles state a distance
to 0.1 km, a whole kilometre without its decimal (`Easy 7.2 km`, `Long Run 16 km`, `Easy 5.8 km + 6 Strides`), its
runs are sized in tenths of a kilometre, a Daniels warm-up, cool-down and mile threshold rep is 1.6 km, and every
step writes its distance in km and its pace per km: `- easy 7.2km 5:49/km-6:28/km Pace intensity=active`. A Singles
plan's titles and timed steps are the same in either unit; only its paces are per km. intervals.icu's builder takes
`7.2km` and `5:49/km` (its builder guide); the unit it returns a `/km` target in is expected to be `secs/km` but is
not yet verified (manual check M4), so the read-back takes any `secs/` distance, `secs/km`, `secs/mi`, `secs/100m`,
`secs/400m`, `secs/500m`, `secs/100y` or `secs/m`, as seconds per mile inside; a target in units it cannot read is
never dropped silently: the pace-target check fails naming them (batch B COR-2). A Post-race plan's recovery runs are
sized in the plan's unit too (batch B COR-1). Titles are
verified, edits titled, rule reasons worded and revisions built in the plan's own unit, never the display unit of the
day, so a mile plan stays in miles for a runner who has since switched to kilometres.

A metric distance is shown in metres only below 1 km, else in kilometres (`metricDistanceText`): a rep's distance in
a title is metric when it is a round 100 m or the plan is in kilometres (`8 x 400 m @ Repetition`, `5 x 1 km @ Interval`,
`4 x 1.6 km @ Threshold`), and a mile plan's mile rep stays `3 x 1 mi @ Threshold`. A step list shows a step written in
km as metric whatever the display unit (`2 × 1 km T, 1 min jog`), and other distances in the display unit, metric in
kilometres. The description still writes `1km`.

Source: [WorkoutEncoder.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutEncoder.kt),
[TitleDeriver.kt](/src/commonMain/kotlin/com/runningcoach/domain/TitleDeriver.kt),
[DtoMapping.kt](/src/commonMain/kotlin/com/runningcoach/app/DtoMapping.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt),
[KilometrePlanTest.kt](/src/test/kotlin/com/runningcoach/domain/KilometrePlanTest.kt),
[PlanUnitRecordTest.kt](/src/test/kotlin/com/runningcoach/app/PlanUnitRecordTest.kt)

### Trap: `workout_doc.distance` is not the run's distance

The parsed document's total distance cannot be trusted for a title. Titles are derived from the parsed steps instead,
with the volume counting only the easy, non-repeat running.

Source: [TitleDeriver.kt](/src/commonMain/kotlin/com/runningcoach/domain/TitleDeriver.kt)
Test: [TitleDeriverTest.kt](/src/test/kotlin/com/runningcoach/domain/TitleDeriverTest.kt)

### Trap: Read-back steps do not say their unit

`workout_doc` gives every paced step both a distance and a duration, with nothing saying which one the description
wrote, so re-encoding read-back steps turns `3mi` into `1710s`. An edit to an existing workout rewrites its own
description, copying every untouched line byte for byte and writing a changed step in its line's unit and pace unit
(an inserted step in its neighbour's, else the description's, else the plan's); a description that cannot be edited
that way makes the suggestion advisory. A walk is written as the distance or time it covers, though running distance
counts none of it (QA-24): a walk step on a `mi` or `km` line is rewritten as that distance at its own target, in any
plan, whether or not its measure counts walks.

Source: [WorkoutTextEditor.kt](/src/commonMain/kotlin/com/runningcoach/domain/WorkoutTextEditor.kt)
Test: [WorkoutTextEditorTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutTextEditorTest.kt),
[WalkStepEditTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/WalkStepEditTest.kt)

### Trap: The `folder` filter leaks

Listing workouts for one folder has returned workouts from other folders. The client filters the response by folder
id again and sorts it by id, which is creation order.

Source: [IntervalsClient.kt](/src/commonMain/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt)

### Trap: Send a User-Agent

Requests without an identifying User-Agent may be refused. Every request names the app and its version.

Source: [IntervalsClient.kt](/src/commonMain/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt)

### Trap: Replacing a plan leaves its workouts on the calendar

Applying a plan with `PUT /athlete/{id}/training-plan` leaves the replaced plan's planned workouts on the calendar
(manual check M2). So once a confirmed replace has written and applied the new plan, the app deletes the replaced
plan's planned workouts from the later of the new plan's requested start and the athlete's first changeable day. This
keeps an earlier plan's remaining weeks on the calendar for the athlete to complete before the new plan starts; the
replace confirmation names the delete-from date and says earlier calendar workouts will be kept. In particular, a
default next-Monday start does not count or delete workouts this week. intervals.icu links each event applied from a
plan to it: the `Event` schema carries `plan_folder_id`, the plan folder it came from, and `plan_workout_id`, the
workout. An event is deleted only when its `category` is `WORKOUT`, its `plan_folder_id` is the replaced plan's id and
its date is at or after that boundary; anything else, an event without `plan_folder_id` included, is kept, except a
moved workout's event whose link a move dropped, which the plan record maps to the plan (Moving workouts, "Dropped-link
fallback") and which is deleted on the same terms, once. Races, notes, SICK, INJURED and HOLIDAY events, other plans'
workouts and anything before today are never deleted by a replace, and completed activities are not events. If the
replacement starts today and the athlete has a run dated today, today's planned workout is kept too. The replace prompt,
or an Away or Realign card, counts only eligible workouts and names the first delete day. A card's count is read as the
card is built, so before its write the calendar is read again under the athlete's write lock, and the write goes ahead
only while the workouts to delete are exactly those it counted; otherwise nothing is written and the card shows the new
count. After the apply the calendar is read again and only events the prompt or card counted that still match are
deleted, so the deletions never exceed the count shown. Each is deleted on its own with `DELETE
/athlete/{id}/events/{eventId}`, never with its `others` or `notBefore` options, which reach other events added with it,
nor with the bulk or date-range deletes. A failed delete stops the deletions, and the new plan stays applied; the result
says how many were left to remove in intervals.icu. "Today" is judged only in the athlete's own `timezone` from
`/training-plan`, or from the athlete profile when that value is null or blank, never the computer's: when it is missing
or names no known zone, the prompt or card counts nothing and says the old workouts won't be deleted, and nothing is
deleted.

Source: [PlanWriter.kt](/src/commonMain/kotlin/com/runningcoach/app/PlanWriter.kt)
Test: [PlanWriterTest.kt](/src/test/kotlin/com/runningcoach/app/PlanWriterTest.kt)

### Trap: Basic auth with a fixed user name

The API key is the password of HTTP Basic auth, and the user name is the literal `API_KEY`, not the athlete id.
Alternatively the desktop app uses a public OAuth client, PKCE S256 and a state-checked loopback redirect; it exchanges
the code without a client secret and sends the stored access token as a Bearer credential. OAuth disconnect attempts
revocation briefly and removes the token from the OS secret store even if revocation fails. OAuth has no refresh token. Coaches' athletes must opt in to
sharing with their coaches' apps. The requested scopes are ACTIVITY:READ and WELLNESS:READ for history and wellness,
CALENDAR:WRITE and LIBRARY:WRITE for plans and workouts, and SETTINGS:WRITE for threshold pace.

Source: [IntervalsClient.kt](/src/commonMain/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt),
[OAuthTest.kt](/src/test/kotlin/com/runningcoach/data/OAuthTest.kt)
