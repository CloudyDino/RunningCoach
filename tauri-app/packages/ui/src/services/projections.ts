import { addDays, daysBetween, displayDate, monthGrid, weekStart } from "../dates";
import type { Day } from "../dates";
import { estimate } from "../workoutSteps";
import type {
  AthleteState, CalendarEntry, CalendarState, DashboardState, DistanceWeek, EntryStatus, FitnessDay, FitnessState, Group, Phase,
  DashboardEntryV1, DashboardReadDTO, DashboardWorkoutStepV1, Plan, Readiness, SeasonState, Span, Step, Suggestion, SuggestionFilter,
  SuggestionsState, TimeOffState, Workout, Zone,
} from "./types";

// The stub's stand-ins for the Kotlin holders' state builders. Each names what will produce it for real.

const affects = (span: Span, day: Day) => span.start <= day && (span.ongoing || day <= span.end);
const countOf = (n: number, noun: string) => `${n} ${n === 1 ? noun : `${noun}s`}`;

// BACKEND: runningcoach-domain FormZone (intervals.icu's form zones) and the athlete's Form display setting.
const ZONES = ["High risk", "Optimal", "Grey zone", "Fresh", "Transition"];
export function fitnessState(
  points: Array<Pick<FitnessDay, "day" | "fitness" | "fatigue" | "projected">>,
  percent: boolean,
): FitnessState {
  const floors = [-30, -10, 5, percent ? 20 : 25];
  const days = points.map(p => {
    const raw = p.fitness - p.fatigue;
    const displayForm = percent && p.fitness > 0 ? raw / p.fitness * 100 : percent ? null : raw;
    return {
      day: p.day, fitness: p.fitness, fatigue: p.fatigue, projected: !!p.projected,
      formRaw: raw, formDisplay: displayForm,
      formPlot: displayForm === null ? null : percent ? Math.min(100, Math.max(-100, displayForm)) : displayForm,
      form: displayForm ?? 0,
    };
  });
  const current = days.filter(p => !p.projected).at(-1) ?? days[0];
  const zoneOf = (value: number) => ZONES[floors.filter(f => (percent ? Math.round(value) : value) >= f).length];
  return { points: days, percent, zones: ZONES, floors, current: current && { ...current, zone: zoneOf(current.form) } };
}

// BACKEND: runningcoach-domain planPhases and the Kotlin season/seasonOf.
export function planPhases(volumes: number[], raceWeek?: number, leadIn = 0): Phase[] {
  const end = raceWeek === undefined ? undefined : Math.min(raceWeek, volumes.length);
  const training = end === undefined ? [] : Array.from({ length: Math.max(0, end - leadIn) }, (_, i) => leadIn + i);
  if (!training.length) return volumes.map((_, i) => raceWeek !== undefined && i >= raceWeek ? "Taper" : "Base");
  const top = Math.max(...training.map(i => volumes[i]));
  const peak = training.filter(i => volumes[i] === top).at(-1) ?? 0;
  const rise = training.find(i => volumes[i] > volumes[training[0]]) ?? peak;
  return volumes.map((_, i) => i > peak ? "Taper" : i === peak ? "Peak" : i >= rise ? "Build" : "Base");
}

const weekIndex = (start: Day, date: Day) => Math.floor(daysBetween(start, date) / 7);

// BACKEND: DashboardHolder's Season, from the applied plan.
export function season(plan: Plan, on: Day): SeasonState | undefined {
  if (!plan.weeks.length) return undefined;
  const start = plan.weeks[0].start;
  const raceWorkout = plan.weeks.flatMap(w => w.workouts).find(w => w.kind === "Race");
  const raceDate = plan.request.type === "Race" ? raceWorkout?.day ?? plan.request.race : raceWorkout?.day;
  const volumes = plan.weeks.map(w => w.miles);
  const raceWeek = raceDate === undefined ? undefined : weekIndex(start, raceDate);
  const inPlan = raceWeek !== undefined && raceWeek >= 0 && raceWeek < volumes.length ? raceWeek : undefined;
  const phases = planPhases(volumes, inPlan);
  const todayIndex = weekIndex(start, on);
  const current = todayIndex >= 0 && todayIndex < volumes.length ? todayIndex : undefined;
  const ahead = raceDate && raceDate >= on ? raceDate : undefined;
  const weeks = phases.map((phase, i) => ({ phase, race: i === inPlan, down: plan.weeks[i].down }));
  const weeksLeft = Math.max(0, volumes.length - Math.max(0, todayIndex));
  const spans = weeks.reduce<SeasonState["spans"]>((acc, week, i) => {
    const text = week.race ? "Race" : week.phase;
    const last = acc.at(-1);
    if (last && last.text === text) last.last = i;
    else acc.push({ text, first: i, last: i });
    return acc;
  }, []);
  const position = current === undefined
    ? weeksLeft > 0 ? `Starts ${displayDate(start).split(" ").slice(0, 3).join(" ")}` : "Plan finished"
    : `Week ${current + 1} of ${volumes.length} · ${weeks[current].race ? "race week" : weeks[current].phase.toLowerCase()}`;
  return {
    planName: plan.name, start, weeks, current, weeksLeft, spans, position,
    marker: current === undefined ? undefined : `you · wk ${current + 1}`,
    headerDetail: current === undefined ? plan.name : `${plan.name}, week ${current + 1} of ${volumes.length}`,
    race: ahead ? { date: ahead, distance: plan.request.type === "Race" ? plan.request.raceDistance : undefined,
      goal: plan.request.goal || undefined } : undefined,
    daysToGo: ahead ? daysBetween(on, ahead) : undefined,
  };
}

const SUMMARY_GROUPS: Group[] = ["Calendar workouts", "Volume", "Long run", "Quality"];
const openSuggestions = (suggestions: Suggestion[]) => suggestions.filter(s => s.status === "Open" && s.action !== "realign");
// BACKEND: SuggestionsSummary (Kotlin suggestionSummary): a row per actionable kind, then the advisory ones.
export function suggestionSummary(suggestions: Suggestion[], limit = 3) {
  const open = openSuggestions(suggestions);
  const rows = SUMMARY_GROUPS.flatMap(group => {
    const items = open.filter(s => s.group === group);
    if (!items.length) return [];
    if (items.length === 1) return [{ title: items[0].title, detail: items[0].reason }];
    const kind = group === "Calendar workouts" ? "calendar workout" : group.toLowerCase();
    return [{ title: countOf(items.length, `${kind} change`), detail: items[0].title }];
  });
  const information = open.filter(s => s.group === "For information");
  if (information.length) rows.push({ title: "For information", detail: `${countOf(information.length, "suggestion")} RunningCoach won't write` });
  return rows.slice(0, limit);
}
const actionable = (suggestions: Suggestion[]) => openSuggestions(suggestions).filter(s => s.group !== "For information").length;

/** The share of a workout's planned distance at threshold and faster, as the Kotlin weekly chart splits runs. */
function hardShare(workout: Workout) {
  if (!workout.steps?.length) return workout.kind === "Threshold" || workout.kind === "Intervals" ? 1 : 0;
  const { miles, hard } = estimate(workout.steps);
  return miles ? hard / miles : 0;
}

export interface DashboardInputs {
  athlete: AthleteState; today: Day; percent: boolean;
  fitness: Array<Pick<FitnessDay, "day" | "fitness" | "fatigue" | "projected">>; readiness?: Omit<Readiness, "title">;
}
// BACKEND: DashboardHolder over runningcoach-data activity, wellness and calendar reads.
export function dashboardState({ athlete, today, percent, fitness, readiness }: DashboardInputs): DashboardState {
  const { runs, workouts, plans, appliedPlanId, suggestions } = athlete;
  const plan = plans.find(p => p.id === appliedPlanId);
  const byId = new Map(workouts.map(w => [w.id, w]));
  const monday = weekStart(today);
  const history: DistanceWeek[] = runs.length ? Array.from({ length: 13 }, (_, i) => {
    const start = addDays(monday, (i - 12) * 7);
    const end = addDays(start, 7);
    const week = { start, easy: 0, quality: 0, unplanned: 0, splitKnown: true };
    for (const run of runs) {
      if (run.day < start || run.day >= end) continue;
      const workout = run.workoutId ? byId.get(run.workoutId) : undefined;
      if (!workout) { week.unplanned += run.miles; continue; }
      const hard = run.miles * hardShare(workout);
      week.quality += hard;
      week.easy += run.miles - hard;
    }

    return week;
  }) : [];
  const totals = history.map(w => w.easy + w.quality + w.unplanned);
  const index = plan ? plan.weeks.findIndex(w => w.start === monday) : -1;
  const planned = plan && index >= 0 ? plan.weeks[index] : undefined;
  const doneIds = new Set(runs.map(r => r.workoutId).filter(Boolean));
  const upcoming = workouts.filter(w => w.day >= today && w.day < addDays(today, 7)).sort((a, b) => a.day.localeCompare(b.day));
  const todays = upcoming.find(w => w.day === today);
  const verdict = readiness?.verdict;
  const title = verdict === "Easier" ? "Take it easier today" : verdict === "Unknown" ? "Not enough wellness data"
    : !todays ? "Ready to train" : todays.kind === "Threshold" ? "Ready for today's threshold session"
      : todays.kind === "Intervals" ? "Ready for today's interval session" : "Ready for today's run";
  return {
    season: plan ? season(plan, today) : undefined,
    week: {
      start: monday, miles: totals.at(-1) ?? 0, lastWeek: totals.at(-2) ?? 0,
      average: totals.slice(0, -1).reduce((sum, miles) => sum + miles, 0) / Math.max(1, totals.length - 1),
      runs: runs.filter(r => r.day >= monday && r.day <= today).length,
      recentRuns: runs.filter(r => r.day >= addDays(monday, -84)).length,
      planned: planned && {
        runs: planned.workouts.length, miles: planned.miles,
        done: planned.workouts.filter(w => doneIds.has(w.id)).length,
        toGo: planned.workouts.filter(w => !doneIds.has(w.id)).reduce((sum, w) => sum + w.miles, 0),
      },
    },
    history,
    ahead: plan && index >= 0 ? plan.weeks.slice(index + 1, index + 5).map(w => ({ start: w.start, miles: w.miles })) : [],
    today: upcoming.filter(w => w.day === today),
    next: upcoming.find(w => w.day > today),
    upcoming: Array.from({ length: 7 }, (_, i) => {
      const day = addDays(today, i);
      return { day, workouts: upcoming.filter(w => w.day === day) };
    }),
    planApplied: !!plan, calendarWorkouts: workouts.length,
    readiness: runs.length && readiness ? { ...readiness, title } : null,
    fitness: fitnessState(runs.length ? fitness.filter(p => p.day >= addDays(today, -42)) : [], percent),
    read: { state: "ready", loading: false, error: null, loadedAt: null },
    analysis: {
      state: "ready", loading: false, error: null,
      rows: suggestionSummary(suggestions), count: actionable(suggestions), writableCount: actionable(suggestions),
    },
    suggestions: { rows: suggestionSummary(suggestions), count: actionable(suggestions), writableCount: actionable(suggestions) },
    runs: runs.slice(0, 10),
    // BACKEND: runningcoach-domain Daniels pace table from the athlete's fitness anchor.
    paces: runs.length ? { vdot: 47.2, rows: [
      { label: "Easy (E)", zone: "Easy", pace: [530, 580] }, { label: "Marathon (M)", zone: "Marathon", pace: [439, 468] },
      { label: "Threshold (T)", zone: "Threshold", pace: [425, 435] }, { label: "Interval (I)", zone: "Interval", pace: [388, 394] },
      { label: "Repetition (R)", zone: "Repetition", pace: [363, 369] },
    ] } : null,
  };
}

const METRES_PER_MILE = 1609.344;

function readKind(entry: DashboardEntryV1): Workout["kind"] {
  if (entry.race || entry.kind === "RACE") return "Race";
  if (entry.kind === "LONG") return "Long";
  switch (entry.zone?.toUpperCase()) {
    case "T": case "SUB_T": case "SUBT": case "SUB-T": return "Threshold";
    case "I": case "R": return "Intervals";
    default: return "Easy";
  }
}

function readWorkoutStep(step: DashboardWorkoutStepV1): Step {
  const zone = readZone(step.zone);
  return {
    label: step.label || zone,
    zone,
    ...(step.durationSec == null ? {} : { seconds: step.durationSec }),
    ...(step.distanceM == null ? {} : step.distanceUnit === "km"
      ? { km: step.distanceM / 1000 }
      : { miles: step.distanceM / METRES_PER_MILE }),
    ...(step.paceSecPerMi ? { pace: step.paceSecPerMi } : {}),
    ...(step.reps == null ? {} : { reps: step.reps }),
    ...(step.steps == null ? {} : { steps: step.steps.map(readWorkoutStep) }),
  };
}

function readZone(zone: string): Zone {
  switch (zone.toUpperCase()) {
    case "M": return "Marathon";
    case "SUB_T": case "SUBT": case "SUB-T": return "Sub-threshold";
    case "T": return "Threshold";
    case "I": return "Interval";
    case "R": return "Repetition";
    default: return "Easy";
  }
}

function readWorkout(entry: DashboardEntryV1, planId?: string | null): Workout {
  return {
    id: entry.workoutId ?? entry.eventId ?? entry.activityId ?? `${entry.date}:${entry.title}`,
    day: entry.date, title: entry.title, kind: readKind(entry), miles: (entry.plannedDistanceM ?? 0) / METRES_PER_MILE,
    minutes: (entry.plannedTimeSec ?? 0) / 60, notes: "", distanceMissing: entry.plannedDistanceM == null,
    ...(entry.steps.length ? { steps: entry.steps.map(readWorkoutStep) } : {}),
    ...(planId ? { planId } : {}),
  };
}

/** Project the versioned 02 wire DTO to the screen state; no Dashboard values are invented here. */
export function dashboardReadState(dto: DashboardReadDTO): DashboardState {
  const today = dto.today;
  const plan = dto.plan;
  const weekStart = dto.weeks.at(-1)?.start as Day | undefined;
  const currentWeek = dto.weeks.at(-1);
  const previousWeek = dto.weeks.at(-2);
  const completedWeeks = dto.weeks.slice(0, -1);
  const todayWorkouts = plan?.today.map(entry => readWorkout(entry, plan.planId)) ?? [];
  const upcoming = Array.from({ length: 7 }, (_, offset) => {
    const day = addDays(today ?? weekStart ?? "1970-01-01" as Day, offset);
    return { day, workouts: plan?.upcoming.filter(entry => entry.date === day)
      .map(entry => readWorkout(entry, plan.planId)) ?? [] };
  });
  const planned = plan?.planId == null ? undefined : plan.thisWeek
    .filter(entry => entry.fromAppliedPlan && entry.workoutId != null && entry.status.toUpperCase() !== "NOTE")
    .reduce((state, entry) => {
    const status = entry.status.toUpperCase();
    state.runs += status !== "NOTE" ? 1 : 0;
    state.done += status === "COMPLETED" ? 1 : 0;
    state.miles += (entry.plannedDistanceM ?? 0) / METRES_PER_MILE;
    if (status === "PLANNED" && today && entry.date >= today) state.toGo += (entry.plannedDistanceM ?? 0) / METRES_PER_MILE;
    return state;
  }, { runs: 0, done: 0, miles: 0, toGo: 0 });
  const seasonDto = plan?.season;
  const seasonState: SeasonState | null = seasonDto ? {
    planName: seasonDto.season.planName, start: seasonDto.season.start, weeksLeft: seasonDto.season.weeksLeft,
    weeks: seasonDto.season.weeks.map(week => ({ phase: week.phase, race: week.race, down: week.down })),
    current: seasonDto.season.current ?? undefined, marker: seasonDto.marker ?? undefined,
    spans: seasonDto.spans, position: seasonDto.position,
    headerDetail: `${seasonDto.season.planName}${seasonDto.season.weekNumber == null ? "" : `, week ${seasonDto.season.weekNumber} of ${seasonDto.season.fullWeeks}`}`,
    race: seasonDto.season.race ? {
      date: seasonDto.season.race.date, distanceM: seasonDto.season.race.distanceM,
      goalSeconds: seasonDto.season.race.goalSec,
    } : null,
    daysToGo: seasonDto.season.daysToGo,
  } : null;
  const fitness = dto.fitness ? (() => {
    const zones = ["High risk", "Optimal", "Grey zone", "Fresh", "Transition"];
    const floors = [-30, -10, 5, dto.fitness!.formAsPercent ? 20 : 25];
    const points = dto.fitness!.days.map(point => ({
      day: point.date, fitness: point.fitness, fatigue: point.fatigue, projected: point.projected,
      form: point.formDisplay ?? 0, formRaw: point.formRaw, formDisplay: point.formDisplay, formPlot: point.formPlot,
    }));
    const current = points.find(point => point.day === dto.fitness!.current);
    const zone = dto.fitness!.days.find(point => point.date === dto.fitness!.current)?.zone;
    const zoneNames = { HIGH_RISK: "High risk", OPTIMAL: "Optimal", GREY: "Grey zone", FRESH: "Fresh", TRANSITION: "Transition" } as const;
    return {
      points, percent: dto.fitness!.formAsPercent, zones, floors,
      ...(current ? { current: { ...current, zone: zone ? zoneNames[zone] : "Unknown" } } : {}),
    };
  })() : null;
  const analysis = dto.analysis ?? {
    state: "idle" as const, loading: false, error: null, rows: [], count: 0, writableCount: 0,
  };
  return {
    season: seasonState,
    week: {
      start: weekStart ?? today ?? "1970-01-01" as Day,
      miles: (currentWeek?.distanceM ?? 0) / METRES_PER_MILE,
      runs: currentWeek?.runCount ?? 0,
      lastWeek: (previousWeek?.distanceM ?? 0) / METRES_PER_MILE,
      average: completedWeeks.reduce((sum, week) => sum + week.distanceM, 0) / Math.max(1, completedWeeks.length) / METRES_PER_MILE,
      recentRuns: dto.weeks.reduce((sum, week) => sum + week.runCount, 0), ...(planned ? { planned } : {}),
    },
    history: dto.weeks.map(week => {
      const splitKnown = week.easyDistanceM != null && week.hardDistanceM != null
        && week.unplannedDistanceM != null;
      return {
        start: week.start as Day,
        easy: (week.easyDistanceM ?? 0) / METRES_PER_MILE,
        quality: (week.hardDistanceM ?? 0) / METRES_PER_MILE,
        unplanned: (week.unplannedDistanceM ?? week.distanceM) / METRES_PER_MILE,
        splitKnown,
      };
    }),
    ahead: plan?.plannedWeeks.map(week => ({ start: week.start, miles: week.distanceM / METRES_PER_MILE })) ?? [],
    today: todayWorkouts, next: plan?.upcoming.filter(entry => today && entry.date > today)
      .map(entry => readWorkout(entry, plan.planId))[0],
    upcoming, planApplied: plan?.planId != null, calendarWorkouts: plan?.upcoming.length ?? 0,
    readiness: dto.readiness ? {
      verdict: dto.readiness.verdict, title: dto.readiness.title, detail: dto.readiness.detail,
      rows: dto.readiness.rows.map(row => ({
        label: row.title, value: row.value, start: row.bandStart, end: row.bandEnd,
        ...(row.marker === null ? {} : { marker: row.marker }), worse: row.worse, trend: row.trend,
        format: row.title === "Sleep" ? "sleep" as const : row.title === "HRV" ? "hrv" as const : "restingHr" as const,
      })),
    } : null,
    fitness, read: {
      state: dto.error ? "error" : dto.loading ? "loading" : "ready",
      loading: dto.loading, error: dto.error,
      loadedAt: dto.loadedAt ? Date.parse(dto.loadedAt) : null,
    },
    analysis,
    suggestions: { rows: analysis.rows, count: analysis.count, writableCount: analysis.writableCount },
    runs: dto.recent.map(run => ({
      id: run.id, day: run.date, title: run.name, miles: (run.distanceM ?? 0) / METRES_PER_MILE,
      minutes: (run.movingTimeSec ?? run.elapsedTimeSec ?? 0) / 60, hard: false,
      distanceMissing: run.distanceM == null,
      ...(run.movingPaceSecPerMi == null ? {} : { pace: run.movingPaceSecPerMi }),
      ...(run.averageHeartrate == null ? {} : { heartRate: run.averageHeartrate }),
      elapsedSeconds: run.elapsedTimeSec, movingSeconds: run.movingTimeSec,
    })),
    paces: plan?.paceCard.rows.length ? {
      vdot: plan.paceCard.vdot, rows: plan.paceCard.rows.map(row => ({
        label: row.label, zone: readZone(row.zone),
        pace: [row.fastSecPerMi, row.slowSecPerMi],
      })),
      estimated: plan.pacesEstimated, projected: plan.pacesProjected,
      startDate: plan.pacesStartDate, beforeStart: plan.pacesBeforeStart,
    } : null,
    planUnavailable: dto.planUnavailable, noPlanApplied: dto.noPlanApplied, localRecordMissing: dto.localRecordMissing,
    ceiling: dto.ceilingM == null ? null : dto.ceilingM / METRES_PER_MILE,
    loadedAt: dto.loadedAt ? Date.parse(dto.loadedAt) : null,
  };
}

/** The workouts a calendar folder shows: the applied plan's and loose ones, or an archived folder's as planned. */
export function folderWorkouts(athlete: AthleteState, folder: string) {
  const planId = folder || athlete.appliedPlanId || "none";
  const plan = athlete.plans.find(p => p.id === planId);
  const archived = !!plan && plan.id !== athlete.appliedPlanId;
  const workouts = archived && plan
    ? plan.weeks.flatMap(w => w.workouts.map(item => ({ ...item, planId: plan.id })))
    : athlete.workouts.filter(w => !w.planId || w.planId === planId);
  return { planId, archived, workouts };
}

/** A week's planned distance, with [without] left out or [moving] applied, as Kotlin's MoveWeekVolume reads it. */
export function weekMiles(workouts: Workout[], monday: Day, without?: string, moving?: { id: string; target: Day; swap?: Workout; from: Day }) {
  return workouts.reduce((n, w) => {
    if (w.id === without) return n;
    const day = !moving ? w.day : w.id === moving.id ? moving.target : w.id === moving.swap?.id ? moving.from : w.day;
    return weekStart(day) === monday ? n + w.miles : n;
  }, 0);
}

/** Fixture-only legacy projection. Production Calendar reads use the wired 04 bridge state. */
export function calendarState(athlete: AthleteState, today: Day, month: Day, folder: string, selected: string | null): CalendarState {
  const { planId, archived, workouts } = folderWorkouts(athlete, folder);
  const runsByWorkout = new Map(athlete.runs.flatMap(run => run.workoutId ? [[run.workoutId, run]] as const : []));
  const restricted = (day: Day) => athlete.spans.some(s => affects(s, day) && (s.kind === "Illness" || s.kind === "Injury") && s.availability !== "Normal");
  const lastOf = (owner: string) => workouts.filter(w => w.planId === owner).reduce((last, w) => w.day > last ? w.day : last, today);
  const entries: CalendarEntry[] = [
    ...workouts.map(w => {
      const run = archived ? undefined : runsByWorkout.get(w.id);
      const status: EntryStatus = archived ? "Not applied" : run ? "Done" : w.day < today ? "Missed" : "Planned";
      const owner = w.planId ? athlete.plans.find(p => p.id === w.planId) : undefined;
      return { key: w.id, day: w.day, title: w.title, kind: w.kind, workout: w, run, status,
        movable: (status === "Planned" || status === "Not applied") && w.day >= today, methodUnknown: !!owner?.unknownMethod,
        restricted: restricted(w.day), moveRange: { first: today, last: w.planId ? lastOf(w.planId) : addDays(today, 366) } };
    }),
    ...athlete.runs.filter(r => !r.workoutId).map(r => ({ key: r.id, day: r.day, title: r.title, kind: "Easy" as const, run: r,
      status: "Not in the plan" as const, movable: false, methodUnknown: false, restricted: false })),
  ];
  const days = monthGrid(month).map(day => ({
    day, outside: !day.startsWith(month.slice(0, 7)), entries: entries.filter(e => e.day === day),
    spans: athlete.spans.filter(s => affects(s, day)),
  }));
  const weeks = Array.from({ length: days.length / 7 }, (_, index) => {
    const week = days.slice(index * 7, index * 7 + 7);
    const items = week.flatMap(d => d.entries);
    const planned = items.filter(e => e.workout);
    return {
      start: week[0].day, days: week, planned: planned.reduce((sum, e) => sum + (e.workout?.miles ?? 0), 0),
      done: items.reduce((sum, e) => sum + (e.run?.miles ?? 0), 0), count: planned.length,
      doneCount: planned.filter(e => e.status === "Done").length, missed: planned.filter(e => e.status === "Missed").length,
    };
  });
  return { month, folderId: planId, archived, weeks, selected: selected ? entries.find(e => e.key === selected) : undefined };
}

const GROUPS: Group[] = ["Volume", "Long run", "Quality", "Calendar workouts", "For information"];
// BACKEND: SuggestionsHolder's SuggestionsState over AnalysisService results.
export function suggestionsState(athlete: AthleteState, today: Day, filter: SuggestionFilter, planId: string, analysedAt?: number): SuggestionsState {
  const applied = athlete.plans.find(p => p.id === athlete.appliedPlanId);
  const plan = athlete.plans.find(p => p.id === planId) ?? applied;
  const open = openSuggestions(athlete.suggestions).filter(s => plan?.id === applied?.id || s.group === "Calendar workouts");
  const away = athlete.spans.filter(s => s.kind === "Away" && s.end >= today && !s.resolved).map(span => ({
    span, workouts: applied ? athlete.workouts.filter(w => w.planId === applied.id && affects(span, w.day)) : [],
  }));
  const count = open.filter(s => s.group !== "For information").length;
  return {
    filter, planId: plan?.id, analysedAt,
    groups: GROUPS.map(group => ({ group, items: open.filter(s => s.group === group) })).filter(g => g.items.length),
    actionable: count, toReview: count + away.length,
    history: athlete.suggestions.filter(s => s.status !== "Open"), away,
    injury: athlete.spans.find(s => s.ongoing && !s.resolved),
    realign: applied && plan?.id === applied.id ? athlete.suggestions.find(s => s.action === "realign" && s.status === "Open") : undefined,
  };
}

// BACKEND: TimeOffHolder and AwayPeriodsHolder.
export function timeOffState(_spans: Span[], today: Day): TimeOffState {
  return {
    today,
    current: [],
    recent: [],
    older: [],
    showOlder: false,
  };
}
