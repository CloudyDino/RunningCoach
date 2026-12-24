import { monthStart, weekday } from "../dates";
import type { Day } from "../dates";
import { AdapterServices } from "./adapter";
import type { CalendarBridge, SessionBridge, SessionSnapshotV1 } from "./adapter";
import { calendarState } from "./projections";
import { fixtureTimeOffSnapshot } from "./timeOff";
import { StubServices } from "./stub";
import type {
  AppEvent, AppState, CalendarEntry, CalendarReadEntry, CalendarReadSelection, CalendarReadSpan, CalendarReadState, CalendarReadWorkoutStep,
  Scenario, Services, Span, Step,
} from "./types";

const METRES_PER_MILE = 1609.344;

function readSteps(steps: Step[] = []): CalendarReadWorkoutStep[] {
  return steps.flatMap(step => step.steps
    ? Array.from({ length: step.reps ?? 1 }, () => readSteps(step.steps)).flat()
    : [{
      label: step.label,
      zone: step.zone,
      durationSec: step.seconds ?? null,
      distanceM: step.miles === undefined && step.km === undefined ? null
        : (step.miles ?? step.km! / 1.609344) * METRES_PER_MILE,
      distanceUnit: step.miles === undefined ? step.km === undefined ? null : "km" : "mi",
      pace: step.pace ?? null,
      intensity: step.zone.toLowerCase(),
    }]);
}

function readEntry(item: CalendarEntry, selectedFolder: string | null, appliedFolder: string | null): CalendarReadEntry {
  const status = item.status === "Done" ? "COMPLETED" : item.status === "Missed" ? "MISSED"
    : item.status === "Not in the plan" ? "UNPLANNED" : item.status === "Not applied" ? "PLANNED" : "PLANNED";
  const workout = item.workout;
  const run = item.run;
  const zone = workout?.kind === "Threshold" ? "T" : workout?.kind === "Intervals" ? "I"
    : workout?.kind === "Long" || workout?.kind === "Race" ? "E" : "E";
  return {
    key: item.key,
    day: item.day,
    title: item.title,
    status,
    zone,
    race: workout?.kind === "Race",
    plannedDistanceM: workout?.miles == null ? null : workout.miles * METRES_PER_MILE,
    plannedTimeSec: workout?.minutes == null ? null : workout.minutes * 60,
    deEmphasised: item.restricted,
    notApplied: item.status === "Not applied",
    fromAppliedPlan: selectedFolder !== appliedFolder && item.workout?.planId === appliedFolder,
    paceMissSecPerMi: run?.paceMiss ?? null,
    event: workout ? {
      id: workout.id,
      category: workout.kind === "Race" ? "RACE_A" : "WORKOUT",
      day: workout.day,
      lastDay: workout.day,
      name: workout.title,
      planFolderId: workout.planId ?? null,
      planWorkoutId: workout.planId ? workout.id : null,
      description: workout.notes || null,
      distanceM: workout.miles * METRES_PER_MILE,
      distanceTargetM: workout.miles * METRES_PER_MILE,
      workoutDoc: workout.steps?.length ? { steps: readSteps(workout.steps) } : null,
    } : null,
    workout: workout?.planId ? {
      id: workout.id,
      folderId: workout.planId,
      day: 0,
      name: workout.title,
      description: workout.notes || null,
      workoutDoc: workout.steps?.length ? { steps: readSteps(workout.steps) } : null,
    } : null,
    activity: run ? {
      id: run.id,
      day: run.day,
      name: run.title,
      activityType: "Run",
      distanceM: run.miles * METRES_PER_MILE,
      movingTimeSec: run.minutes * 60,
      elapsedTimeSec: run.minutes * 60,
      race: !!run.race,
      pairedEventId: run.workoutId ?? null,
      paceSecPerMi: run.pace ?? null,
      averageHeartrate: run.heartRate ?? null,
      intervals: run.paceMiss == null ? [] : [{
        kind: "WORK",
        elapsedTimeSec: Math.max(1, Math.round((run.miles * 0.2) * (run.pace ?? 540))),
        distanceM: run.miles * METRES_PER_MILE * 0.2,
      }],
    } : null,
  };
}

function readSpan(span: Span, day: Day): CalendarReadSpan {
  const kind = span.kind === "Illness" ? "Sick" : span.kind === "Injury" ? "Injured" : span.kind;
  return {
    key: `span:${span.id}`,
    eventId: span.id,
    day,
    first: span.start,
    last: span.end,
    kind,
    name: span.note || span.kind,
    note: span.note,
    availability: span.availability,
    capSec: span.cap ? span.cap * 60 : null,
    label: `${span.kind === "Illness" ? "Sick" : span.kind === "Injury" ? "Injured" : span.kind}${span.note ? ` · ${span.note}` : ""}`,
    title: span.note || span.kind,
    dates: `${span.start} – ${span.end}`,
    canTrainSports: null,
    externalId: null,
    injuryReport: false,
    injuryResolvedOn: null,
    starts: span.start === day,
    ends: span.end === day,
    showsLabel: span.start === day || weekday(day) === 0,
  };
}

class FixtureCalendar implements CalendarBridge {
  private state: AppState | undefined;
  private selectedMonth: Day | undefined;
  private selectedFolder: string | null = null;
  private selectedKey: string | null = null;
  private dismissed = false;
  private revision = 0;
  private loading = false;
  private error: string | null = null;
  private athleteId: string | undefined;
  private publish: (() => void) | undefined;

  constructor(private readonly scenario: Scenario) {}

  accept(state: AppState) {
    if (state.athleteId !== this.athleteId) {
      this.athleteId = state.athleteId;
      this.selectedMonth = state.calendar.month;
      this.selectedFolder = state.athlete.appliedPlanId;
      this.selectedKey = null;
      this.dismissed = false;
    }
    this.state = state;
  }

  connect(publish: () => void) {
    this.publish = publish;
  }

  async refresh() {
    this.loading = this.scenario === "calendar-loading";
    if (this.scenario !== "calendar-loading") this.error = null;
    this.bump();
  }

  fail(message: string) {
    this.error = message;
    this.bump();
  }

  async showMonth(request: { month: string }) {
    this.selectedMonth = monthStart(request.month as Day);
    this.selectedKey = null;
    this.dismissed = false;
    this.bump();
  }

  async selectFolder(request: { folderId: string | null }) {
    this.selectedFolder = request.folderId || null;
    this.selectedKey = null;
    this.dismissed = true;
    this.bump();
  }

  async selectEntry(request: { key: string | null }) {
    this.selectedKey = request.key;
    this.dismissed = request.key === null;
    this.bump();
  }

  async prepareEdit(request: { entryKey: string; revision: number }) {
    return {
      kind: "storageUnavailable" as const,
      code: "MUTATIONS_UNAVAILABLE",
      message: "Calendar changes are not available yet.",
    };
  }

  async chooseMethod(request: { reference: string; revision: number; method: string }) {
    return this.prepareEdit({ entryKey: request.reference, revision: request.revision });
  }

  snapshot(): CalendarReadState | undefined {
    if (!this.state) return undefined;
    const month = this.selectedMonth ?? this.state.calendar.month;
    const projected = calendarState(this.state.athlete, this.state.today, month, this.selectedFolder ?? "none", null);
    const weeks = projected.weeks.map(week => {
      const days = week.days.map(day => ({
        day: day.day,
        inMonth: !day.outside,
        today: day.day === this.state!.today,
        entries: day.entries.map(entry => readEntry(entry, this.selectedFolder, this.state!.athlete.appliedPlanId)),
        spans: day.spans.map(span => readSpan(span, day.day)),
      }));
      return {
        start: week.start,
        days,
        plannedDistanceM: week.planned * METRES_PER_MILE,
        doneDistanceM: week.done * METRES_PER_MILE,
        planned: week.count,
        done: week.doneCount,
        missed: week.missed,
      };
    });
    const entries = weeks.flatMap(week => week.days.flatMap(day => day.entries));
    const spans = weeks.flatMap(week => week.days.flatMap(day => day.spans));
    const selected: CalendarReadSelection | null = this.selectedKey
      ? entries.find(entry => entry.key === this.selectedKey)
        ? { kind: "entry", entry: entries.find(entry => entry.key === this.selectedKey)! }
        : spans.find(span => span.key === this.selectedKey)
          ? { kind: "span", span: spans.find(span => span.key === this.selectedKey)! }
          : null
      : null;
    const defaultEntry = entries.find(entry => entry.day >= this.state!.today
      && ["PLANNED", "COMPLETED", "MISSED"].includes(entry.status));
    return {
      schemaVersion: 1,
      athleteId: this.state.athleteId,
      today: this.state.today,
      month,
      folders: this.state.athlete.plans.map(plan => ({
        id: plan.id,
        name: plan.name,
        method: plan.unknownMethod ? null : plan.request.method,
      })),
      appliedFolderId: this.state.athlete.appliedPlanId,
      selectedFolderId: this.selectedFolder,
      aligned: true,
      alignmentError: null,
      weeks,
      selection: selected,
      defaultSelection: defaultEntry ? { kind: "entry", entry: defaultEntry } : null,
      dismissed: this.dismissed,
      loading: this.loading,
      error: this.error ? { code: "LOAD_FAILED", message: this.error } : null,
      notices: this.scenario === "calendar-notice" ? [{
        code: "PLAN_SETTINGS_UNKNOWN",
        message: "Plan settings are unavailable; live calendar entries are still shown.",
      }] : [],
      timeOffSpans: this.state.athlete.spans.map(span => readSpan(span, span.start)),
      revision: this.revision,
      readRevision: { selectionEpoch: 0, monthRequest: this.revision, folderRequest: this.revision, sourceRevision: this.revision },
    };
  }

  private bump() {
    this.revision++;
    this.publish?.();
  }
}

const readMembers = new Set<keyof Services>([
  "subscribe", "refresh", "recover", "showMonth", "selectFolder", "selectEntry",
]);

export function createFixtureServices(scenario: Scenario = "default"): Services {
  const stub = new StubServices(scenario);
  const calendar = new FixtureCalendar(scenario);
  let revision = 0;
  let generation = 1;
  let listener: ((snapshot: SessionSnapshotV1) => void) | undefined;
  const snapshot = (): SessionSnapshotV1 => ({
    generation,
    revision: ++revision,
    state: undefined,
    calendar: calendar.snapshot(),
  });
  const snapshotWithState = (): SessionSnapshotV1 => {
    const state = capture;
    const current = snapshot();
    return {
      ...current,
      state,
      timeOff: current.calendar && state
        ? fixtureTimeOffSnapshot(current.calendar, state.athlete.spans, state.athlete.recovery, state.today)
        : undefined,
    };
  };
  let capture: AppState | undefined;
  const bridge: SessionBridge = {
    subscribe(next) {
      listener = next;
      calendar.connect(() => next(snapshotWithState()));
      return stub.subscribe((event: AppEvent) => {
        if (event.type === "state") {
          capture = event.state;
          calendar.accept(event.state);
          next(snapshotWithState());
        } else if (event.type === "failure") {
          next(snapshotWithState());
        }
      });
    },
    async snapshot() {
      return snapshotWithState();
    },
    recover(request) {
      return stub.recover(request);
    },
  };
  const refreshBase = async () => {
    try {
      await stub.refresh();
      await calendar.refresh();
    } catch (error) {
      const message = (error as Error).message;
      calendar.fail(message);
      listener?.(snapshotWithState());
      throw error;
    }
  };
  const adapter = new AdapterServices(bridge, [refreshBase], { calendar });
  return new Proxy(adapter, {
    get(target, property, receiver) {
      if (typeof property === "string" && readMembers.has(property as keyof Services)) {
        const value = Reflect.get(target, property, receiver) as unknown;
        return typeof value === "function" ? value.bind(target) : value;
      }
      const value = Reflect.get(stub, property, stub) as unknown;
      return typeof value === "function" ? value.bind(stub) : value;
    },
  }) as Services;
}
