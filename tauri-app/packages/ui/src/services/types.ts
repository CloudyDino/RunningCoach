import type { Day } from "../dates";

// The boundary between the screens and what replaces Kotlin's holders. Screens render the holder states pushed through
// `subscribe` and send intents, all asynchronous, so a Tauri `invoke` backend can replace the stub without screen rewrites.

export type Tab = "Dashboard" | "Calendar" | "Plan" | "Suggestions" | "Settings";
export type Units = "Miles" | "Kilometres";
export type Theme = "Match system" | "Light" | "Dark";
export type FormDisplay = "Follow intervals.icu" | "Percent of fitness" | "Absolute";
export type Scenario = "default" | "sign-in" | "loading" | "empty" | "error" | "pending" | "locked" | "no-plan"
  | "calendar-loading" | "calendar-notice";
export interface Preferences { units: Units; theme: Theme; form: FormDisplay; ceiling: number }
export interface DisplayPreferencePatch { units?: Units; theme?: Theme; form?: FormDisplay }
export interface CeilingEdit { amount: number | null; unit: "metres" | "seconds" }
export interface SettingsSnapshot {
  display: { units: Units; theme: Theme; formDisplay: FormDisplay };
  effectiveForm: { percent: boolean | null; source: "owner-profile" | "missing" | "error" };
  ceiling: { amountMeters: number | null; amountSeconds: number | null; editable: false; reason: string };
}
export interface Athlete { id: string; name: string }
export interface Connection { method: "OAuth" | "API key"; ownerId: string; remember: boolean }
export interface AuthState {
  starting: boolean;
  saving: boolean;
  replacingKey: boolean;
  loggingOut: boolean;
  oauthConnecting?: boolean;
  oauth?: boolean;
  oauthRevokeWarning?: string;
  ownerId: string;
  remember: boolean;
  error?: string;
  keyError?: string;
  keyReplaced: boolean;
  canLogoutKeep?: boolean;
}

export type Zone = "Easy" | "Marathon" | "Sub-threshold" | "Threshold" | "Interval" | "Repetition" | "Rest" | "Strides";
export interface Step {
  label: string; zone: Zone; miles?: number; km?: number; seconds?: number; pace?: [number, number]; reps?: number; steps?: Step[];
}
export type WorkoutKind = "Easy" | "Long" | "Threshold" | "Intervals" | "Race" | "Strength";
export interface Workout {
  id: string; day: Day; title: string; kind: WorkoutKind; miles: number; minutes: number;
  notes: string; planId?: string; deviation?: string; steps?: Step[]; distanceMissing?: boolean;
}
export interface Run {
  id: string; day: Day; title: string; miles: number; minutes: number; hard: boolean; race?: boolean; workoutId?: string;
  /** Moving pace, s/mi. */
  pace?: number; heartRate?: number;
  distanceMissing?: boolean;
  /** Canonical elapsed and moving duration, in seconds. */
  elapsedSeconds?: number | null; movingSeconds?: number | null;
  /** How far the work ran from its target band, s/mi; negative is fast. */
  paceMiss?: number;
}

/** One actual or upstream-projected Fitness sample. */
export interface FitnessDay {
  day: Day; fitness: number; fatigue: number; projected: boolean;
  /** Absolute server Form, its selected display value, and the clamped plot value. */
  formRaw?: number | null; formDisplay?: number | null; formPlot?: number | null;
  /** Legacy fixture name for the selected display value. */
  form: number;
}
/** Kotlin's fitness card state: Form shown as a percent of fitness or absolute, and intervals.icu's zones (lowest first). */
export interface FitnessState {
  points: FitnessDay[]; percent: boolean;
  /** Zone names, lowest first, and the floor of each zone after the first. */
  zones: string[]; floors: number[];
  current?: FitnessDay & { zone: string };
}
export interface ReadinessMetric {
  label: string; value: string; start: number; end: number; marker?: number; worse: boolean; trend: number[];
  format: "hrv" | "restingHr" | "sleep";
}
export interface Readiness { verdict: "Ready" | "Easier" | "Unknown"; title: string; detail: string; rows: ReadinessMetric[] }
export interface DistanceWeek {
  start: Day; easy: number; quality: number; unplanned: number; splitKnown: boolean;
}
export type Phase = "Base" | "Build" | "Peak" | "Taper";
/** The Dashboard's season strip, as Kotlin's Season. */
export interface SeasonState {
  planName: string; start: Day; weeksLeft: number;
  weeks: { phase: Phase; race: boolean; down: boolean }[];
  /** The current week's index, and its "you · wk 2" marker. */
  current?: number; marker?: string;
  spans: { text: string; first: number; last: number }[];
  /** "Week 2 of 16 · build", "Starts Mon 14 Dec" or "Plan finished". */
  position: string;
  /** "Spring Half, week 2 of 16", the page heading's detail. */
  headerDetail?: string;
  race?: {
    date: Day; distance?: string | null; goal?: string | null;
    distanceM?: number | null; goalSeconds?: number | null;
  } | null; daysToGo?: number | null;
}
export type DashboardReadStatus = "idle" | "loading" | "ready" | "error";
export interface DashboardReadStateStatus {
  state: DashboardReadStatus; loading: boolean; error: string | null; loadedAt: number | null;
}
export interface DashboardAnalysisState {
  state: DashboardReadStatus; loading: boolean; error: string | null;
  rows: { title: string; detail: string }[];
  /** The displayed actionable rows and the independently counted writable suggestions. */
  count: number; writableCount: number;
}
/** Kotlin DashboardState. */
export interface DashboardState {
  season?: SeasonState | null;
  week: {
    start: Day; miles: number; runs: number; lastWeek: number; average: number; recentRuns: number;
    /** This week's plan: its run count, how many are done and the distance still to go. */
    planned?: { runs: number; done: number; toGo: number; miles: number };
  };
  history: DistanceWeek[];
  /** The plan's next weeks after this one, drawn outlined. */
  ahead: { start: Day; miles: number }[];
  /** All planned workouts today, and true rest rows for every day in the next seven. */
  today: Workout[]; next?: Workout; upcoming: { day: Day; workouts: Workout[] }[];
  planApplied: boolean; calendarWorkouts: number;
  readiness: Readiness | null;
  fitness: FitnessState | null;
  /** Canonical explicit states, while `suggestions` remains the fixture-compatible projection. */
  read: DashboardReadStateStatus;
  analysis: DashboardAnalysisState;
  suggestions: { rows: { title: string; detail: string }[]; count: number; writableCount?: number };
  runs: Run[];
  paces: {
    vdot: number | null;
    rows: { label: string; zone: Zone; pace: [number, number] | null }[];
    estimated?: boolean; projected?: boolean; startDate?: Day | null; beforeStart?: boolean;
  } | null;
  planUnavailable?: boolean; noPlanApplied?: boolean; localRecordMissing?: boolean;
  ceiling?: number | null; loadedAt?: number | null;
}
export interface DashboardEntryV1 {
  date: Day; title: string; status: string; kind: "EASY" | "LONG" | "QUALITY" | "RACE"; zone: string | null; race: boolean;
  plannedDistanceM: number | null; plannedTimeSec: number | null;
  elapsedTimeSec: number | null; movingTimeSec: number | null;
  paceSecPerKm: number | null; paceSecPerMi: number | null;
  workoutId: string | null; eventId: string | null; activityId: string | null;
  fromAppliedPlan: boolean;
  steps: DashboardWorkoutStepV1[];
}
export interface DashboardWorkoutStepV1 {
  label: string; zone: string; durationSec: number | null; distanceM: number | null; distanceUnit: string | null;
  paceSecPerMi: [number, number] | null; intensity: string; reps: number | null; steps: DashboardWorkoutStepV1[] | null;
}
export interface DashboardFitnessDayV1 {
  date: Day; fitness: number; fatigue: number;
  formRaw: number | null; formDisplay: number | null; formPlot: number | null;
  zone: "TRANSITION" | "FRESH" | "GREY" | "OPTIMAL" | "HIGH_RISK" | null; projected: boolean;
}
export interface DashboardFitnessV1 {
  schemaVersion: number; today: Day; current: Day | null; formAsPercent: boolean;
  dashProjected: boolean; days: DashboardFitnessDayV1[];
}
export interface DashboardReadinessV1 {
  schemaVersion: number; verdict: "Ready" | "Easier" | "Unknown"; title: string; detail: string;
  rows: {
    title: string; value: string; bandStart: number; bandEnd: number; marker: number | null;
    worse: boolean; trend: number[];
  }[];
}
export interface DashboardSeasonV1 {
  schemaVersion: number;
  season: {
    planName: string; start: Day;
    weeks: { phase: Phase; race: boolean; down: boolean; past: boolean }[];
    current: number | null; weekNumber: number | null; fullWeeks: number;
    race: { date: Day; distanceM: number | null; goalSec: number | null } | null;
    daysToGo: number | null; weeksLeft: number;
  };
  spans: { text: string; first: number; last: number }[]; marker: string | null; position: string;
}
/** Exact versioned JSON shape published by the Dashboard Rust projection. */
export interface DashboardReadDTO {
  schemaVersion: number; athleteId: string; loading: boolean; error: string | null; today: Day | null;
  recent: {
    id: string; date: Day; name: string; distanceM: number | null;
    elapsedTimeSec: number | null; movingTimeSec: number | null;
    movingPaceSecPerKm: number | null; movingPaceSecPerMi: number | null; averageHeartrate: number | null;
  }[];
  weeks: {
    start: string; distanceM: number; movingTimeSec: number; runCount: number;
    easyDistanceM: number | null; hardDistanceM: number | null; unplannedDistanceM: number | null;
  }[];
  readiness: DashboardReadinessV1 | null; fitness: DashboardFitnessV1 | null;
  plan: {
    planId: string | null; planName: string | null; thisWeek: DashboardEntryV1[]; today: DashboardEntryV1[];
    upcoming: DashboardEntryV1[]; plannedWeeks: { start: Day; distanceM: number }[];
    paceCard: {
      vdot: number | null;
      rows: { zone: string; label: string; fastSecPerMi: number; slowSecPerMi: number }[];
    };
    activeSpan: { kind: string; first: Day; last: Day; name: string } | null;
    planWeek: string | null; season: DashboardSeasonV1 | null;
    pacesEstimated: boolean; pacesProjected: boolean; pacesStartDate: Day | null; pacesBeforeStart: boolean;
  } | null;
  planUnavailable: boolean; noPlanApplied: boolean; ceilingM: number | null; loadedAt: string | null;
  localRecordMissing: boolean;
  effectiveForm: {
    schemaVersion: number; display: "FOLLOW_INTERVALS" | "PERCENT_OF_FITNESS" | "ABSOLUTE";
    formAsPercent: boolean; ownerReadFailed: boolean;
  };
  /** Added only by a composed 02 summary contribution; rows never replace the writable count. */
  analysis?: DashboardAnalysisState;
}
/** A holder's state while it reads: Kotlin's loading flag and read failure beside its last value. */
export interface Loadable<T> { loading: boolean; error?: string; value?: T }

export type SpanKind = "Away" | "Holiday" | "Injury" | "Illness";
export type Availability = "Normal" | "Limited" | "Unavailable";
export interface SpanInput { start: Day; end: Day; kind: SpanKind; availability: Availability; cap: number; note: string; ongoing?: boolean }
export interface Span extends SpanInput { id: string; checkedRowRef?: string; resolved?: boolean; description?: string }
export type SpanEditorCategory = "SICK" | "INJURED" | "HOLIDAY";
export type SpanEditorAvailability = "NORMAL" | "LIMITED" | "UNAVAILABLE";
export interface SpanFields {
  category: SpanEditorCategory;
  first: Day;
  last: Day;
  availability: SpanEditorAvailability;
  capSec?: number;
  name: string;
  note?: string;
}
export type SpanEditorTarget =
  | { kind: "new"; category: SpanEditorCategory; first: Day; last: Day }
  | { kind: "existing"; checkedRowRef: string };
export type SpanEditorAction = "create" | "report" | "edit" | "delete" | "resolve";
export interface SpanEditorTicket {
  ticketRef: string;
  fields: SpanFields | null;
  allowedActions: SpanEditorAction[];
  createReportIntentRef: string | null;
  checkedRowRef: string | null;
  refusal: { code: string; reason: string } | null;
}
export type SpanSaveOperation =
  | { kind: "create" | "report"; intentRef: string; fields: SpanFields }
  | { kind: "edit"; checkedRowRef: string; fields: SpanFields };
export interface SpanWriteSnapshot {
  eventId: string;
  category: SpanEditorCategory;
  first: Day;
  last: Day;
  availability: SpanEditorAvailability;
  capSec: number | null;
  name: string;
  note: string | null;
  externalId: string | null;
}
export type SpanWriteResult =
  | { kind: "saved"; span: SpanWriteSnapshot }
  | { kind: "alreadyThere" }
  | { kind: "changed"; fresh: SpanWriteSnapshot }
  | { kind: "stale"; message: string; fresh: SpanWriteSnapshot | null }
  | { kind: "gone" }
  | { kind: "removed" }
  | { kind: "unconfirmed"; message: string; span: SpanWriteSnapshot | null; pendingId: string | null; externalId: string | null }
  | { kind: "notThere" }
  | { kind: "notWritable" | "refused"; reason: string }
  | { kind: "failed"; message: string }
  | { kind: "busy" };
export type TimeOffRecovery =
  | { kind: "none" }
  | { kind: "pending" | "confirmedMissing"; pendingId: string; allowed: ("checkAgain" | "release")[] }
  | { kind: "stale"; message: string }
  | { kind: "removed" };
export type TimeOffInjuryReport =
  | { kind: "none" }
  | { kind: "active" }
  | { kind: "resolved"; resolvedOn: Day };
export interface TimeOffSpan {
  kind: string;
  first: Day;
  last: Day;
  name: string;
  note: string | null;
  availability: string;
  capSec: number | null;
  canTrainSports: string[] | null;
  injuryReport: TimeOffInjuryReport;
}
/** Calendar-backed Settings row. The checked ref, never a raw event ID, authorizes an edit. */
export interface TimeOffRow {
  checkedRowRef: string;
  span: TimeOffSpan;
  recovery: TimeOffRecovery;
}
export interface TimeOffSnapshot {
  today: Day;
  groups: { current: TimeOffRow[]; recent: TimeOffRow[]; older: TimeOffRow[] };
  showOlder: boolean;
  readError?: string;
}
/** Last committed TimeOffHolder snapshot beside its grouped calendar rows. */
export interface TimeOffState {
  today: Day | null;
  current: TimeOffRow[];
  recent: TimeOffRow[];
  older: TimeOffRow[];
  showOlder: boolean;
  readError?: string;
}

export type EntryStatus = "Done" | "Missed" | "Planned" | "Not applied" | "Not in the plan";
/** One chip on the calendar, as Kotlin CalendarState's day entries. */
export interface CalendarEntry {
  key: string; day: Day; title: string; kind: WorkoutKind; workout?: Workout; run?: Run; status: EntryStatus;
  /** Planned for today or later, so Move to… and Delete apply (Kotlin `movable`). */
  movable: boolean;
  /** Its plan's method is unknown, so it can't be moved or deleted. */
  methodUnknown: boolean;
  /** On a day an injury or illness keeps from training. */
  restricted: boolean;
  /** The dates Move to… accepts. */
  moveRange?: { first: Day; last: Day };
}
export interface CalendarDay { day: Day; outside: boolean; entries: CalendarEntry[]; spans: Span[] }
export interface CalendarWeek { start: Day; days: CalendarDay[]; planned: number; done: number; count: number; doneCount: number; missed: number }
export interface CalendarReadFolder { id: string; name: string; method: string | null }
export interface CalendarReadFailure { code: string; message: string }
export interface CalendarReadNotice { code: string; message: string }
export interface CalendarReadRevision {
  selectionEpoch: number; monthRequest: number; folderRequest: number; sourceRevision: number;
}
export interface CalendarReadWorkoutStep {
  label: string | null; zone: string | null; durationSec: number | null; distanceM: number | null;
  distanceUnit: string | null; pace: [number, number] | null; intensity: string;
}
export interface CalendarReadEvent {
  id: string; category: string; day: Day; lastDay: Day; name: string;
  planFolderId: string | null; planWorkoutId: string | null; description: string | null;
  distanceM: number | null; distanceTargetM: number | null;
  workoutDoc: { steps: CalendarReadWorkoutStep[] } | null;
}
export interface CalendarReadWorkout {
  id: string; folderId: string; day: number; name: string; description: string | null;
  workoutDoc: { steps: CalendarReadWorkoutStep[] } | null;
}
export interface CalendarReadActivity {
  id: string; day: string; name: string | null; activityType: string | null; distanceM: number | null;
  movingTimeSec: number | null; elapsedTimeSec: number | null; race: boolean;
  pairedEventId: string | null; paceSecPerMi: number | null; averageHeartrate: number | null;
  intervals: { kind: string; elapsedTimeSec: number; distanceM: number }[];
}
export interface CalendarReadEntry {
  key: string | null; day: Day; title: string; status: string; zone: string | null; race: boolean;
  plannedDistanceM: number | null; plannedTimeSec: number | null; deEmphasised: boolean; notApplied: boolean;
  fromAppliedPlan: boolean; paceMissSecPerMi: number | null; event: CalendarReadEvent | null;
  workout: CalendarReadWorkout | null; activity: CalendarReadActivity | null;
}
export interface CalendarReadSpan {
  key: string; eventId: string; day: Day; first: Day; last: Day; kind: string; name: string;
  note: string | null; availability: string; capSec: number | null; label: string; title: string; dates: string;
  canTrainSports: string[] | null; externalId: string | null; injuryReport: boolean; injuryResolvedOn: Day | null;
  starts: boolean; ends: boolean; showsLabel: boolean;
}
export type CalendarReadSelection =
  | { kind: "entry"; entry: CalendarReadEntry }
  | { kind: "span"; span: CalendarReadSpan };
export interface CalendarReadDay {
  day: Day; inMonth: boolean; today: boolean; entries: CalendarReadEntry[]; spans: CalendarReadSpan[];
}
export interface CalendarReadWeek {
  start: Day; days: CalendarReadDay[]; plannedDistanceM: number; doneDistanceM: number;
  planned: number; done: number; missed: number;
}
export interface CalendarReadState {
  schemaVersion: number; athleteId: string | null; today: Day | null; month: Day | null; folders: CalendarReadFolder[];
  appliedFolderId: string | null; selectedFolderId: string | null; aligned: boolean; alignmentError: string | null;
  weeks: CalendarReadWeek[]; selection: CalendarReadSelection | null; defaultSelection: CalendarReadSelection | null;
  dismissed: boolean; loading: boolean; error: CalendarReadFailure | null; notices: CalendarReadNotice[];
  /** Fixture-only wider span read used by Settings; production B2 emits a separate TimeOffSnapshot. */
  timeOffSpans?: CalendarReadSpan[];
  revision: number; readRevision: CalendarReadRevision; editCapability?: CalendarEditCapability | null;
}
export type CalendarEditCapability =
  | { kind: "loading" }
  | { kind: "ready"; reference: string; method: string | null }
  | { kind: "needsMethod"; reference: string; methods: string[] }
  | { kind: "missingPlanContext"; code: string; message: string }
  | { kind: "storageUnavailable"; code: string; message: string };
/** Kotlin CalendarState: the month shown, the plan folder picked, its weeks and the selected entry. */
export interface CalendarState {
  month: Day; folderId: string; archived: boolean; weeks: CalendarWeek[]; selected?: CalendarEntry;
  folders?: CalendarReadFolder[]; appliedFolderId?: string | null; selectedFolderId?: string | null;
  loading?: boolean; error?: string; notices?: CalendarReadNotice[];
  read?: CalendarReadState;
}
export interface WeekVolume { week: Day; before: number; after: number }
export interface MoveReview {
  workout: Workout; target: Day; swap?: Workout; warnings: string[]; volumes: WeekVolume[];
  /** A calendar workout's warnings only warn (Kotlin LOOSE_WARNINGS_NOTE); a plan's need an accepted deviation. */
  loose: boolean;
}
export interface DeleteReview { workout: Workout; volume?: WeekVolume; problems: string[] }

export type PlanType = "Race" | "Base building" | "Maintenance" | "Post-race recovery";
export type Method = "Daniels" | "Norwegian Singles";
export interface RaceResult { day: Day; distance: string; time: string }
export interface PlanRequest {
  name: string; type: PlanType; method: Method; start: Day; race: Day; raceDistance: string; goal: string;
  weeks: number; runs: number; days: number[]; longDay: number; startVolume: number; peakVolume: number;
  downWeeks: number[]; hardEfforts: string[]; raceResult?: RaceResult;
  postRaceDate?: Day;
}
export interface PlanWeek { start: Day; volume: number; miles: number; workouts: Workout[]; phase: string; away: boolean; down: boolean }
export interface PlanPreview { request: PlanRequest; name: string; weeks: PlanWeek[]; fitness: FitnessState }
export interface Plan extends PlanPreview { id: string; unknownMethod?: boolean }
/** The New plan form as typed, volumes in the display units (Kotlin GeneratorState's inputs). */
export interface PlanDraft {
  name: string; type: PlanType; method: Method; start: string; race: string; raceDistance: string; goal: string;
  weeks: string; runs: number; days: number[]; longDay: number; startVolume: string; peakVolume: string;
  downEvery: number | null; hardEfforts: string[]; raceResult?: RaceResult; postRaceDate: string;
  /** Rust holder revision carried with each draft edit. */
  revision?: number;
  selectionEpoch?: number;
}
export type PlanField = "start" | "race" | "runs" | "longDay" | "goal" | "volume" | "anchor" | "weeks";
/** A generated plan with what Kotlin's preview shows beside it: its VDOT, notices, checks and each workout's load. */
export interface GeneratorPreview extends PlanPreview {
  vdot: number; notices: string[]; checks: { passed: number; total: number }; loads: Record<string, number>;
}
export interface PlanReceipt { applied: boolean; written: number; removedFrom?: Day }
/** Kotlin SharedGeneratorHolder's GeneratorState, the parts the page shows. */
export interface GeneratorState {
  draft: PlanDraft; errors: Partial<Record<PlanField, string>>;
  /** The fitness anchor: a race result, a hard effort, or the athlete's easy runs, with its VDOT. */
  anchor: {
    source: "race" | "effort" | "easy" | "none"; vdot?: number; typicalEasyPace?: number;
    projected?: boolean; label?: string;
  };
  /** How many weeks of history the generator reads. */
  historyWeeks: number;
  draftRevision: number;
  selectionEpoch: number;
  loading?: boolean;
  checklist?: { label: string; value?: string; need: string; done: boolean }[];
  blockedReason?: string;
  calendarNote?: string;
  /** The method's volume display unit; Singles is minutes while Daniels follows preferences. */
  volumeUnit: "mi" | "km" | "min";
  /** Read-only batch 1a never enables mutating plan routes. Fixture scenarios opt in. */
  writesAvailable?: boolean;
  preview: { status: "waiting" | "building" | "ready" | "error"; value?: GeneratorPreview; error?: string };
}
export interface PlanDraftEdit {
  revision: number;
  selectionEpoch: number;
  draft: PlanDraft;
}
/** Kotlin ReplaceRead: what Create and apply adds and replaces. */
export interface ReplaceReview { name: string; added: number; first?: Day; last?: Day; replaced: Workout[]; appliedName?: string }

export interface RealignProposal {
  /** Applying passes this back, so exactly the previewed proposal is written. */
  token: string; planId: string; from: Day; race?: Day;
  weeks: PlanWeek[]; before: (PlanWeek | undefined)[];
  peakNow: number; peakNext: number; replaced: number;
  changes: { week: PlanWeek; before?: PlanWeek }[];
}
/** Kotlin RealignState: whether the card is open, and for which suggestion. */
export interface RealignState { open: boolean; suggestionId?: string }

export type Group = "Calendar workouts" | "Volume" | "Long run" | "Quality" | "For information";
export interface Suggestion {
  id: string; title: string; reason: string; group: Group; workoutId?: string; target?: Day;
  action?: "move" | "ease" | "shorten" | "realign";
  status: "Open" | "Accepted" | "Rejected"; receipt?: string;
}
export interface SuggestionReview { suggestion: Suggestion; changes: { before: Workout; after: Workout }[] }
export type SuggestionFilter = Group | "To review" | "Away" | "Receipts";
/** Kotlin SuggestionsState: the filter, the open suggestions by group, away periods, receipts and the realign suggestion. */
export interface SuggestionsState {
  filter: SuggestionFilter; planId?: string;
  groups: { group: Group; items: Suggestion[] }[];
  /** Open suggestions to act on (the navigation's count), and those plus away periods (the To review filter's). */
  actionable: number; toReview: number; history: Suggestion[];
  away: { span: Span; workouts: Workout[] }[];
  injury?: Span; realign?: Suggestion; analysedAt?: number;
}

export type RecoveryKind = "Calendar" | "Plan" | "Suggestions";
export type RecoveryAction = "check" | "sendAgain" | "release";
export interface RecoveryChallenge {
  step: string;
  fingerprint: string;
  warning: string;
}
export interface RecoveryReceipt {
  pendingId: string;
  action: RecoveryAction;
  revision: number;
  challenge?: RecoveryChallenge;
}
export interface RecoverRequest {
  pendingId: string;
  action: RecoveryAction;
  attestation?: { confirmed: true; challenge?: RecoveryChallenge };
}
export interface Recovery { pendingId: string; kind: RecoveryKind; message: string }
export interface LockState { reason: string }
export interface AthleteState {
  workouts: Workout[]; spans: Span[]; plans: Plan[]; appliedPlanId: string | null;
  suggestions: Suggestion[]; runs: Run[]; threshold: number; recovery: Recovery[];
}
export interface AppState {
  connection: Connection | null; athletes: Athlete[]; athleteId: string; preferences: Preferences;
  settings?: SettingsSnapshot;
  auth: AuthState;
  /** Tabs with real state in the current migration build; omitted means the fixture has the full shell. */
  availableTabs?: Tab[];
  athlete: AthleteState; lock: LockState | null; updatedAt: number | null;
  /** The athlete's today (Kotlin AthleteClock). */
  today: Day;
  dashboard: Loadable<DashboardState>;
  calendar: CalendarState;
  generator: GeneratorState;
  suggestions: SuggestionsState;
  realign: RealignState;
  timeOff: TimeOffState;
}
export type ServiceErrorCode = "UNAVAILABLE" | "CANCELLED" | "REJECTED" | "SESSION_CLOSED" | "SERVICE_ERROR";
export interface ServiceFailure {
  code: ServiceErrorCode;
  member: keyof Services;
  message: string;
}
export interface Unavailable extends ServiceFailure {
  code: "UNAVAILABLE";
}
export type AppEvent =
  | { type: "loading" }
  | { type: "state"; state: AppState }
  | { type: "calendar"; calendar: CalendarReadState }
  | { type: "failure"; failure: ServiceFailure };
export interface Services {
  subscribe(listener: (event: AppEvent) => void): () => void;
  refresh(): Promise<void>;
  signIn(method: Connection["method"], remember: boolean, ownerId?: string, key?: string, signal?: AbortSignal): Promise<void>;
  logOut(clear: boolean): Promise<void>;
  replaceKey(key: string): Promise<void>;
  setRememberCredentials(remember: boolean): Promise<void>;
  selectAthlete(id: string): Promise<void>;
  lookupAthlete(id: string): Promise<Athlete>;
  addAthlete(athlete: Athlete): Promise<void>;
  removeAthlete(id: string): Promise<void>;
  setPreferences(patch: DisplayPreferencePatch): Promise<void>;
  setCeiling(edit: CeilingEdit): Promise<void>;

  showMonth(month: Day): Promise<void>;
  selectFolder(id: string): Promise<void>;
  selectEntry(key: string | null): Promise<void>;
  prepareCalendarEdit(entryKey: string, revision: number): Promise<CalendarEditCapability>;
  chooseCalendarMethod(reference: string, revision: number, method: string): Promise<CalendarEditCapability>;
  checkMove(workoutId: string, target: Day): Promise<MoveReview>;
  moveWorkout(review: MoveReview, deviation?: string): Promise<void>;
  checkDelete(workoutId: string): Promise<DeleteReview>;
  deleteWorkout(id: string): Promise<void>;
  openSpanEditor(target: SpanEditorTarget): Promise<SpanEditorTicket>;
  saveSpan(operation: SpanSaveOperation): Promise<SpanWriteResult>;
  deleteSpan(checkedRowRef: string): Promise<SpanWriteResult>;
  resolveSpan(checkedRowRef: string, end: Day): Promise<SpanWriteResult>;

  updateDraft(edit: PlanDraftEdit): Promise<void>;
  addRaceResult(result: RaceResult): Promise<void>;
  reviewReplace(): Promise<ReplaceReview>;
  createPlan(apply: boolean): Promise<PlanReceipt>;
  updateGoal(id: string, goal: string): Promise<void>;

  openRealign(): Promise<void>;
  closeRealign(): Promise<void>;
  previewRealign(planId: string, race?: Day): Promise<RealignProposal>;
  realign(token: string): Promise<number>;

  setFilter(filter: SuggestionFilter): Promise<void>;
  selectSuggestionsPlan(id: string): Promise<void>;
  analyse(): Promise<void>;
  reviewSuggestion(id: string): Promise<SuggestionReview>;
  decideSuggestion(id: string, accept: boolean, review?: SuggestionReview): Promise<void>;
  applyAway(id: string): Promise<void>;
  /** A threshold pace typed as m:ss per display unit. */
  setThreshold(pace: string): Promise<void>;

  recover(request: RecoverRequest): Promise<RecoveryReceipt | void>;
}
