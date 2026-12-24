import { addDays, daysBetween, monthLabel, weekday, weekStart } from "../dates";
import type { Day } from "../dates";
import { estimate } from "../workoutSteps";
import { fitnessState } from "./projections";
import { KotlinRandom } from "./random";
import type { AthleteState, FitnessDay, Plan, PlanPreview, PlanRequest, Preferences, Run, Span, Step, Suggestion, Workout } from "./types";

/** BACKEND: AthleteClock. The synthetic world's today, the Kotlin screenshot fixture's. */
export const FIXTURE_TODAY: Day = "2026-12-09";
const today = FIXTURE_TODAY;

export const roster = [
  { id: "i100001", name: "Alex Rivera" },
  { id: "i100002", name: "Jordan Kim" },
  { id: "i100003", name: "Priya Nair" },
];
export const defaults: Preferences = { units: "Miles", theme: "Match system", form: "Follow intervals.icu", ceiling: 47 };
export const planDefaults: PlanRequest = {
  name: "", type: "Race", method: "Daniels", start: "2026-12-14", race: "2027-03-21",
  raceDistance: "Half marathon", goal: "", weeks: 12, runs: 5, days: [0, 1, 3, 5, 6], longDay: 6,
  startVolume: 25, peakVolume: 40, downWeeks: [], hardEfforts: [],
};
export const affectedBy = (span: Span, day: Workout["day"]) => span.start <= day && (span.ongoing || day <= span.end);
/** BACKEND: the athlete's intervals.icu setting that "Follow intervals.icu" reads for how Form is shown. */
export const followsPercent = [false, true, false];

export function fixtureSuggestions(workouts: Workout[], hasPlan: boolean): Suggestion[] {
  const future = workouts.filter(w => w.day >= today);
  const long = future.find(w => w.kind === "Long") ?? future[0];
  const quality = future.find(w => w.kind === "Threshold" || w.kind === "Intervals") ?? future[0];
  const laterLong = future.filter(w => w.kind === "Long")[1];
  const laterEasy = future.filter(w => w.kind === "Easy")[2];
  const suggestions: Suggestion[] = [];
  if (long) suggestions.push({ id: "move", group: hasPlan ? "Long run" : "Calendar workouts",
    title: hasPlan ? "Move the long run" : "Move the calendar workout",
    reason: "Give yourself another easy day before the next quality session.",
    workoutId: long.id, target: addDays(long.day, 1), action: "move", status: "Open" });
  if (quality) suggestions.push({ id: "easy", group: hasPlan ? "Quality" : "Calendar workouts", title: "Keep the next run easy",
    reason: "Recent load is higher than planned.", workoutId: quality.id, action: "ease", status: "Open" });
  if (laterLong) suggestions.push({ id: "long", group: "Long run", title: "Shorten the long run",
    reason: "The long run is above the suggested share of its week.", workoutId: laterLong.id, action: "shorten", status: "Open" });
  if (laterEasy) suggestions.push({ id: "volume", group: "Volume", title: "Trim the week's volume",
    reason: "Weekly volume above the ceiling and the safe build rate.", workoutId: laterEasy.id, action: "shorten", status: "Open" });
  if (hasPlan && future.length) suggestions.push({ id: "realign", group: "Volume", title: "Realign the plan from today",
    reason: "Your recent weeks ran below the plan; rebuild it from tomorrow to fit your current fitness.", action: "realign", status: "Open" });
  if (future.length) suggestions.push({ id: "info", group: "For information", title: "Check your recent hard efforts",
    reason: "Review your recent sessions before changing your training paces.", status: "Open" });
  return suggestions;
}

const EASY: [number, number] = [530, 580];
const REST: [number, number] = [900, 1200];
const easyStep = (miles: number, label = "easy"): Step => ({ label, zone: "Easy", miles, pace: EASY });
const jog: Step = { label: "jog", zone: "Rest", seconds: 180, pace: REST };
const strides: Step = { label: "strides", zone: "Strides", reps: 6, steps: [
  { label: "strides", zone: "Strides", seconds: 20 }, { label: "walk back", zone: "Rest", seconds: 60, pace: REST }] };
const warmed = (work: Step): Step[] => [easyStep(2, "warm up"), work, easyStep(1.5, "cool down")];
const tempo = warmed({ label: "T", zone: "Threshold", reps: 2, steps: [{ label: "T", zone: "Threshold", seconds: 900, pace: [425, 435] }, jog] });
const intervals = warmed({ label: "I", zone: "Interval", reps: 5, steps: [{ label: "I", zone: "Interval", km: 1, pace: [388, 394] }, jog] });
const STRIDES_TEXT = "6x\n- 20s strides\n- 60s 15:00-20:00/mi Pace walk back";
const TEMPO_TEXT = "- 2mi 8:50-9:40/mi Pace warm up\n\n2x\n- 15m 7:05-7:15/mi Pace T\n- 3m 15:00-20:00/mi Pace jog\n\n- 1.5mi 8:50-9:40/mi Pace cool down";
const INTERVAL_TEXT = "- 2mi 8:50-9:40/mi Pace warm up\n\n5x\n- 1km 6:28-6:34/mi Pace I\n- 3m 15:00-20:00/mi Pace jog\n\n- 1.5mi 8:50-9:40/mi Pace cool down";
const easyText = (miles: number, label = "easy") => `- ${miles.toFixed(1)}mi 8:50-9:40/mi Pace ${label}`;
export const PLAN_START: Day = "2026-11-30";
export const MISSED_DAY: Day = "2026-12-03";

/** The Kotlin fixture's nominal workout distances, which its completed runs are scaled from, by athlete and workout id. */
const nominalMiles = new Map<string, number>();

/** The Kotlin screenshot fixture's plan: five runs a week, every fourth week a down week with no quality sessions. */
function fixturePlan(index: number) {
  const plan: Plan = { ...makePreview({ ...planDefaults, start: PLAN_START, weeks: 16, name: "Spring Half", goal: "1:45:00" }, []),
    id: "spring-half" };
  if (index === 1) plan.unknownMethod = true;
  plan.weeks = plan.weeks.map((week, w) => {
    const down = w % 4 === 3;
    const scale = (down ? .7 : 1 + w * .03) * (1 - index * .1);
    const mi = (x: number) => Math.round(x * scale * 2) / 2;
    const workout = (d: number, kind: Workout["kind"], title: string, steps: Step[], notes: string, nominal = 0): Workout => {
      const { miles, seconds } = estimate(steps);
      nominalMiles.set(`${index}:${plan.id}:${w}-${d}`, nominal || miles);
      return { id: `${plan.id}:${w}-${d}`, planId: plan.id, day: addDays(week.start, d), kind, title, miles,
        minutes: seconds / 60, notes, steps };
    };
    const easyRun = (d: number, miles: number) => workout(d, "Easy", `Easy ${miles.toFixed(1)} mi`, [easyStep(miles)], easyText(miles), miles);
    const easy = mi(4);
    const long = mi(10 + w * .3);
    const workouts = [
      workout(1, "Easy", `Easy ${easy.toFixed(1)} mi + strides`, [easyStep(easy), strides], `${easyText(easy)}\n\n${STRIDES_TEXT}`, easy),
      down ? easyRun(2, mi(4)) : workout(2, "Threshold", "2 × 15 min T", tempo, TEMPO_TEXT, mi(7)),
      easyRun(3, easy),
      down ? easyRun(5, mi(5)) : workout(5, "Intervals", "5 × 1 km I", intervals, INTERVAL_TEXT, mi(6.5)),
      w === plan.weeks.length - 1 ? { ...workout(6, "Race", "Spring Half", [], "Goal: 1:45:00"), miles: 13.1, minutes: 105 }
        : workout(6, "Long", `Long run ${long.toFixed(1)} mi`, [easyStep(long, "long")], easyText(long, "long"), long),
    ];
    return { ...week, workouts, down, miles: workouts.reduce((sum, item) => sum + item.miles, 0) };
  });
  return plan;
}

/** The Kotlin fixture's runs: twelve weeks of history before the plan, then the plan's completed workouts (one missed). */
function fixtureRuns(workouts: Workout[], index: number): Run[] {
  const rnd = new KotlinRandom(7 + index);
  const runs: Run[] = [];
  const run = (id: string, day: Day, title: string, miles: number, pace: number, workoutId?: string, hard = false): Run => ({
    id, day, title, miles, pace, workoutId, hard, minutes: (Math.trunc(miles * pace) + 60) / 60,
    heartRate: 130 + Math.trunc((600 - pace) / 3),
  });
  let n = 0;
  for (let day = addDays(today, -84); day < PLAN_START; day = addDays(day, 1)) {
    if ([1, 2, 3, 5, 6].includes(weekday(day)) && rnd.nextIntBelow(10) < 8) {
      const sunday = weekday(day) === 6;
      const miles = sunday ? 9 + rnd.nextDouble(3) : 4 + rnd.nextDouble(3);
      runs.push(run(`h${n++}`, day, sunday ? "Long run" : "Easy run", miles, 535 + rnd.nextIntBelow(40)));
    }
  }
  for (const w of workouts.filter(w => w.planId && w.day < today && w.day !== MISSED_DAY)) {
    const hard = w.title.includes("T") || w.title.includes("I");
    const pace = hard ? 465 : 540 + rnd.nextIntBelow(30);
    const nominal = nominalMiles.get(`${index}:${w.id}`) ?? w.miles;
    runs.push(run(`p${daysBetween(PLAN_START, w.day)}`, w.day, w.title, nominal * (.97 + rnd.nextDouble(.06)), pace, w.id, hard));
  }
  // The first threshold session's reps ran 12 s/mi faster than the band's fast end, as the Kotlin fixture's intervals.
  const fast = runs.find(r => r.id === "p2");
  if (fast) fast.paceMiss = -12;
  return runs.sort((a, b) => b.day.localeCompare(a.day));
}

/** The Kotlin fixture's made-up fitness: a daily load (rest Monday and Friday, none on the family trip) growing 2% a week. */
export function fixtureFitness(spans: Span[], index = 0): Omit<FitnessDay, "form">[] {
  const first = addDays(today, -84);
  let ctl = 38 - index * 4, atl = ctl;
  const points: Omit<FitnessDay, "form">[] = [];
  for (let day = first; day <= addDays(today, 14); day = addDays(day, 1)) {
    const week = Math.floor(daysBetween(first, day) / 7);
    const away = spans.some(s => s.availability === "Unavailable" && s.kind !== "Away" && affectedBy(s, day));
    const load = (away ? 0 : [0, 45, 70, 45, 0, 45, 95][weekday(day)]) * (1 + week * .02);
    ctl += (load - ctl) / 42;
    atl += (load - atl) / 7;
    points.push({ day, fitness: ctl, fatigue: atl, projected: day > today });
  }
  return points;
}

export function makePreview(request: PlanRequest, spans: Span[]): PlanPreview {
  const { start, type, race, startVolume, peakVolume, days, longDay, runs, method } = request;
  const count = type === "Race" ? Math.ceil((daysBetween(weekStart(start), race) + 1) / 7) : request.weeks;
  const name = request.name.trim() || `${type === "Race" ? request.raceDistance : type} · ${monthLabel(type === "Race" ? race : start)}`;
  const weeks = Array.from({ length: count }, (_, i) => {
    const first = addDays(weekStart(start), i * 7);
    const phase = type === "Post-race recovery" ? "Recovery" : type === "Maintenance" ? "Maintenance"
      : type === "Race" && i >= count - 2 ? "Taper" : type === "Race" && i === count - 3 && count > 4 ? "Peak" : i < 3 ? "Base" : "Build";
    const down = request.downWeeks.includes(i + 1);
    const miles = Math.round((type === "Maintenance" ? startVolume : type === "Post-race recovery" ? startVolume * (.5 + i * .15)
      : startVolume + (peakVolume - startVolume) * Math.min(i / Math.max(1, count - 3), 1)) * (down || phase === "Taper" ? .75 : 1));
    const unavailable = (day: Workout["day"]) => spans.some(s => affectedBy(s, day) && s.availability === "Unavailable");
    const runDays = [...days].sort((a, b) => a - b).slice(0, runs);
    if (type !== "Post-race recovery" && !runDays.includes(longDay) && runDays.length) runDays[runDays.length - 1] = longDay;
    const workouts: Workout[] = runDays.sort((a, b) => a - b).flatMap(d => {
      const day = addDays(first, d);
      if (day < start || unavailable(day) || (type === "Race" && day >= race)) return [];
      const limited = spans.find(s => affectedBy(s, day) && s.availability === "Limited");
      const kind = type === "Post-race recovery" || limited ? "Easy" : d === longDay ? "Long" : d === runDays[1] && i >= 2 ? "Threshold" : "Easy";
      const share = type === "Post-race recovery" ? 1 / runs : kind === "Long" ? .32 : .68 / Math.max(1, runs - 1);
      const nominal = Math.round(miles * share * 2) / 2;
      const distance = limited?.cap ? Math.min(nominal, Math.floor(limited.cap / 9.5 * 2) / 2) : nominal;
      return [{ id: `${i}-${d}`, day, kind, miles: distance, minutes: Math.round(distance * 9.5),
        title: kind === "Threshold" ? method === "Daniels" ? "2 × 15 min T" : "3 × 10 min sub-threshold" : `${kind} ${distance} mi`,
        notes: kind === "Threshold" ? "Warm up\n2 × 15 min at threshold\nCool down" : "Run at easy effort." }];
    });
    if (type === "Race" && first <= race && race <= addDays(first, 6)) {
      const raceMiles: Record<string, number> = { "5K": 3.1, "10K": 6.2, "Half marathon": 13.1, Marathon: 26.2 };
      workouts.push({ id: "race", day: race, title: name, kind: "Race",
        miles: raceMiles[request.raceDistance] ?? 13.1, minutes: 0, notes: request.goal });
    }
    const volume = workouts.reduce((sum, workout) => sum + workout.miles, 0);
    return { start: first, volume: method === "Norwegian Singles" ? volume * 9.5 * 60 : volume, miles: volume, workouts, phase,
      away: spans.some(s => s.kind === "Away" && s.start <= addDays(first, 6) && s.end >= first), down };
  });
  const fitness = weeks.flatMap((week, i) => Array.from({ length: 7 }, (_, j) => ({
    day: addDays(week.start, j), fitness: Math.round(52 + i * 1.1 + j / 7),
    fatigue: Math.round(55 + i * 1.3 + Math.sin(j) * 5), projected: true,
  })));
  return { request, name, weeks, fitness: fitnessState(fitness, false) };
}

export function fixtureAthlete(index: number, empty: boolean, noPlan: boolean): AthleteState {
  if (empty) return { runs: [], spans: [], workouts: [], plans: [], appliedPlanId: null, suggestions: [], threshold: 0, recovery: [] };
  const spans: Span[] = [
    { id: "summer-trip", start: "2026-08-06", end: "2026-08-08", kind: "Away", note: "Summer trip", cap: 0, availability: "Unavailable" },
    { id: "older-trip", start: "2026-11-06", end: "2026-11-08", kind: "Away", note: "Autumn trip", cap: 0, availability: "Unavailable" },
    { id: "trip", start: "2026-12-12", end: "2026-12-15", kind: "Holiday", note: "Family trip", cap: 0, availability: "Unavailable",
      description: "Visiting family; no running" },
    { id: "family-visit", start: "2026-12-23", end: "2026-12-29", kind: "Away", note: "Family visit", cap: 0, availability: "Unavailable" },
    { id: "conference", start: "2027-01-11", end: "2027-01-15", kind: "Away", note: "Conference", cap: 45, availability: "Limited" },
  ];
  const plan = fixturePlan(index);
  const planWorkouts = plan.weeks.flatMap(w => w.workouts.map(workout => ({ ...workout, planId: plan.id })));
  const workouts = noPlan ? [
    { id: "loose-run", day: today, title: "Easy 5 mi", miles: 5, minutes: 47, notes: "Run at easy effort.", kind: "Easy" as const },
  ] : planWorkouts;
  return {
    workouts, spans, plans: noPlan ? [] : [plan], appliedPlanId: noPlan ? null : plan.id, threshold: 435, recovery: [],
    runs: fixtureRuns(planWorkouts, index).map(run => noPlan ? { ...run, workoutId: undefined } : run),
    suggestions: fixtureSuggestions(workouts, !noPlan),
  };
}
