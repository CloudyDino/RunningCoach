export type Day = `${number}-${number}-${number}`;
export const today: Day = "2026-12-09";
export const weekdays = ["Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"];
const atUtc = (day: Day) => new Date(`${day}T00:00:00Z`);
const iso = (date: Date) => date.toISOString().slice(0, 10) as Day;
const formatter = (options: Intl.DateTimeFormatOptions) =>
  new Intl.DateTimeFormat("en-GB", { ...options, timeZone: "UTC" });
const display = formatter({ weekday: "short", day: "numeric", month: "short", year: "numeric" });
const short = formatter({ day: "numeric", month: "short" });
const monthYear = formatter({ month: "long", year: "numeric" });
export const displayDate = (day: Day) => display.format(atUtc(day)).replace(",", "").replace("Sept", "Sep");
export const shortDate = (day: Day) => short.format(atUtc(day)).replace("Sept", "Sep");
export const monthLabel = (day: Day) => monthYear.format(atUtc(day));
export function parseDay(value: string): Day | null {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return null;
  const date = atUtc(value as Day);
  return Number.isNaN(date.valueOf()) || iso(date) !== value ? null : value as Day;
}
export const addDays = (day: Day, count: number) => {
  const date = atUtc(day);
  date.setUTCDate(date.getUTCDate() + count);
  return iso(date);
};
export const daysBetween = (start: Day, end: Day) => (atUtc(end).valueOf() - atUtc(start).valueOf()) / 86400000;
export const monthStart = (day: Day) => `${day.slice(0, 7)}-01` as Day;
export function stepMonth(day: Day, count: number) {
  const date = atUtc(monthStart(day));
  date.setUTCMonth(date.getUTCMonth() + count);
  return iso(date);
}
export const weekday = (day: Day) => (atUtc(day).getUTCDay() + 6) % 7;
export const weekStart = (day: Day) => addDays(day, -weekday(day));
export function monthGrid(day: Day) {
  const start = weekStart(monthStart(day));
  const end = stepMonth(day, 1);
  return Array.from({ length: Math.ceil(daysBetween(start, end) / 7) * 7 }, (_, i) => addDays(start, i));
}
