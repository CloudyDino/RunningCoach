import type { Day } from "../dates";
import type { Step, Zone } from "./steps";

export type Tab = "Dashboard" | "Calendar" | "Plan" | "Suggestions" | "Settings";
export type Units = "Miles" | "Kilometres";
export type Theme = "Match system" | "Light" | "Dark";
export type FormDisplay = "Follow intervals.icu" | "Percent of fitness" | "Absolute";
export type Scenario = "default" | "sign-in" | "loading" | "empty" | "error" | "pending" | "locked" | "no-plan";
export interface Preferences { units: Units; theme: Theme; form: FormDisplay; ceiling: number }
export interface Athlete { id: string; name: string }
export interface Connection { method: "OAuth" | "API key"; ownerId: string; remember: boolean }
export type WorkoutKind = "Easy" | "Long" | "Threshold" | "Intervals" | "Race" | "Strength";
export interface Workout {
  id: string; day: Day; title: string; kind: WorkoutKind; miles: number; minutes: number;
  notes: string; planId?: string; deviation?: string; steps?: Step[];
}
export interface Run {
  id: string; day: Day; title: string; miles: number; minutes: number; hard: boolean; race?: boolean; workoutId?: string;
  /** Moving pace, s/mi. */
  pace?: number; heartRate?: number;
}
export interface FitnessPoint { day: Day; fitness: number; fatigue: number; projected?: boolean }
export interface ReadinessMetric {
  label: string; value: string; start: number; end: number; marker?: number; worse: boolean; trend: number[];
  format: "hrv" | "restingHr" | "sleep";
}
export interface Readiness { verdict: "Ready" | "Easier" | "Unknown"; detail: string; rows: ReadinessMetric[] }
export interface DistanceWeek { start: Day; easy: number; quality: number; unplanned: number }
export interface DashboardState {
  runs: Run[]; fitness: FitnessPoint[]; readiness: Readiness | null; weeklyDistance: DistanceWeek[];
  upcoming: Workout[]; race?: Workout;
  paces: { vdot: number; rows: { label: string; zone: Zone; pace: [number, number] }[] } | null;
}
export type SpanKind = "Away" | "Holiday" | "Injury" | "Illness";
export type Availability = "Normal" | "Limited" | "Unavailable";
export interface SpanInput { start: Day; end: Day; kind: SpanKind; availability: Availability; cap: number; note: string; ongoing?: boolean }
export interface Span extends SpanInput { id: string; resolved?: boolean; description?: string }
export type PlanType = "Race" | "Base building" | "Maintenance" | "Post-race recovery";
export type Method = "Daniels" | "Norwegian Singles";
export interface PlanRequest {
  name: string; type: PlanType; method: Method; start: Day; race: Day; raceDistance: string; goal: string;
  weeks: number; runs: number; days: number[]; longDay: number; startVolume: number; peakVolume: number;
  downWeeks: number[]; hardEfforts: string[]; raceResult?: { day: Day; distance: string; time: string };
  postRaceDate?: Day;
}
export interface PlanWeek { start: Day; miles: number; workouts: Workout[]; phase: string; away: boolean; down: boolean }
export interface PlanPreview { request: PlanRequest; name: string; weeks: PlanWeek[]; fitness: FitnessPoint[] }
export interface Plan extends PlanPreview { id: string; unknownMethod?: boolean }
export type Group = "Calendar workouts" | "Volume" | "Long run" | "Quality" | "For information";
export interface Suggestion {
  id: string; title: string; reason: string; group: Group; workoutId?: string; target?: Day;
  action?: "move" | "ease" | "shorten";
  status: "Open" | "Accepted" | "Rejected"; receipt?: string;
}
export interface SuggestionReview { suggestion: Suggestion; changes: { before: Workout; after: Workout }[] }
export type RecoveryKind = "Calendar" | "Plan" | "Suggestions";
export interface Recovery { kind: RecoveryKind; message: string }
export interface LockState { reason: string }
export interface AthleteState {
  workouts: Workout[]; spans: Span[]; plans: Plan[]; appliedPlanId: string | null;
  suggestions: Suggestion[]; runs: Run[]; threshold: number; recovery: Recovery[];
}
export interface AppState {
  connection: Connection | null; athletes: Athlete[]; athleteId: string; preferences: Preferences;
  athlete: AthleteState; lock: LockState | null; updatedAt: number | null;
}
export interface MoveReview { workout: Workout; target: Day; swap?: Workout; warnings: string[] }
export type AppEvent = { type: "loading" } | { type: "state"; state: AppState };
export interface Services {
  subscribe(listener: (event: AppEvent) => void): () => void;
  refresh(): Promise<void>;
  signIn(method: Connection["method"], remember: boolean, ownerId?: string, key?: string, signal?: AbortSignal): Promise<void>;
  logOut(clear: boolean): Promise<void>;
  replaceKey(key: string): Promise<void>;
  selectAthlete(id: string): Promise<void>;
  lookupAthlete(id: string): Promise<Athlete>;
  addAthlete(athlete: Athlete): Promise<void>;
  removeAthlete(id: string): Promise<void>;
  setPreferences(patch: Partial<Preferences>): Promise<void>;
  dashboard(): DashboardState;
  reviewMove(workoutId: string, target: Day): MoveReview;
  moveWorkout(review: MoveReview, deviation?: string): Promise<void>;
  saveWorkout(workout: Workout): Promise<void>;
  deleteWorkout(id: string): Promise<Workout>;
  restoreWorkout(workout: Workout): Promise<void>;
  saveSpan(span: SpanInput, id?: string): Promise<void>;
  deleteSpan(id: string): Promise<void>;
  resolveSpan(id: string, end: Day): Promise<void>;
  buildPlan(request: PlanRequest): Promise<PlanPreview>;
  createPlan(preview: PlanPreview, apply: boolean): Promise<string>;
  applyPlan(id: string): Promise<void>;
  updateGoal(id: string, goal: string): Promise<void>;
  realign(id: string, race?: Day): Promise<void>;
  applyAway(id: string): Promise<void>;
  analyse(): Promise<void>;
  reviewSuggestion(id: string): SuggestionReview;
  decideSuggestion(id: string, accept: boolean, review?: SuggestionReview): Promise<void>;
  setThreshold(value: number): Promise<void>;
  recover(kind: RecoveryKind, action: "check" | "release"): Promise<void>;
  releaseLock(): Promise<void>;
}
