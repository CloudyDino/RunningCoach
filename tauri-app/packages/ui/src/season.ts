import { daysBetween, displayDate, today } from "./dates";
import type { Day } from "./dates";
import type { Plan } from "./services/types";

export type Phase = "Base" | "Build" | "Peak" | "Taper";
export interface SeasonWeek { phase: Phase; race: boolean; down: boolean; past: boolean }
export interface PhaseSpan { text: string; first: number; last: number }
export interface Season {
  planName: string; start: Day; weeks: SeasonWeek[]; current?: number; weekNumber?: number; fullWeeks: number;
  race?: { date: Day; distance?: string; goal?: string }; daysToGo?: number; weeksLeft: number;
}

/** Each week's phase read from the volume curve, as Kotlin's planPhases. */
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

/** The Dashboard's season strip for [plan], as Kotlin's season/seasonOf. */
export function season(plan: Plan, on: Day = today): Season | undefined {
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
  return {
    planName: plan.name, start,
    weeks: phases.map((phase, i) => ({ phase, race: i === inPlan, down: plan.weeks[i].down, past: i < todayIndex })),
    current, weekNumber: current === undefined ? undefined : current + 1, fullWeeks: volumes.length,
    race: ahead ? { date: ahead, distance: plan.request.type === "Race" ? plan.request.raceDistance : undefined,
      goal: plan.request.goal || undefined } : undefined,
    daysToGo: ahead ? daysBetween(on, ahead) : undefined,
    weeksLeft: Math.max(0, volumes.length - Math.max(0, todayIndex)),
  };
}

export const spanText = (week: SeasonWeek) => week.race ? "Race" : week.phase;
/** The ribbon's labels: one at the start of each run of weeks in the same phase, race week its own. */
export function spans(value: Season): PhaseSpan[] {
  return value.weeks.reduce<PhaseSpan[]>((acc, week, i) => {
    const text = spanText(week);
    const last = acc.at(-1);
    if (last && last.text === text) last.last = i;
    else acc.push({ text, first: i, last: i });
    return acc;
  }, []);
}
export const marker = (value: Season) => value.current === undefined ? undefined : `you · wk ${value.weekNumber}`;
export function position(value: Season) {
  if (value.current === undefined) return value.weeksLeft > 0 ? `Starts ${displayDate(value.start).split(" ").slice(0, 3).join(" ")}` : "Plan finished";
  const week = value.weeks[value.current];
  return `Week ${value.weekNumber} of ${value.fullWeeks} · ${week.race ? "race week" : week.phase.toLowerCase()}`;
}
export const weeksLeftText = (value: Season) => `${value.weeksLeft} ${value.weeksLeft === 1 ? "week" : "weeks"} left`;
export const countdown = (value: Season) => value.daysToGo === undefined ? undefined
  : value.daysToGo === 0 ? ["Race day"] : [`${value.daysToGo}`, value.daysToGo === 1 ? "day" : "days"];
/** "week 2 of 16", as the Dashboard's heading detail. */
export const planWeek = (value: Season) => value.weekNumber === undefined ? undefined : `week ${value.weekNumber} of ${value.fullWeeks}`;
