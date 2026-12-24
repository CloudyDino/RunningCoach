import type { Day } from "../dates";
import type {
  CalendarReadState, CalendarReadSpan, Recovery, Span, TimeOffInjuryReport, TimeOffRecovery,
  TimeOffRow, TimeOffSnapshot, TimeOffState,
} from "./types";

const RECENT_DAYS = 90;

function subtractDays(day: Day, count: number): Day {
  const date = new Date(`${day}T12:00:00Z`);
  date.setUTCDate(date.getUTCDate() - count);
  return date.toISOString().slice(0, 10) as Day;
}

function calendarSpans(read: CalendarReadState): CalendarReadSpan[] {
  const byKey = new Map<string, CalendarReadSpan>();
  for (const span of read.timeOffSpans ?? read.weeks.flatMap(week => week.days.flatMap(day => day.spans))) {
    if (!byKey.has(span.key)) byKey.set(span.key, span);
  }
  return [...byKey.values()].sort((a, b) => b.first.localeCompare(a.first));
}

function row(span: CalendarReadSpan, checkedRowRef: string): TimeOffRow {
  const injuryReport: TimeOffInjuryReport = span.injuryResolvedOn
    ? { kind: "resolved", resolvedOn: span.injuryResolvedOn }
    : span.injuryReport ? { kind: "active" } : { kind: "none" };
  return {
    checkedRowRef,
    span: {
      kind: span.kind,
      first: span.first,
      last: span.last,
      name: span.name,
      note: span.note,
      availability: span.availability,
      capSec: span.capSec,
      canTrainSports: span.canTrainSports,
      injuryReport,
    },
    recovery: { kind: "none" },
  };
}

export function timeOffFromSnapshot(snapshot: TimeOffSnapshot): TimeOffState {
  return {
    today: snapshot.today,
    ...snapshot.groups,
    showOlder: snapshot.showOlder,
    ...(snapshot.readError ? { readError: snapshot.readError } : {}),
  };
}

/** Fixture adapter helper: rows come from the Calendar read DTO; refs come only from the checked-row registry. */
export function fixtureTimeOffSnapshot(
  read: CalendarReadState,
  checkedRows: readonly { id: string; checkedRowRef?: string }[],
  recovery: readonly Recovery[] = [],
  fallbackToday: Day,
): TimeOffSnapshot {
  const refs = new Map(checkedRows.flatMap(item => item.checkedRowRef
    ? [[item.id, item.checkedRowRef] as const] : []));
  const today = read.today ?? fallbackToday;
  const recentFrom = subtractDays(today, RECENT_DAYS);
  const groups = { current: [] as TimeOffRow[], recent: [] as TimeOffRow[], older: [] as TimeOffRow[] };
  const pending = recovery.find(item => item.kind === "Calendar");
  const spans = calendarSpans(read);
  for (const [index, span] of spans.entries()) {
    const checkedRowRef = refs.get(span.eventId);
    if (!checkedRowRef) continue;
    const item = row(span, checkedRowRef);
    if (pending && index === 0) {
      item.recovery = {
        kind: "pending", pendingId: pending.pendingId, allowed: ["checkAgain", "release"],
      } satisfies TimeOffRecovery;
    }
    if (item.span.last >= today) groups.current.push(item);
    else if (item.span.last >= recentFrom) groups.recent.push(item);
    else groups.older.push(item);
  }
  return {
    today,
    groups,
    showOlder: false,
    ...(read.error ? { readError: read.error.message } : {}),
  };
}

export function editableSpan(row: TimeOffRow): Span {
  const span = row.span;
  const availability = span.availability.toLowerCase() === "limited" ? "Limited"
    : span.availability.toLowerCase() === "normal" ? "Normal" : "Unavailable";
  const kind = span.kind.toLowerCase() === "sick" ? "Illness"
    : span.kind.toLowerCase() === "injured" || span.kind.toLowerCase() === "injury" ? "Injury"
      : span.kind.toLowerCase() === "away" ? "Away" : "Holiday";
  return {
    id: row.checkedRowRef,
    checkedRowRef: row.checkedRowRef,
    start: span.first,
    end: span.last,
    kind,
    availability,
    cap: span.capSec ? span.capSec / 60 : 0,
    note: span.note ?? "",
    ongoing: span.injuryReport.kind === "active",
    description: span.name,
  };
}
