import { addDays, today } from "../dates";
import type { Day } from "../dates";
import type { Readiness, ReadinessMetric } from "./types";

// Mirrors runningcoach-domain WellnessReadiness and the Kotlin DashboardReadiness rows.
const RECENT_DAYS = 7;
const BASELINE_DAYS = 28;
const MIN_RECENT = 3;
const MIN_BASELINE = 14;
const RANGE_PAD = .6;
interface Metric { key: "hrv" | "restingHr" | "sleep"; label: string; name: string; lowerIsBetter: boolean; minSpread: number;
  format: (value: number) => string }
const METRICS: Metric[] = [
  { key: "hrv", label: "HRV", name: "HRV", lowerIsBetter: false, minSpread: 3, format: v => `${Math.round(v)} ms` },
  { key: "restingHr", label: "Resting HR", name: "resting HR", lowerIsBetter: true, minSpread: 2, format: v => `${Math.round(v)} bpm` },
  { key: "sleep", label: "Sleep", name: "sleep", lowerIsBetter: false, minSpread: 1200,
    format: v => { const m = Math.round(v / 60); return `${Math.floor(m / 60)}h ${m % 60}m`; } },
];
const WORDS = ["no", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine"];
const joinAnd = (parts: string[]) => parts.length <= 1 ? parts.join(", ") : `${parts.slice(0, -1).join(", ")} and ${parts.at(-1)}`;
const capital = (text: string, first: boolean) => first ? text[0].toUpperCase() + text.slice(1) : text;

export type WellnessDay = { day: Day } & Record<Metric["key"], number | undefined>;

export function assessReadiness(series: WellnessDay[], on: Day = today): Readiness {
  const recentFrom = addDays(on, -(RECENT_DAYS - 1));
  const baselineFrom = addDays(recentFrom, -BASELINE_DAYS);
  const readings = METRICS.map(metric => {
    const values = (from: Day, until: Day) => series.filter(p => p.day >= from && p.day < until)
      .map(p => p[metric.key]).filter((v): v is number => v !== undefined);
    const recentValues = values(recentFrom, addDays(on, 1));
    const baselineValues = values(baselineFrom, recentFrom);
    const recent = recentValues.length >= MIN_RECENT ? recentValues.reduce((a, b) => a + b, 0) / recentValues.length : undefined;
    let range: { mean: number; low: number; high: number } | undefined;
    if (baselineValues.length >= MIN_BASELINE) {
      const mean = baselineValues.reduce((a, b) => a + b, 0) / baselineValues.length;
      const sd = Math.sqrt(baselineValues.reduce((sum, v) => sum + (v - mean) ** 2, 0) / (baselineValues.length - 1));
      const spread = Math.max(sd, metric.minSpread);
      range = { mean, low: mean - spread, high: mean + spread };
    }
    const position = recent === undefined || !range ? undefined : recent < range.low ? "below" : recent > range.high ? "above" : "within";
    const worse = position === (metric.lowerIsBetter ? "above" : "below");
    return { metric, recent, range, position, worse, trend: values(addDays(on, -13), addDays(on, 1)) };
  });
  const judged = readings.filter(r => r.position);
  const verdict = judged.some(r => r.worse) ? "Easier" : judged.length >= 2 ? "Ready" : "Unknown";
  const outsidePhrase = (r: typeof readings[number], first: boolean) => `${capital(r.metric.name, first)} is ${r.position === "above" ? "above" : "below"}`;
  let detail: string;
  if (verdict === "Unknown") {
    detail = `Readiness needs ${MIN_RECENT} of the last ${RECENT_DAYS} days and ${MIN_BASELINE} of the ${BASELINE_DAYS} before them, for two of ${joinAnd(METRICS.map(m => m.name))}.`;
  } else {
    const outside = judged.filter(r => r.position !== "within");
    const within = judged.filter(r => r.position === "within").map(r => r.metric);
    const main = verdict === "Easier"
      ? `${joinAnd(judged.filter(r => r.worse).map((r, i) => outsidePhrase(r, i === 0)))} your normal range.`
      : !outside.length && within.length === METRICS.length ? `All ${WORDS[METRICS.length]} are within your normal range.`
        : !outside.length ? `${joinAnd(within.map((m, i) => capital(m.name, i === 0)))} are within your normal range.`
          : `${joinAnd(outside.map((r, i) => outsidePhrase(r, i === 0)))} your normal range${within.length ? `, ${joinAnd(within.map(m => m.name))} within it` : ""}.`;
    const noRecent = readings.filter(r => r.recent === undefined).map(r => r.metric.name);
    const noRange = readings.filter(r => r.recent !== undefined && !r.range).map(r => r.metric.name);
    detail = [main, noRecent.length ? `No recent ${joinAnd(noRecent)} data.` : "",
      noRange.length ? `Not enough history for a normal range of ${joinAnd(noRange)}.` : ""].filter(Boolean).join(" ");
  }
  const rows: ReadinessMetric[] = readings.map(r => {
    let start = 0, end = 0, marker: number | undefined;
    if (r.range) {
      const lo = Math.min(r.range.low, r.recent ?? r.range.low);
      const hi = Math.max(r.range.high, r.recent ?? r.range.high);
      const pad = hi > lo ? (hi - lo) * RANGE_PAD : Math.max(Math.abs(r.range.mean) * RANGE_PAD, 1);
      const share = (v: number) => (v - (lo - pad)) / (hi - lo + 2 * pad);
      start = share(r.range.low); end = share(r.range.high);
      marker = r.recent === undefined ? undefined : share(r.recent);
    }
    return { label: r.metric.label, value: r.recent === undefined ? "–" : r.metric.format(r.recent), start, end, marker,
      worse: r.worse, trend: r.trend, format: r.metric.key };
  });
  return { verdict, detail, rows };
}

export const formatWellness = (key: ReadinessMetric["format"], value: number) =>
  requireMetric(key).format(value);
function requireMetric(key: ReadinessMetric["format"]) {
  const metric = METRICS.find(m => m.key === key);
  if (!metric) throw new Error(`Unknown metric ${key}`);
  return metric;
}
