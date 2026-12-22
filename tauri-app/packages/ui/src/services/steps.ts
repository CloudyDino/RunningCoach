export type Zone = "Easy" | "Marathon" | "Sub-threshold" | "Threshold" | "Interval" | "Repetition" | "Rest" | "Strides";
export interface Step {
  label: string; zone: Zone; miles?: number; km?: number; seconds?: number; pace?: [number, number]; reps?: number; steps?: Step[];
}

const KM_IN_MILES = 0.621371;
const HARD: Zone[] = ["Threshold", "Interval", "Repetition"];
const middle = (step: Step) => step.pace ? (step.pace[0] + step.pace[1]) / 2 : undefined;

/** Distance (mi) and time (s) of steps; a timed step with no pace adds time only, as in the Kotlin estimate. */
export function estimate(steps: Step[]): { miles: number; seconds: number; hard: number } {
  let miles = 0, seconds = 0, hard = 0;
  for (const step of steps) {
    if (step.steps) {
      const inner = estimate(step.steps);
      const reps = step.reps ?? 1;
      miles += inner.miles * reps; seconds += inner.seconds * reps; hard += inner.hard * reps;
      continue;
    }
    const pace = middle(step);
    const stepMiles = step.miles ?? (step.km !== undefined ? step.km * KM_IN_MILES : step.seconds && pace ? step.seconds / pace : 0);
    const stepSeconds = step.seconds ?? (stepMiles && pace ? stepMiles * pace : 0);
    miles += stepMiles; seconds += stepSeconds;
    if (HARD.includes(step.zone)) hard += stepMiles;
  }
  return { miles, seconds, hard };
}

const decimal = (n: number) => Number.isInteger(n) ? `${n}` : n.toFixed(2).replace(/0+$/, "");
const quantity = (step: Step, metric: boolean) => step.km !== undefined || (metric && step.miles !== undefined)
  ? (km => km < 1 ? `${Math.round(km * 1000)} m` : `${decimal(km)} km`)(step.km ?? (step.miles ?? 0) * 1.609344)
  : step.miles !== undefined ? `${decimal(step.miles)} mi`
    : step.seconds !== undefined ? step.seconds % 60 ? `${step.seconds} s` : `${step.seconds / 60} min` : "";
const describe = (step: Step, metric: boolean) => `${quantity(step, metric)} ${step.label}`.trim();

/** One row per top-level step, as Kotlin's stepRows: a repeat reads "2 × 15 min T, 3 min jog", paced by its work step. */
export function stepRows(steps: Step[], metric = false): { text: string; zone: Zone; pace?: [number, number] }[] {
  return steps.map(step => {
    if (!step.steps) return { text: describe(step, metric), zone: step.zone, pace: step.pace };
    const work = step.steps.find(s => s.zone !== "Rest") ?? step.steps[0];
    return { text: `${step.reps ?? 1} × ${step.steps.map(s => describe(s, metric)).join(", ")}`, zone: work.zone, pace: work.pace };
  });
}

const RANK: Zone[] = ["Rest", "Strides", "Easy", "Marathon", "Sub-threshold", "Threshold", "Interval", "Repetition"];
/** The row the Today card names the pace of: the hardest paced one. */
export function mainSet(steps: Step[]) {
  return stepRows(steps).filter(row => row.pace && row.zone !== "Strides" && row.zone !== "Rest")
    .reduce<ReturnType<typeof stepRows>[number] | undefined>((best, row) =>
      !best || RANK.indexOf(row.zone) > RANK.indexOf(best.zone) ? row : best, undefined);
}
export const zoneCode: Partial<Record<Zone, string>> = {
  Easy: "E", Marathon: "M", Threshold: "T", Interval: "I", Repetition: "R",
};

export const zoneColor: Record<Zone, string> = {
  Easy: "var(--zone-e)", Marathon: "var(--zone-m)", "Sub-threshold": "var(--zone-subt)", Threshold: "var(--zone-t)",
  Interval: "var(--zone-i)", Repetition: "var(--zone-r)", Rest: "var(--zone-rest)", Strides: "var(--zone-stride)",
};
const zoneHeight: Record<Zone, number> = {
  Easy: 13, Marathon: 18, "Sub-threshold": 24, Threshold: 33, Interval: 38, Repetition: 41, Rest: 7, Strides: 20,
};

/** The steps laid end to end, each block as wide as its time and as tall as its zone, as the Kotlin workout profile draws them. */
export function profileBlocks(steps: Step[]) {
  const flat: Step[] = steps.flatMap(step => step.steps
    ? Array.from({ length: step.reps ?? 1 }, () => step.steps ?? []).flat() : [step]);
  const timed = flat.map(step => ({ step, seconds: estimate([step]).seconds || step.seconds || 0 }));
  const total = timed.reduce((sum, item) => sum + item.seconds, 0) || 1;
  let x = 0;
  return timed.map(({ step, seconds }) => {
    const block = { x: x / total, width: seconds / total, height: zoneHeight[step.zone], color: zoneColor[step.zone] };
    x += seconds;
    return block;
  });
}
