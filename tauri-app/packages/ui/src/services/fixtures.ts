import { addDays, daysBetween, monthLabel, today, weekStart } from "../dates";
import type { AthleteState, FitnessPoint, PlanPreview, PlanRequest, Preferences, Span, Suggestion, Workout } from "./types";

export const roster = [
  { id: "i100001", name: "Alex Rivera" },
  { id: "i100002", name: "Jordan Kim" },
  { id: "i100003", name: "Priya Nair" },
];
export const defaults: Preferences = { units: "Miles", theme: "Match system", form: "Follow intervals.icu", ceiling: 40 };
export const planDefaults: PlanRequest = {
  name: "", type: "Race", method: "Daniels", start: "2026-12-14", race: "2027-03-21",
  raceDistance: "Half marathon", goal: "", weeks: 12, runs: 5, days: [0, 1, 3, 5, 6], longDay: 6,
  startVolume: 25, peakVolume: 40, downWeeks: [], hardEfforts: [],
};
export const fixtureFitness: FitnessPoint[] = Array.from({ length: 70 }, (_, i) => ({
  day: addDays(today, i - 55), fitness: Math.round(38 + i * .29 + Math.sin(i / 7) * 1.4),
  fatigue: Math.round(40 + i * .46 + Math.sin(i / 5) * 8), projected: i > 55,
}));

export const affectedBy = (span: Span, day: Workout["day"]) => span.start <= day && (span.ongoing || day <= span.end);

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
  if (future.length) suggestions.push({ id: "info", group: "For information", title: "Check your recent hard efforts",
    reason: "Review your recent sessions before changing your training paces.", status: "Open" });
  return suggestions;
}

function fixturePlan(index: number) {
  const plan = { ...makePreview({ ...planDefaults, start: "2026-11-30", name: "Spring Half", goal: "1:45:00" }, []),
    id: "spring-half" };
  plan.weeks = plan.weeks.map((week, i) => {
    const down = i % 4 === 3;
    const miles = (n: number) => Math.round(n * (down ? .7 : 1 + i * .03) * (1 - index * .1) * 2) / 2;
    const workout = (d: number, kind: Workout["kind"], title: string, distance: number, notes: string): Workout =>
      ({ id: `${plan.id}:${i}-${d}`, planId: plan.id, day: addDays(week.start, d), kind, title,
        miles: distance, minutes: Math.round(distance * 8.55), notes });
    const easy = miles(4);
    const long = miles(10 + i * .3);
    const workouts = [
      workout(1, "Easy", `Easy ${easy.toFixed(1)} mi + strides`, easy, "Run at easy effort.\n6 × 20 s strides"),
      down ? workout(2, "Easy", `Easy ${easy.toFixed(1)} mi`, easy, "Run at easy effort.")
        : workout(2, "Threshold", "2 × 15 min T", i === 1 ? 8 : miles(7), "2 mi warm up\n2 × 15 min T, 3 min jog\n1.5 mi cool down"),
      workout(3, "Easy", `Easy ${easy.toFixed(1)} mi`, easy, "Run at easy effort."),
      down ? workout(5, "Easy", `Easy ${miles(5).toFixed(1)} mi`, miles(5), "Run at easy effort.")
        : workout(5, "Intervals", "5 × 1 km I", miles(6.5), "Warm up\n5 × 1 km I\nCool down"),
      i === plan.weeks.length - 1 ? workout(6, "Race", "Spring Half", 13.1, "Goal: 1:45:00")
        : workout(6, "Long", `Long run ${long.toFixed(1)} mi`, long, "Run at easy effort."),
    ];
    return { ...week, workouts, down, miles: workouts.reduce((sum, w) => sum + w.miles, 0) };
  });
  return plan;
}

export function makePreview(request: PlanRequest, spans: Span[]): PlanPreview {
  const { start, type, race, startVolume, peakVolume, days, longDay, runs, method } = request;
  const count = type === "Race" ? Math.ceil((daysBetween(weekStart(start), race) + 1) / 7) : request.weeks;
  const name = request.name.trim() || `${type === "Race" ? request.raceDistance : type} · ${monthLabel(type === "Race" ? race : start)}`;
  const weeks = Array.from({ length: count }, (_, i) => {
    const first = addDays(weekStart(start), i * 7);
    const phase = type === "Post-race recovery" ? "Recovery" : type === "Maintenance" ? "Maintenance"
      : type === "Race" && i >= count - 2 ? "Taper" : i < 3 ? "Base" : "Build";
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
    return { start: first, miles: workouts.reduce((sum, workout) => sum + workout.miles, 0), workouts, phase,
      away: spans.some(s => s.kind === "Away" && s.start <= addDays(first, 6) && s.end >= first), down };
  });
  const fitness = weeks.flatMap((week, i) => Array.from({ length: 7 }, (_, j) => ({
    day: addDays(week.start, j), fitness: Math.round(52 + i * 1.1 + j / 7),
    fatigue: Math.round(55 + i * 1.3 + Math.sin(j) * 5), projected: true,
  })));
  return { request, name, weeks, fitness };
}

export function fixtureAthlete(index: number, empty: boolean, noPlan: boolean): AthleteState {
  if (empty) return { runs: [], spans: [], workouts: [], plans: [], appliedPlanId: null, suggestions: [], threshold: 0, recovery: [] };
  const spans: Span[] = [
    { id: "older-trip", start: "2026-11-06", end: "2026-11-08", kind: "Away", note: "Autumn trip", cap: 0, availability: "Unavailable" },
    { id: "trip", start: "2026-12-12", end: "2026-12-15", kind: "Away", note: "Family trip", cap: 0, availability: "Unavailable" },
    { id: "holiday", start: "2026-12-21", end: "2026-12-24", kind: "Holiday", note: "Holiday", cap: 30, availability: "Limited" },
    { id: "camp", start: "2027-01-02", end: "2027-01-04", kind: "Away", note: "Weekend away", cap: 45, availability: "Limited" },
  ];
  const plan = fixturePlan(index);
  const workouts = noPlan ? [
    { id: "loose-run", day: today, title: "Easy 5 mi", miles: 5, minutes: 47, notes: "Run at easy effort.", kind: "Easy" as const },
  ] : plan.weeks.flatMap(w => w.workouts.map(workout => ({ ...workout, planId: plan.id })));
  const paired = workouts.filter(w => w.day < today && w.day !== "2026-12-03").reverse();
  return {
    workouts, spans, plans: noPlan ? [] : [plan], appliedPlanId: noPlan ? null : plan.id, threshold: 435, recovery: [],
    runs: [
      ...paired.map((w, i) => ({
        id: i === 0 ? "recent" : `paired-${w.id}`, workoutId: w.id, title: w.title, day: w.day,
        miles: Math.max(0, w.miles - .1), minutes: w.minutes + 3, hard: w.kind === "Threshold" || w.kind === "Intervals",
      })),
      ...Array.from({ length: 50 - paired.length }, (_, i) => ({
        id: `run-${i}`, day: addDays(today, -10 - Math.floor(i * 1.6)), title: i === 6 ? "10K race" : i % 4 === 2 ? "Tempo run" : "Easy run",
        miles: i === 6 ? 6.2 : 5 + i % 3 / 2 - index / 2, minutes: i === 6 ? 48.5 : 43 + i % 8,
        hard: i % 4 === 2, race: i === 6,
      })),
    ],
    suggestions: fixtureSuggestions(workouts, !noPlan),
  };
}
