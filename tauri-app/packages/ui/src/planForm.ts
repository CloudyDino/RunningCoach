import { daysBetween, displayDate, parseDay, today, weekStart } from "./dates";
import { inMiles } from "./format";
import type { PlanRequest, Units } from "./services/types";

export type PlanDraft = Omit<PlanRequest, "start" | "race" | "postRaceDate" | "downWeeks"> & {
  start: string; race: string; postRaceDate: string; downEvery: number;
};
export const goalValid = (goal: string) => !goal.trim() || /^(?:\d+:)?[0-5]?\d:[0-5]\d$/.test(goal.trim());
export function planRequest(draft: PlanDraft, units: Units, hasRuns: boolean) {
  const start = parseDay(draft.start);
  const race = parseDay(draft.race);
  const postRaceDate = parseDay(draft.postRaceDate);
  const racePlan = draft.type === "Race";
  const recovery = draft.type === "Post-race recovery";
  const weeks = racePlan && start && race ? Math.ceil((daysBetween(weekStart(start), race) + 1) / 7)
    : recovery ? draft.raceDistance === "Marathon" ? 4 : 2 : draft.weeks;
  const errors: Partial<Record<"start" | "race" | "runs" | "longDay" | "goal" | "volume" | "anchor" | "weeks", string>> = {};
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
  if (racePlan && !goalValid(draft.goal)) errors.goal = "Enter a time as h:mm:ss or m:ss.";
  if (!(draft.startVolume > 0) || (!recovery && !(draft.peakVolume >= draft.startVolume))) {
    errors.volume = "The weekly volume must be positive, and the ceiling must be at least the starting volume.";
  }
  if (!recovery && !hasRuns && !draft.raceResult) errors.anchor = "Add a race result or a hard effort to set the fitness anchor.";
  const { downEvery, ...inputs } = draft;
  const request: PlanRequest | undefined = !start || Object.keys(errors).length ? undefined : {
    ...inputs, start, race: race ?? start, postRaceDate: postRaceDate ?? undefined, weeks,
    goal: racePlan ? draft.goal.trim() : "", days: [...draft.days], hardEfforts: [...draft.hardEfforts],
    raceResult: draft.raceResult ? { ...draft.raceResult } : undefined,
    startVolume: inMiles(draft.startVolume, units), peakVolume: inMiles(draft.peakVolume || draft.startVolume, units),
    downWeeks: downEvery && (racePlan || draft.type === "Base building")
      ? Array.from({ length: Math.floor(weeks / downEvery) }, (_, i) => (i + 1) * downEvery) : [],
  };
  return { request, errors, weeks };
}
