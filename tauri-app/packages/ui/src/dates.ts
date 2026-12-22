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
const monthNames = ["jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec"];
const pad = (n: number, width = 2) => String(n).padStart(width, "0");
/**
 * Typed text as a date, the inverse of [displayDate] as Kotlin's `parseDisplayDate` reads it: ISO `2026-12-01`, or
 * `Tue 1 Dec 2026` with any weekday or none, in any letter case; a day past the month's end moves to its last day.
 */
export function parseDisplayDate(text: string): Day | null {
  const trimmed = text.trim();
  if (/^\d{4}-\d{2}-\d{2}$/.test(trimmed)) return parseDay(trimmed);
  const words = trimmed.split(/[ \t\n\v\f\r]+/);
  const match = /^(\d{1,19}) ([A-Za-z]{3}) (\d{4})$/.exec((words.length === 4 ? words.slice(1) : words).join(" "));
  if (!match) return null;
  const month = monthNames.indexOf(match[2].toLowerCase()) + 1;
  const day = match[1].replace(/^0+/, "").length > 2 ? Infinity : Number(match[1]);
  const year = Number(match[3]);
  if (!month || day < 1 || day > 31 || year < 1) return null;
  const last = new Date(Date.UTC(year, month, 0)).getUTCDate();
  return `${pad(year, 4)}-${pad(month)}-${pad(Math.min(day, last))}` as Day;
}
