# Domain notes

How the coach reasons about plans, paces and the intervals.icu API, in this project's own words. Each entry links
the code that implements it and the test that pins it. Sources are cited by book and chapter only.

## Plan rules (§6)

The rules engine only reads; every rule proposes edits that the athlete accepts or rejects one by one. An active
injury report silences every rule except rule 8.

Decision: plans are read by their step labels, not their paces. A step's zone comes from its label (`easy`, `long`,
`warm up`, `cool down`, `jog`, `walk`, `walk back`, `T`, `I`, `R`, `sub-T`), from rest intensity, or from a `stride`/`hill`
label; its pace is never matched to the nearest band of a guessed anchor. A plan is fully labelled when every paced
step is a rest or carries one of these labels (or `race` or an injury-cut marker), as the app's generator and rules
always write them. Only a fully labelled plan gets writable suggestions. Any other plan (built by a script, imported or
hand-edited) is external: every suggestion on it is advisory, with a note that the app did not build it. A fully
labelled plan whose paces were changed by hand still reads by its labels, and edits use the plan's own labelled
paces. No anchor is stored for a plan, and the athlete never picks one. The current fitness anchor only drives
advice about the athlete (the threshold pace setting). Verification after an Accept checks labels, structure and
units, not anchor bands. This replaces per-plan anchor storage, which could trust an anchor that the plan's paces
disagreed with. See [WorkoutClassifier.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutClassifier.kt) and
[WorkoutClassifierTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutClassifierTest.kt).

### §6 rule 0: Return after a layoff

After a stretch of run-free days, the same number of days that follow it are a return window. In its first half each
run is capped at about half of the athlete's usual per-run volume before the break, and in the second half at about
three quarters. Paces stay where they were: a short break costs little fitness, so the goal moves instead of the
paces. Without a complete week before the break there is no baseline, and only advice is given (Daniels' Running
Formula, ch. 9).

Decision: a past day is missed when it has no run or a SICK or INJURED span of the intervals.icu calendar covers it,
whether or not runs were recorded on it. The layoff is the latest stretch of six or more consecutive missed days, so a
span counts together with the run gap it lies in or touches, and separate stretches never add up. With no runs from 20
to 30 Nov and SICK 24–27 Nov that is 11 days; with a run every day it is 4, too few to trigger the rule. HOLIDAY spans
add no days.

Decision: a plan's race goal is an optional time kept in the app's plan record only; the intervals.icu race event is
never changed. With a goal set, the rule's goal card moves it 1% per full week missed, rounded half-up to the whole
second (52:00 after a 10-day layoff becomes 52:31), and Accept stores the new goal without any request to
intervals.icu; pace bands never move. The move is always taken from the goal as it stood before that layoff: the plan
record keeps that goal with the first and last day of the layoff it was moved for, and any layoff sharing a day with
those moves from it again. So accepting again, a layoff that runs on, or one whose first day shifts (a SICK span added
later, a run arriving late) never moves the goal twice for the same days. Past four weeks the card asks for a new race
instead. With no goal set there is no goal card: the rule's other cards say nothing of a goal, and a goal can be set
or changed at any time from the plan view on the Suggestions page. A goal is at most 24 hours.

Source: [LayoffRule.kt](/src/main/kotlin/com/runningcoach/domain/rules/LayoffRule.kt)
Test: [LayoffRuleTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/LayoffRuleTest.kt)

### §6 rule 1: Weekly volume ceiling and progression

Each week from today is held to the effective ceiling and to the volume the progression rule below allows it, races
left out of the latter; a race longer than the athlete's current week is left out of the ceiling too (see Low-volume
race week). The effective ceiling is the athlete's stored ceiling, else, for the applied plan, the peak its record
stores, else that plan's highest week (an external plan, or a record from before peaks were stored); never the
athlete's past maximum, and a plan that is not applied sets none. The allowed volume depends on the plan:

- A plan the app generated stores the progression basis it was built from: current volume, established volume,
  whether a recent injury turned regain off, the longest recent run and whether the user typed the current volume.
  Rule 1 rebuilds the generator's levels from that basis, holds included, from full week 1, so the app's own
  step-ups are never flagged, and later changes in the athlete's history (an established block ageing out of the
  read, an edited current volume) cannot flag them either.
- An external plan, or a generated one whose record predates stored bases, is judged by the basis computed at
  analysis time, walked from the first week ending today or later. The athlete starts at current volume, held long
  enough to rise once; a week may rise past its level only after the level's hold, and by at most one level, so a plan
  rising a step every week is flagged from its second rise. A week over its allowance counts as cut to it, a rise
  starts a new level, and a lower week counts toward the hold. Without a current volume the first week sets the level.
  A partial lead-in counts as if it had every weekly run. Its suggestions are advisory when the plan is not fully
  labelled, as for every rule.

A week passes its allowed volume by at most the rounding tolerance below; it is never let past the ceiling. A week
over its limit sheds the excess, down to the limit itself, from its easy runs, in proportion to their size. No easy
run drops below the method's shortest run; long runs, sessions and races are left alone. When the floors stop the cut
short, an advisory names what is left over (Daniels ch. 4; Copeland ch. 4; Daniels ch. 13). A run longer than the
per-run step allows, from the same basis, gets an advisory only; without a current volume only earlier plan weeks
bound it.

Source: [VolumeRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 2: Long-run share

A long run should stay within a fixed share of its week. A plan may break that limit in a couple of weeks as long as
they are not next to each other; any other offending week has its long run shortened to the share of the rest of
the week, or gets an advisory when easy running cannot absorb the cut. A low-volume week of too few runs is held to
an even split instead (see Low-volume long-run share).

Source: [VolumeRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Source: [WorkoutClassifier.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutClassifier.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 3: Per-session quality caps

For the distance-based method, a single session's threshold, interval and repetition work are each capped at a share
of that week's distance, and threshold work also has a time cap per session. An over-cap session loses repetitions
until it fits; when no repetition count fits, an advisory is given instead (Daniels ch. 4; Copeland ch. 4).

Source: [QualityRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 4: Phase order before the race

The training block moves from fast repetitions through intervals to threshold and race-pace work. Interval work
planned in the last few weeks before race week is re-paced to the plan's own threshold pace, so there is no VO2max
peak right before the taper (Daniels ch. 13).

Source: [QualityRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 5: Peak then taper

Volume should peak about three weeks before race week and fall every week after that, while intensity stays. A week
that builds past the peak, or a taper week that does not drop, gives one advisory; matching the peak is fine
(Daniels ch. 13). A race longer than the athlete's current week is left out of its week (see Low-volume race week).

Source: [VolumeRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/VolumeRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 6: Quality days per week

Hard days need easy days between them. The distance-based method allows one quality day a week; the time-based
method allows two, or three for athletes running six or more days. Extra quality sessions become easy running of the
same duration; races do not count (Daniels ch. 13; Copeland ch. 3).

Source: [QualityRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/QualityRules.kt)
Test: [PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

### §6 rule 7: Hill sprints and niggles

When the morning after a recent hill-sprint workout shows a raised injury score, the coming workouts drop their hill
sprints and keep their strides: hill sprints are the first thing an injury-prone runner gives up (Hudson &
Fitzgerald, Run Faster; Copeland ch. 7).

Source: [InjuryRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/InjuryRules.kt)
Test: [InjuryRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/InjuryRulesTest.kt)

### §6 rule 8: Train around an injury

While an injury report is open, the week's quality sessions become easy running of equal duration, hill sprints go
while strides stay, and the next long run is shortened by a fixed amount. A recent raised injury score with no report
prompts the athlete to file one (Copeland ch. 7).

Decision: a SICK or INJURED span of the intervals.icu calendar that covers today counts as an open report from its
first day, and its reasons say "from your intervals.icu calendar". Once the span has ended it counts as resolved.
A span that an open in-app report starts within gives way to that report, so one injury never gives two sets of
suggestions; a resolved in-app report does not stop a span that still covers today. HOLIDAY spans never count.

Source: [InjuryRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/InjuryRules.kt)
Source: [RulesEngine.kt](/src/main/kotlin/com/runningcoach/domain/RulesEngine.kt)
Test: [InjuryRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/InjuryRulesTest.kt)

## Pace maths

### Pace: VDOT from a race

A race's distance and time give an average velocity. The oxygen cost of running at that velocity, divided by the
share of VO2max a runner can hold for that race's duration, is the race's VDOT (Daniels ch. 5).

Source: [Vdot.kt](/src/main/kotlin/com/runningcoach/domain/Vdot.kt)
Test: [VdotTest.kt](/src/test/kotlin/com/runningcoach/domain/VdotTest.kt)

### Pace: Zone paces

Each training zone runs at a fixed fraction of VO2max. Solving for the velocity whose oxygen cost equals that
fraction of the athlete's VDOT gives the zone's pace; easy and recovery are deliberately wide bands, while marathon,
threshold, interval and repetition paces get narrow bands around their centre (Daniels ch. 5).

Source: [Vdot.kt](/src/main/kotlin/com/runningcoach/domain/Vdot.kt)
Test: [VdotTest.kt](/src/test/kotlin/com/runningcoach/domain/VdotTest.kt)

### Pace: Singles sub-threshold equivalents

The time-based method has no VDOT table of its own. Its short, medium and long sub-threshold reps are paced from the
predicted race pace over a matching race distance, with the band running from that pace to slightly slower; easy and
recovery bands come from the VDOT tables (Copeland ch. 4).

Source: [TrainingMethod.kt](/src/main/kotlin/com/runningcoach/domain/TrainingMethod.kt)
Test: [TrainingMethodTest.kt](/src/test/kotlin/com/runningcoach/domain/TrainingMethodTest.kt)

### Pace: Anchor normalisation

A fitness anchor is a race, a run the athlete marked as a hard effort, or a result entered by hand; easy-run pace
never is. An effort close to a standard race distance is rescaled to that distance in proportion to its time, so a
slightly long course does not understate fitness.

Decision (user, 2026-12-02): the default anchor is the best recent effort. Among the races, marked hard efforts and
hand-entered results of the last 12 weeks it is the one with the highest VDOT; with none there, the highest of the last
26 weeks (`LOOKBACK_WEEKS`). On equal VDOT the newer effort wins. The newest effort used to be the default, which let a
newer race-flagged run below race effort (a progressive or partial 10K, say) displace a faster 5K. The plan builder's
default, the threshold card and the current-fitness advice of the analysis all use this one default
(`AnchorSelector.defaultAnchor`); the user can still pick any candidate in the plan builder. `app default (no book
source)`.

Source: [Anchor.kt](/src/main/kotlin/com/runningcoach/domain/Anchor.kt)
Test: [AnchorTest.kt](/src/test/kotlin/com/runningcoach/domain/AnchorTest.kt)

### Pace: Recovery stripping

Standing or jogging recoveries inside a recorded effort are not race time. Their distance and elapsed time come off
the activity's distance and elapsed time, like from like; taking them off moving time would remove standing twice and
inflate the VDOT.

Source: [Anchor.kt](/src/main/kotlin/com/runningcoach/domain/Anchor.kt)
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
See [QualityRules.kt](/src/main/kotlin/com/runningcoach/domain/rules/QualityRules.kt),
[ThresholdWriter.kt](/src/main/kotlin/com/runningcoach/app/ThresholdWriter.kt),
[RulesEngineTest.kt](/src/test/kotlin/com/runningcoach/domain/RulesEngineTest.kt) and
[ThresholdWriterTest.kt](/src/test/kotlin/com/runningcoach/app/ThresholdWriterTest.kt).

## Progression and volume

How far a plan may build each week, and the history figures it builds from. Every item names its book source (book
and chapter) or is marked as the app's own choice.

- **Current volume**: the mean weekly volume, in the method's unit, of the last 4 completed Monday–Sunday weeks. A
  zero week that overlaps a sick, injured or holiday event or an in-app injury report is left out; any other zero
  week counts as zero; with no run in those weeks there is no current volume. app default (no book source)
- **Established volume**: the highest level the athlete held for at least 3 consecutive completed weeks in the last
  52, taken as the largest of the 3-week minimums. app default (no book source)
- **Recent run pattern**: the plan builder's runs per week, available days and long-run day start from the last 8
  completed Monday–Sunday weeks, counting at most one run a day. A week overlapping a sick, injured or holiday event,
  or with no run, is left out; with fewer than 3 weeks left the fixed defaults (5 runs, every day, Sunday) stand. Runs
  per week is the median of those weeks' run days, rounded half-up and held to 3–7. A weekday run on in at least 25%
  of the weeks is available; the long-run day, the weekday most often holding a week's longest run by distance (the
  latest of equal ones), is too. Too few available days for the runs a week adds the most-run other weekdays. They
  only fill fields the user has not set since choosing the athlete. app default (no book source)
- **Regain tiers**: below established volume, weekly volume climbs through 1/3, 1/2, 3/4 and all of it, starting at
  the first tier above current volume and never passing it (Daniels ch. 9).
- **Regain hold**: each level below established volume is held 2 weeks before the next tier.
  app default (no book source)
- **Injury-prone regime**: regain is disabled after an injury in the last 12 weeks: when an in-app injury report or an
  injured event covers any of those days, the plan builds from current volume at the build step, and the safe-build
  warning names the recent injury. app default (no book source)
- **Build step**: from established volume, or from current volume with nothing to regain, a rise adds at most one
  per-session step per weekly run, and never more than 10 steps (Daniels ch. 13).
- **Build hold**: each build level is held 4 weeks from the week it was first reached, the longer end of the book's
  range (Daniels ch. 4; Daniels ch. 13).
- **Per-run step**: no run is longer than the larger of the athlete's longest run of the last 4 completed weeks and
  the longest run in earlier plan weeks, plus one per-session step: 1 mi for Daniels, the Singles time step below
  for Singles. app default (no book source)
- **Rounding tolerance**: the generator sizes runs in tenths of a mile (Daniels) or whole minutes (Singles) and
  floors them, so a week may land up to 2 of those units, 0.2 mi or 2 min, from the volume its level gives it. Rule 1
  lets a week pass its allowed volume by that much, and the safe-build warning treats a ceiling within it of the
  safe-ramp peak as that peak. It is a fifth of a 1 mi step and under any time plan's one-step rise, so a real step
  is never inside it. app default (no book source)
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
  too short to carry strides beside the minimum goes without them. A current volume too small for a long run and an
  easy run at the minimum gets no plan. A partial lead-in week keeps as many runs as its prorated volume holds at the
  method minimum each, so at least one whenever one run's share of full week 1 (full week 1 over the weekly runs, in
  whole 0.1 mi or minute units) reaches the minimum: Daniels 5 mi over 5 runs keeps 1 mi runs from any start weekday.
  One run sits on the long-run day, as the lead-in's long run, when that day is on or after the start, else on the
  earliest run day left. Below that share the lead-in is rest: rule 1 holds a lead-in to that share per run it keeps,
  and a minimum run would pass it (Singles 80 min over 5 runs: 16 min a run, under 20 min). The plan preview then
  shows the week as "Lead-in: rest, plan starts Monday" and its date. app default (no book source)
- **Low-volume long-run share**: a week of too few runs to keep the 35% share (two) splits its volume evenly, and
  its long run is not held to the share when another of its runs is as long (rule 2, and the generator's own check).
  app default (no book source)
- **Low-volume per-run baseline**: the per-run baseline is never under the method minimum, whatever the recent
  longest run; with no recent run, or a typed current volume, it is also at least current volume over runs per week.
  app default (no book source)
- **Low-volume race week**: race week's easy days share its budget as a training week's do: as many as keep the
  method minimum each, those nearest the race; a budget under one minimum run leaves the race alone. Trimmed further
  to keep the long-run share, it drops the run furthest from the race first, so it keeps the same days. A race longer
  than the athlete's current week is left out of its week where the ceiling (generator and rule 1) and the Daniels
  taper (generator and rule 5) are checked, so race week may be the race alone, above both; the ceiling bounds
  training volume, and race week's easy running is still held to both. A race no longer than the current week
  counts, so a runner whose race fits their week keeps a ceiling and taper that hold the race too.
  app default (no book source)
- **Singles time conversion**: the Singles per-session step is the time to run 1 mi at the fast edge of the easy band,
  rounded to the nearest whole minute and at least one minute; with no easy band a 10:00/mi pace stands in.
  app default (no book source)
- **Taper windows**: Daniels turns a long run fewer than 6 days before the race and a quality session fewer than 4 days
  before it into a shakeout, in the spirit of Pfitzinger's progressive two-week taper; Singles keeps the 6-day long-run
  window and allows quality up to 2 days out, as Copeland's sharpener does, so only a session 1 day out is cut.
  app default (no book source)
- **Race-pace band**: the race step's band is the predicted race pace ±1%. app default (no book source)
- **Elapsed-time anchor**: race and hard-effort anchors use elapsed time, stops included, less any recorded recovery
  intervals; this keeps paces on the slower, safer side and matches the time base recoveries carry.
  app default (no book source)

Source: [ProgressionRule.kt](/src/main/kotlin/com/runningcoach/domain/ProgressionRule.kt),
[Analytics.kt](/src/main/kotlin/com/runningcoach/domain/Analytics.kt),
[PlanGenerator.kt](/src/main/kotlin/com/runningcoach/domain/PlanGenerator.kt),
[TrainingMethod.kt](/src/main/kotlin/com/runningcoach/domain/TrainingMethod.kt)
Test: [ProgressionTest.kt](/src/test/kotlin/com/runningcoach/domain/ProgressionTest.kt),
[AnalyticsTest.kt](/src/test/kotlin/com/runningcoach/domain/AnalyticsTest.kt),
[PlanGeneratorPropertiesTest.kt](/src/test/kotlin/com/runningcoach/domain/PlanGeneratorPropertiesTest.kt),
[PlanRulesTest.kt](/src/test/kotlin/com/runningcoach/domain/rules/PlanRulesTest.kt)

## intervals.icu traps (§8)

### Trap: `day_of_week`'s numbering is unstated

Unverified: the athlete's `training_availability` list numbers its weekdays in `day_of_week`, which the OpenAPI
schema (`AthleteTrainingAvailability`) types as an integer without saying which day is which. The two usual
numberings, ISO 1 = Monday through 7 = Sunday and 0 = Sunday through 6 = Saturday, agree on 1 to 6 and differ only on
Sunday. The app reads 1 to 7 as ISO and 0 as Sunday too, so Sunday is right under either. Any other value, or none,
is ignored and logged once per profile read. The list itself may be missing or null; either leaves every weekday
NORMAL.

Source: [DtoMapping.kt](/src/main/kotlin/com/runningcoach/app/DtoMapping.kt)
Test: [DtoMappingTest.kt](/src/test/kotlin/com/runningcoach/app/DtoMappingTest.kt)

### Trap: `day` is an offset from the folder start

A plan workout's `day` counts from the folder's start date, so day 0 is the start date itself. A folder that does not
start on a Monday cannot be laid out in weeks and is reported instead of being guessed at.

Decision: intervals.icu places an applied plan's workouts from its `training_plan_start_date`, which the athlete may
have chosen in intervals.icu, not from the folder start. An Accept on the applied plan therefore re-applies it from
the `training_plan_start_date` it is applied at, read from `GET /training-plan`, so an edit never moves the athlete's
calendar. The app applies the plans it creates from their folder Monday, so for them the two are the same date. When
the applied start is missing or not a Monday, the Accept is refused before anything is written rather than guessing
a start. See [AcceptService.kt](/src/main/kotlin/com/runningcoach/app/AcceptService.kt) and
[AcceptServiceTest.kt](/src/test/kotlin/com/runningcoach/app/AcceptServiceTest.kt).

Source: [Calendar.kt](/src/main/kotlin/com/runningcoach/domain/Calendar.kt)
Test: [CalendarTest.kt](/src/test/kotlin/com/runningcoach/domain/CalendarTest.kt)

### Trap: Whole seconds, never fractional minutes

The workout text parser silently misreads fractional minutes. Durations are written as whole minutes when long enough
and otherwise as whole seconds.

Source: [WorkoutEncoder.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Every step needs a target

A step without a pace target is accepted but loses its intensity on the calendar. The encoder refuses to write a step
without a pace or without an amount.

Source: [WorkoutEncoder.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Label before the amount

A step label written after the duration or distance is read as part of the amount. Labels always come first.

Source: [WorkoutEncoder.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: Kilometres are written `5km`

Metric distances are written with the `km` unit attached to the number; other spellings are taken for a different
unit or ignored.

Source: [WorkoutEncoder.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutEncoder.kt)
Test: [WorkoutEncoderTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutEncoderTest.kt)

### Trap: `workout_doc.distance` is not the run's distance

The parsed document's total distance cannot be trusted for a title. Titles are derived from the parsed steps instead,
with the volume counting only the easy, non-repeat running.

Source: [TitleDeriver.kt](/src/main/kotlin/com/runningcoach/domain/TitleDeriver.kt)
Test: [TitleDeriverTest.kt](/src/test/kotlin/com/runningcoach/domain/TitleDeriverTest.kt)

### Trap: Read-back steps do not say their unit

`workout_doc` gives every paced step both a distance and a duration, with nothing saying which one the description
wrote, so re-encoding read-back steps turns `3mi` into `1710s`. An edit to an existing workout rewrites its own
description, copying every untouched line byte for byte and writing a changed step in its line's unit; a description
that cannot be edited that way makes the suggestion advisory.

Source: [WorkoutTextEditor.kt](/src/main/kotlin/com/runningcoach/domain/WorkoutTextEditor.kt)
Test: [WorkoutTextEditorTest.kt](/src/test/kotlin/com/runningcoach/domain/WorkoutTextEditorTest.kt)

### Trap: The `folder` filter leaks

Listing workouts for one folder has returned workouts from other folders. The client filters the response by folder
id again and sorts it by id, which is creation order.

Source: [IntervalsClient.kt](/src/main/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt)

### Trap: Send a User-Agent

Requests without an identifying User-Agent may be refused. Every request names the app and its version.

Source: [IntervalsClient.kt](/src/main/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt)

### Trap: Basic auth with a fixed user name

The API key is the password of HTTP Basic auth, and the user name is the literal `API_KEY`, not the athlete id.

Source: [IntervalsClient.kt](/src/main/kotlin/com/runningcoach/data/IntervalsClient.kt)
Test: [IntervalsClientTest.kt](/src/test/kotlin/com/runningcoach/data/IntervalsClientTest.kt)
