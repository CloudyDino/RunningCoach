import type { Day } from "../dates";
import type {
  CalendarReadEntry, CalendarReadSelection, CalendarReadSpan, CalendarReadState, Step, WorkoutKind, Zone,
} from "./types";

const METRES_PER_MILE = 1609.344;

export interface CalendarViewEntry {
  key: string | null;
  day: Day;
  title: string;
  kind: WorkoutKind;
  zone: Zone;
  status: CalendarReadEntry["status"];
  statusLabel: string;
  notApplied: boolean;
  fromAppliedPlan: boolean;
  restricted: boolean;
  race: boolean;
  paceMissSecPerMi: number | null;
  plannedMiles: number | null;
  plannedMinutes: number | null;
  steps: Step[];
  description: string | null;
  activity: {
    id: string;
    miles: number | null;
    movingMinutes: number | null;
    elapsedMinutes: number | null;
    paceSecPerMi: number | null;
    heartRate: number | null;
  } | null;
}

export interface CalendarViewWeek {
  start: Day;
  days: {
    day: Day;
    outside: boolean;
    today: boolean;
    entries: CalendarViewEntry[];
    spans: CalendarReadSpan[];
  }[];
  plannedMiles: number;
  doneMiles: number;
  planned: number;
  done: number;
  missed: number;
}

export type CalendarViewSelection =
  | { kind: "entry"; entry: CalendarViewEntry }
  | { kind: "span"; span: CalendarReadSpan };

export interface CalendarView {
  month: Day;
  today: Day | null;
  folderId: string | null;
  weeks: CalendarViewWeek[];
  selection: CalendarViewSelection | null;
  explicitSelection: boolean;
}

const zones: Record<string, Zone> = {
  Easy: "Easy", E: "Easy", Marathon: "Marathon", M: "Marathon",
  "Sub-threshold": "Sub-threshold", SubT: "Sub-threshold",
  Threshold: "Threshold", T: "Threshold", Interval: "Interval", I: "Interval",
  Repetition: "Repetition", R: "Repetition", Rest: "Rest", Strides: "Strides",
  Stride: "Strides", Hill: "Strides",
};

function readZone(value: string | null): Zone {
  return (value && zones[value]) || "Easy";
}

function readKind(entry: CalendarReadEntry, zone: Zone): WorkoutKind {
  if (entry.race) return "Race";
  if (zone === "Marathon") return "Long";
  if (zone === "Threshold") return "Threshold";
  if (zone === "Sub-threshold") return "Threshold";
  if (zone === "Interval" || zone === "Repetition") return "Intervals";
  if (zone === "Rest" || zone === "Strides") return "Strength";
  return "Easy";
}

function statusLabel(entry: CalendarReadEntry): string {
  if (entry.status === "PLANNED") return entry.notApplied ? "Not applied" : "Planned";
  if (entry.status === "COMPLETED") return "Done";
  if (entry.status === "MISSED") return "Missed";
  if (entry.status === "EXCUSED") return "Excused";
  if (entry.status === "NOTE") return "Calendar note";
  if (entry.status === "UNSHARED") return "Not a run";
  return "Not in the plan";
}

function projectEntry(entry: CalendarReadEntry): CalendarViewEntry {
  const zone = readZone(entry.zone);
  const doc = entry.workout?.workoutDoc ?? entry.event?.workoutDoc;
  return {
    key: entry.key,
    day: entry.day,
    title: entry.title,
    kind: readKind(entry, zone),
    zone,
    status: entry.status,
    statusLabel: statusLabel(entry),
    notApplied: entry.notApplied,
    fromAppliedPlan: entry.fromAppliedPlan,
    restricted: entry.deEmphasised,
    race: entry.race,
    paceMissSecPerMi: entry.paceMissSecPerMi,
    plannedMiles: entry.plannedDistanceM === null ? null : entry.plannedDistanceM / METRES_PER_MILE,
    plannedMinutes: entry.plannedTimeSec === null ? null : entry.plannedTimeSec / 60,
    steps: doc?.steps.map(step => ({
      label: step.label ?? "",
      zone: readZone(step.zone),
      miles: step.distanceM === null ? undefined : step.distanceM / METRES_PER_MILE,
      seconds: step.durationSec ?? undefined,
      pace: step.pace ?? undefined,
    })) ?? [],
    description: entry.workout?.description ?? entry.event?.description ?? null,
    activity: entry.activity ? {
      id: entry.activity.id,
      miles: entry.activity.distanceM === null ? null : entry.activity.distanceM / METRES_PER_MILE,
      movingMinutes: entry.activity.movingTimeSec === null ? null : entry.activity.movingTimeSec / 60,
      elapsedMinutes: entry.activity.elapsedTimeSec === null ? null : entry.activity.elapsedTimeSec / 60,
      paceSecPerMi: entry.activity.paceSecPerMi,
      heartRate: entry.activity.averageHeartrate,
    } : null,
  };
}

function projectSelection(selection: CalendarReadSelection | null): CalendarViewSelection | null {
  if (!selection) return null;
  return selection.kind === "entry"
    ? { kind: "entry", entry: projectEntry(selection.entry) }
    : selection;
}

export function projectCalendarRead(read: CalendarReadState): CalendarView | null {
  if (!read.month) return null;
  const explicit = read.selection !== null;
  const selection = read.selection ?? (!read.dismissed ? read.defaultSelection : null);
  return {
    month: read.month,
    today: read.today,
    folderId: read.selectedFolderId,
    weeks: read.weeks.map(week => ({
      start: week.start,
      days: week.days.map(day => ({
        day: day.day,
        outside: !day.inMonth,
        today: day.today,
        entries: day.entries.map(projectEntry),
        spans: day.spans,
      })),
      plannedMiles: week.plannedDistanceM / METRES_PER_MILE,
      doneMiles: week.doneDistanceM / METRES_PER_MILE,
      planned: week.planned,
      done: week.done,
      missed: week.missed,
    })),
    selection: projectSelection(selection),
    explicitSelection: explicit,
  };
}
