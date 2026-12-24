import { addDays, daysBetween, displayDate, parseDay, weekStart } from "../dates";
import type { Day } from "../dates";
import { distanceIn, inMiles } from "../format";
import { makePreview, planDefaults } from "./fixtures";
import type { AthleteState, GeneratorPreview, GeneratorState, PlanDraft, PlanField, PlanRequest, RaceResult, Span, Units } from "./types";

// The stub's stand-in for SharedGeneratorHolder: its defaults, validation, fitness anchor and preview.

/** BACKEND: SharedGeneratorHolder LOOKBACK_WEEKS, the history the generator reads. */
export const HISTORY_WEEKS = 26;
const TIME = /^(?:\d+:)?[0-5]?\d:[0-5]\d$/;
export const GOAL_MESSAGE = "Enter a time as h:mm:ss or m:ss.";
export const goalValid = (goal: string) => !goal.trim() || TIME.test(goal.trim());

// BACKEND: GeneratorDefaults: starting volume from the last four full weeks, ceiling from settings, next Monday.
export function draftDefaults(athlete: AthleteState, today: Day, units: Units, ceiling: number): PlanDraft {
  const monday = weekStart(today);
  const recent = athlete.runs.filter(r => r.day >= addDays(monday, -28) && r.day < monday).reduce((sum, r) => sum + r.miles, 0) / 4;
  const round = (miles: number) => Number(distanceIn(miles, units).toFixed(1));
  return {
    ...planDefaults, weeks: String(planDefaults.weeks), start: addDays(monday, 7), race: "", raceDistance: "Marathon",
    postRaceDate: "", downEvery: 0, runs: 4, days: [1, 2, 3, 5, 6],
    startVolume: String(round(recent || planDefaults.startVolume)), peakVolume: String(round(ceiling)),
    hardEfforts: [],
  };
}

/** Each typed volume in [from] units read again in [to] units, as a settings change keeps the form's meaning. */
export function convertDraft(draft: PlanDraft, from: Units, to: Units): PlanDraft {
  const convert = (value: string) => distanceIn(inMiles(Number(value), from), to).toFixed(1);
  return { ...draft, startVolume: convert(draft.startVolume), peakVolume: convert(draft.peakVolume) };
}

// BACKEND: GeneratorRequest and FormErrors in the Kotlin app layer.
export function validateDraft(draft: PlanDraft, units: Units, hasRuns: boolean, today: Day) {
  const start = parseDay(draft.start);
  const race = parseDay(draft.race);
  const postRaceDate = parseDay(draft.postRaceDate);
  const racePlan = draft.type === "Race";
  const recovery = draft.type === "Post-race recovery";
  const weeks = racePlan && start && race ? Math.ceil((daysBetween(weekStart(start), race) + 1) / 7)
    : recovery ? draft.raceDistance === "Marathon" ? 4 : 2 : Number(draft.weeks);
  const errors: Partial<Record<PlanField, string>> = {};
  if (!start) errors.start = "Choose a start date.";
  else if (start < today) errors.start = `The start date ${displayDate(start)} is before today (${displayDate(today)}).`;
  if (racePlan && !race) errors.race = "Add a race date to create the plan.";
  else if (racePlan && start && race && (race <= start || weeks > 52)) {
    errors.race = race <= start ? "The race date must be after the start date."
      : `The race date ${displayDate(race)} makes a ${weeks}-week plan; the maximum is 52 weeks.`;
  }
  if (recovery && (!postRaceDate || postRaceDate > today)) errors.race = "Choose the date of the race you ran.";
  if (!racePlan && (!Number.isInteger(weeks) || weeks < 1 || weeks > 52)) errors.weeks = "Enter between 1 and 52 weeks.";
  if (draft.runs < 3 || draft.runs > 7 || draft.days.length < draft.runs) errors.runs = `Choose at least ${draft.runs} available days.`;
  if (!recovery && !draft.days.includes(draft.longDay)) errors.longDay = "Choose an available day for the long run.";
  if (racePlan && !goalValid(draft.goal)) errors.goal = GOAL_MESSAGE;
  const startVolume = Number(draft.startVolume);
  const peakVolume = Number(draft.peakVolume);
  if (!(startVolume > 0) || (!recovery && !(peakVolume >= startVolume))) {
    errors.volume = "The weekly volume must be positive, and the ceiling must be at least the starting volume.";
  }
  if (!recovery && !hasRuns && !draft.raceResult) errors.anchor = "Add a race result or a hard effort to set the fitness anchor.";
  const { downEvery, ...inputs } = draft;
  const request: PlanRequest | undefined = !start || Object.keys(errors).length ? undefined : {
    ...inputs, start, race: race ?? start, postRaceDate: postRaceDate ?? undefined, weeks,
    goal: racePlan ? draft.goal.trim() : "", days: [...draft.days], hardEfforts: [...draft.hardEfforts],
    raceResult: draft.raceResult ? { ...draft.raceResult } : undefined,
    startVolume: inMiles(startVolume, units), peakVolume: inMiles(peakVolume || startVolume, units),
    downWeeks: downEvery && (racePlan || draft.type === "Base building")
      ? Array.from({ length: Math.floor(weeks / downEvery) }, (_, i) => (i + 1) * downEvery) : [],
  };
  return { request, errors };
}

// BACKEND: runningcoach-domain race-result validation in the generator's anchor.
export function checkRaceResult(result: RaceResult, today: Day) {
  if (!parseDay(result.day) || result.day > today || !result.time.trim() || !TIME.test(result.time.trim())) {
    throw new Error("Choose a date and enter a finish time as h:mm:ss or m:ss.");
  }
  return { ...result, time: result.time.trim() };
}

// BACKEND: runningcoach-domain VDOT from the fitness anchor (synthetic figures here).
export function anchorOf(draft: PlanDraft, athlete: AthleteState): GeneratorState["anchor"] {
  if (draft.raceResult) return { source: "race", vdot: 41.1 };
  if (draft.hardEfforts.length) return { source: "effort", vdot: 41.1 };
  const paces = athlete.runs.filter(r => !r.hard && r.pace).map(r => r.pace!).sort((a, b) => a - b);
  if (paces.length) return { source: "easy", vdot: 42.1, typicalEasyPace: paces[Math.floor(paces.length / 2)] };
  return { source: "none" };
}

// BACKEND: runningcoach-domain generator, verifier and load estimate behind GeneratorState's preview.
export function generate(request: PlanRequest, spans: Span[], vdot: number): GeneratorPreview {
  const preview = makePreview(request, spans);
  const intensity = { Easy: .9, Long: 1, Threshold: 1.5, Intervals: 1.6, Race: 1.8, Strength: .5 } as const;
  return {
    ...preview, vdot,
    notices: request.type === "Race" && request.raceDistance === "Marathon" && request.startVolume < 30
      ? ["Not yet in a good spot to finish a marathon"] : [],
    checks: { passed: 12, total: 12 },
    loads: Object.fromEntries(preview.weeks.flatMap(w => w.workouts).map(w => [w.id, Math.round(w.minutes * intensity[w.kind])])),
  };
}
