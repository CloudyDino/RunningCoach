import { addDays, daysBetween, monthStart, weekStart } from "../dates";
import type { Day } from "../dates";
import { unitLabel } from "../format";
import { UnavailableError } from "./adapter";
import { affectedBy, FIXTURE_TODAY, defaults, fixtureAthlete, fixtureFitness, fixtureSuggestions, followsPercent, makePreview, roster } from "./fixtures";
import { anchorOf, checkRaceResult, convertDraft, draftDefaults, generate, GOAL_MESSAGE, goalValid, HISTORY_WEEKS, validateDraft } from "./generator";
import { calendarState, dashboardState, fitnessState, folderWorkouts, suggestionsState, timeOffState, weekMiles } from "./projections";
import { fixtureReadiness } from "./readinessFixtures";
import type {
  AppEvent, AppState, Athlete, AthleteState, Connection, DeleteReview, GeneratorState, MoveReview, Plan, PlanDraft, PlanReceipt,
  PlanPreview, Preferences, RaceResult, RealignProposal, RealignState, RecoverRequest, ReplaceReview, Scenario, Services, SettingsSnapshot,
  Span, SpanInput,
  SpanEditorTarget, SpanEditorTicket, SpanFields, SpanSaveOperation, SpanWriteResult, SpanWriteSnapshot,
  SuggestionFilter, SuggestionReview, RecoveryKind, Units,
} from "./types";

const scenarios: Scenario[] = [
  "default", "sign-in", "loading", "empty", "error", "pending", "locked", "no-plan",
  "calendar-loading", "calendar-notice",
];
export function scenarioFromUrl(search: string): Scenario {
  const value = new URLSearchParams(search).get("scenario");
  return scenarios.find(s => s === value) ?? "default";
}
const clone = <T>(value: T): T => structuredClone(value);
const wait = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));
function requireValue<T>(value: T | undefined, message: string): T {
  if (value === undefined) throw new Error(message);
  return value;
}
const today = FIXTURE_TODAY;

function spanFields(span: Span): SpanFields {
  return {
    category: span.kind === "Illness" ? "SICK" : span.kind === "Injury" ? "INJURED" : "HOLIDAY",
    first: span.start,
    last: span.end,
    availability: span.availability === "Limited" ? "LIMITED"
      : span.availability === "Normal" ? "NORMAL" : "UNAVAILABLE",
    capSec: span.availability === "Limited" ? Math.round(span.cap * 60) : undefined,
    name: span.kind === "Illness" ? "Sick" : span.kind === "Injury" ? "Injury" : "Holiday",
    note: span.note || undefined,
  };
}

function spanFromFields(fields: SpanFields, ongoing: boolean): SpanInput {
  return {
    start: fields.first,
    end: fields.last,
    kind: fields.category === "SICK" ? "Illness" : fields.category === "INJURED" ? "Injury" : "Holiday",
    availability: fields.availability === "LIMITED" ? "Limited"
      : fields.availability === "NORMAL" ? "Normal" : "Unavailable",
    cap: (fields.capSec ?? 0) / 60,
    note: fields.note ?? "",
    ongoing,
  };
}

function spanSnapshot(span: Span): SpanWriteSnapshot {
  const fields = spanFields(span);
  return {
    eventId: span.id,
    category: fields.category,
    first: fields.first,
    last: fields.last,
    availability: fields.availability,
    capSec: fields.capSec ?? null,
    name: fields.name,
    note: fields.note ?? null,
    externalId: null,
  };
}

/** One athlete's synthetic data and the state each Kotlin holder keeps for them, which outlives a tab change. */
interface World {
  data: AthleteState;
  draft: PlanDraft; draftRevision: number; preview: GeneratorState["preview"]; previewKey: string; previewRun: number;
  month: Day; folder: string; selected: string | null;
  filter: SuggestionFilter; suggestionsPlan: string; analysedAt?: number;
  realign: RealignState;
  proposals: Map<string, { planId: string; fingerprint: string; aligned: PlanPreview; replaced: number }>;
}

export class StubServices implements Services {
  private listeners = new Set<(event: AppEvent) => void>();
  private worlds = new Map<string, World>();
  private checkedRows = new Map<string, string>();
  private createIntents = new Set<string>();
  private state: Omit<AppState, "athlete" | "today" | "dashboard" | "calendar" | "generator" | "suggestions" | "realign" | "timeOff">;
  private nextId = 0;
  private failNext: boolean;
  private reading = false;

  // BACKEND: ConnectedSessionServices and the app session bootstrap.
  constructor(scenario: Scenario = "default", private latency = 180) {
    if (scenario === "loading") this.latency = Math.max(latency, 2200);
    this.failNext = scenario === "error";
    this.state = {
      athletes: clone(roster), athleteId: roster[0].id, preferences: { ...defaults },
      connection: scenario === "sign-in" ? null : { method: "API key", ownerId: roster[0].id, remember: false },
      auth: { starting: false, saving: false, replacingKey: false, loggingOut: false,
        ownerId: "", remember: false, keyReplaced: false },
      lock: scenario === "locked" ? { reason: "An earlier request may still be running." } : null,
      updatedAt: null,
    };
    roster.forEach((athlete, i) => this.worlds.set(athlete.id, this.world(fixtureAthlete(i, scenario === "empty", scenario === "no-plan"))));
    if (scenario === "pending") this.athlete.recovery = [
      { pendingId: "calendar-pending", kind: "Calendar", message: "A calendar change may not have finished." },
      { pendingId: "plan-pending", kind: "Plan", message: "A plan write may not have finished." },
      { pendingId: "suggestions-pending", kind: "Suggestions", message: "A suggestion write may not have finished." },
    ];
  }

  private world(data: AthleteState): World {
    for (const span of data.spans) {
      span.checkedRowRef = `row-${++this.nextId}`;
      this.checkedRows.set(span.checkedRowRef, span.id);
    }
    const { units, ceiling } = this.state.preferences;
    const world: World = {
      data, draft: draftDefaults(data, today, units, ceiling), draftRevision: 0,
      preview: { status: "waiting" }, previewKey: "", previewRun: 0,
      month: monthStart(today), folder: "", selected: null, filter: "To review", suggestionsPlan: "",
      realign: { open: false }, proposals: new Map(),
    };
    this.rebuild(world);
    return world;
  }

  // BACKEND: ConnectedSessionServices athlete-scoped state.
  private get current() { return requireValue(this.worlds.get(this.state.athleteId), "Athlete not found."); }
  private get athlete() { return this.current.data; }
  private get index() { return Math.max(0, roster.findIndex(a => a.id === this.state.athleteId)); }
  private get percent() {
    const { form } = this.state.preferences;
    return form === "Follow intervals.icu" ? followsPercent[this.index] : form === "Percent of fitness";
  }

  // BACKEND: AppEvents pushing each holder's state.
  private settings(): SettingsSnapshot {
    const { units, theme, form, ceiling } = this.state.preferences;
    return {
      display: { units, theme, formDisplay: form },
      effectiveForm: { percent: this.percent, source: "owner-profile" },
      ceiling: {
        amountMeters: ceiling * 1609.344,
        amountSeconds: null,
        editable: false,
        reason: "Volume ceiling writes are not available until plan write enablement completes.",
      },
    };
  }

  private snapshot(): AppState {
    const world = this.current;
    const data = world.data;
    const { errors } = validateDraft(world.draft, this.state.preferences.units, data.runs.length > 0, today);
    const preview = world.preview.value
      ? { ...world.preview, value: { ...world.preview.value, fitness: fitnessState(world.preview.value.fitness.points, this.percent) } }
      : world.preview;
    return clone({
      ...this.state, settings: this.settings(), athlete: data, today,
      dashboard: { loading: this.reading, value: dashboardState({ athlete: data, today, percent: this.percent,
        fitness: fixtureFitness(data.spans, this.index), readiness: fixtureReadiness[this.index] }) },
      calendar: calendarState(data, today, world.month, world.folder, world.selected),
      generator: {
        draft: world.draft, errors, anchor: anchorOf(world.draft, data), historyWeeks: HISTORY_WEEKS,
        draftRevision: world.draftRevision, selectionEpoch: this.index,
        volumeUnit: world.draft.method === "Norwegian Singles" ? "min" : unitLabel(this.state.preferences.units) as "mi" | "km",
        writesAvailable: true,
        preview,
      },
      suggestions: suggestionsState(data, today, world.filter, world.suggestionsPlan, world.analysedAt),
      realign: world.realign,
      timeOff: timeOffState(data.spans, today),
    });
  }

  subscribe(listener: (event: AppEvent) => void) {
    this.listeners.add(listener);
    listener({ type: "state", state: this.snapshot() });
    return () => { this.listeners.delete(listener); };
  }

  private emit() {
    const state = this.snapshot();
    for (const listener of this.listeners) listener({ type: "state", state });
  }

  /** A holder's own state change, such as the month shown: no write, no lock. */
  private async local(change: (world: World) => void) {
    change(this.current);
    this.emit();
  }

  // BACKEND: LockState and app write services.
  private async write<T>(commit: () => T, recovery?: RecoveryKind): Promise<T> {
    if (this.state.lock) throw new Error(this.state.lock.reason);
    if (recovery && this.athlete.recovery.some(item => item.kind === recovery)) {
      throw new Error("Check the pending write before making another change.");
    }
    this.state.lock = { reason: "Writing changes…" };
    this.emit();
    try { await wait(this.latency); return commit(); }
    finally { this.state.lock = null; this.emit(); }
  }

  // BACKEND: PortableLoadRunner and the app read services.
  async refresh() {
    this.reading = true;
    for (const listener of this.listeners) listener({ type: "loading" });
    try {
      await wait(this.latency);
      if (this.failNext) {
        this.failNext = false;
        throw new Error("Couldn't load data from intervals.icu. Try again.");
      }
      this.state.updatedAt = Date.now();
    } finally { this.reading = false; this.emit(); }
  }

  // BACKEND: runningcoach-data credentials and OAuth; ConnectHolder.
  async signIn(method: Connection["method"], remember: boolean, ownerId?: string, key?: string, signal?: AbortSignal) {
    if (method === "API key" && (!key?.trim() || !ownerId?.trim())) throw new Error("Enter your API key and athlete id.");
    const id = method === "OAuth" ? roster[0].id : (ownerId ?? "").trim().toLowerCase();
    const athlete = await this.lookupAthlete(id);
    await this.write(() => {
      signal?.throwIfAborted();
      if (!this.worlds.has(id)) this.worlds.set(id, this.world(fixtureAthlete(0, true, false)));
      if (!this.state.athletes.some(a => a.id === id)) this.state.athletes.unshift(athlete);
      this.state.connection = { method, ownerId: id, remember };
      this.state.auth.ownerId = id;
      this.state.auth.remember = remember;
      this.state.athleteId = id;
    });
  }

  // BACKEND: runningcoach-data preference and credential stores.
  logOut(clear: boolean) {
    return this.write(() => {
      this.state.connection = null;
      if (clear) {
        this.state.preferences = { ...defaults };
        this.state.athletes = [clone(roster[0])];
        this.state.athleteId = roster[0].id;
        this.worlds.clear();
        this.worlds.set(roster[0].id, this.world(fixtureAthlete(0, true, false)));
        this.state.auth.ownerId = "";
        this.state.auth.remember = false;
      }
    });
  }

  // BACKEND: runningcoach-data credential store and intervals.icu client.
  replaceKey(key: string) {
    return this.write(() => { if (!key.trim()) throw new Error("Enter the new API key."); });
  }
  setRememberCredentials(remember: boolean) {
    return this.write(() => {
      if (this.state.connection) this.state.connection.remember = remember;
      this.state.auth.remember = remember;
    });
  }

  // BACKEND: ConnectedSessionServices athlete selection.
  selectAthlete(id: string) {
    return this.write(() => { requireValue(this.state.athletes.find(a => a.id === id), "Athlete not found."); this.state.athleteId = id; });
  }

  // BACKEND: runningcoach-data intervals.icu athlete lookup.
  async lookupAthlete(id: string) {
    await wait(this.latency);
    if (!/^i\d+$/i.test(id)) throw new Error("Enter an athlete id, for example i123456.");
    return roster.find(a => a.id === id) ?? { id, name: `Athlete ${id}` };
  }

  // BACKEND: runningcoach-data athlete preferences.
  addAthlete(athlete: Athlete) {
    return this.write(() => {
      if (this.state.athletes.some(a => a.id === athlete.id)) throw new Error("This athlete is already added.");
      this.worlds.set(athlete.id, this.world(fixtureAthlete(0, true, false)));
      this.state.athletes.push(clone(athlete));
    });
  }

  // BACKEND: runningcoach-data athlete preferences.
  removeAthlete(id: string) {
    return this.write(() => {
      if (id === this.state.connection?.ownerId) throw new Error("You can't remove your own athlete.");
      if (id === this.state.athleteId) this.state.athleteId = this.state.connection?.ownerId ?? roster[0].id;
      this.state.athletes = this.state.athletes.filter(a => a.id !== id);
      this.worlds.delete(id);
    });
  }

  // BACKEND: runningcoach-data preferences.
  setPreferences(patch: Parameters<Services["setPreferences"]>[0]) {
    return this.write(() => {
      const from: Units = this.state.preferences.units;
      Object.assign(this.state.preferences, patch);
      if (patch.units && patch.units !== from) for (const world of this.worlds.values()) world.draft = convertDraft(world.draft, from, patch.units);
    });
  }

  setCeiling(_edit: Parameters<Services["setCeiling"]>[0]): Promise<void> {
    return Promise.reject(new UnavailableError("setCeiling"));
  }

  showMonth(_month: Day): Promise<void> {
    return Promise.reject(new UnavailableError("showMonth"));
  }
  selectFolder(_id: string): Promise<void> {
    return Promise.reject(new UnavailableError("selectFolder"));
  }
  selectEntry(_key: string | null): Promise<void> {
    return Promise.reject(new UnavailableError("selectEntry"));
  }
  prepareCalendarEdit(_entryKey: string, _revision: number): Promise<never> {
    return Promise.reject(new UnavailableError("prepareCalendarEdit"));
  }
  chooseCalendarMethod(_reference: string, _revision: number, _method: string): Promise<never> {
    return Promise.reject(new UnavailableError("chooseCalendarMethod"));
  }

  // BACKEND: runningcoach-domain MoveCheck and CalendarMoves.
  private moveCheck(workoutId: string, target: Day): MoveReview {
    const workout = requireValue(this.athlete.workouts.find(w => w.id === workoutId), "Workout no longer exists.");
    if (target === workout.day) throw new Error("Choose a different date.");
    const swap = this.athlete.workouts.find(w => w.day === target && w.id !== workoutId);
    const warnings: string[] = [];
    if (target < today) warnings.push("The destination is before today.");
    if (this.athlete.spans.some(s => affectedBy(s, target) && s.availability !== "Normal")) {
      warnings.push("The destination falls in a time-off period.");
    }
    if (Math.abs(daysBetween(workout.day, target)) >= 7) {
      warnings.push("This change moves the workout to another training week.");
    }
    const { workouts } = folderWorkouts(this.athlete, this.current.folder);
    const moving = { id: workout.id, target, swap, from: workout.day };
    const volumes = [...new Set([weekStart(workout.day), weekStart(target)])]
      .map(week => ({ week, before: weekMiles(workouts, week), after: weekMiles(workouts, week, undefined, moving) }));
    return clone({ workout, target, swap, warnings, volumes, loose: !workout.planId });
  }

  async checkMove(workoutId: string, target: Day) {
    await wait(this.latency / 3);
    return this.moveCheck(workoutId, target);
  }

  // BACKEND: CalendarMoves and runningcoach-domain CalendarWorkoutEdits.
  moveWorkout(review: MoveReview, deviation?: string) {
    return this.write(() => {
      const stale = () => new Error("The calendar changed. Review the move again.");
      let current: MoveReview;
      try { current = this.moveCheck(review.workout.id, review.target); } catch { throw stale(); }
      if (JSON.stringify(current) !== JSON.stringify(review)) throw stale();
      if (current.warnings.length && !current.loose && !deviation?.trim()) throw new Error("Enter a reason to accept the deviation.");
      if (deviation && deviation.length > 200) throw new Error("That would make the reason longer than 200 characters.");
      this.athlete.workouts.forEach(w => {
        if (w.id === current.workout.id) { w.day = current.target; w.deviation = deviation || undefined; }
        else if (w.id === current.swap?.id) w.day = current.workout.day;
      });
    }, "Calendar");
  }

  // BACKEND: CalendarDeletes and runningcoach-domain DeleteCheck.
  async checkDelete(workoutId: string): Promise<DeleteReview> {
    await wait(this.latency / 3);
    const workout = requireValue(this.athlete.workouts.find(w => w.id === workoutId), "Workout no longer exists.");
    const { workouts } = folderWorkouts(this.athlete, this.current.folder);
    const week = weekStart(workout.day);
    return clone({ workout, problems: [],
      volume: workout.planId ? { week, before: weekMiles(workouts, week), after: weekMiles(workouts, week, workout.id) } : undefined });
  }

  // BACKEND: CalendarDeletes and runningcoach-data calendar writes.
  deleteWorkout(id: string) {
    return this.write(() => {
      const workout = requireValue(this.athlete.workouts.find(w => w.id === id), "Workout no longer exists.");
      this.athlete.workouts = this.athlete.workouts.filter(w => w !== workout);
      if (this.current.selected === id) this.current.selected = null;
    }, "Calendar");
  }

  // BACKEND: 05's shared AvailabilityService and server-issued refs.
  async openSpanEditor(target: SpanEditorTarget): Promise<SpanEditorTicket> {
    await wait(this.latency / 3);
    if (target.kind === "new") {
      const intentRef = `intent-${++this.nextId}`;
      this.createIntents.add(intentRef);
      return {
        ticketRef: `ticket-${++this.nextId}`,
        fields: {
          category: target.category,
          first: target.first,
          last: target.last,
          availability: "UNAVAILABLE",
          name: target.category === "SICK" ? "Sick" : target.category === "INJURED" ? "Injury" : "Holiday",
        },
        allowedActions: target.category === "HOLIDAY" ? ["create"] : ["create", "report"],
        createReportIntentRef: intentRef,
        checkedRowRef: null,
        refusal: null,
      };
    }
    const spanId = this.checkedRows.get(target.checkedRowRef);
    const span = requireValue(this.athlete.spans.find(item => item.id === spanId), "Time off no longer exists.");
    return {
      ticketRef: `ticket-${++this.nextId}`,
      fields: spanFields(span),
      allowedActions: span.ongoing ? ["edit", "delete", "resolve"] : ["edit", "delete"],
      createReportIntentRef: null,
      checkedRowRef: target.checkedRowRef,
      refusal: null,
    };
  }

  // BACKEND: TimeOffHolder, AwayPeriodsHolder, SpanEditorHolder and runningcoach-data calendar writes.
  saveSpan(operation: SpanSaveOperation): Promise<SpanWriteResult> {
    return this.write(() => {
      if (operation.fields.last < operation.fields.first) throw new Error("The end date must be on or after the start date.");
      const id = operation.kind === "edit" ? this.checkedRows.get(operation.checkedRowRef) : undefined;
      if (operation.kind === "edit" && !id) throw new Error("Review the time off entry again.");
      if (operation.kind !== "edit") {
        if (!this.createIntents.delete(operation.intentRef)) throw new Error("Review the time off entry again.");
      }
      const previous = id
        ? requireValue(this.athlete.spans.find(s => s.id === id), "Time off no longer exists.")
        : undefined;
      const spanId = id ?? `span-${++this.nextId}`;
      const span = spanFromFields(operation.fields, operation.kind === "report");
      if (previous?.kind === "Away") span.kind = "Away";
      if (operation.kind === "edit") this.checkedRows.delete(operation.checkedRowRef);
      const checkedRowRef = `row-${++this.nextId}`;
      this.checkedRows.set(checkedRowRef, spanId);
      this.athlete.spans = [...this.athlete.spans.filter(s => s.id !== id), { ...span, id: spanId, checkedRowRef }];
      const firstQuality = span.ongoing && this.athlete.workouts.find(w => w.day >= today && ["Threshold", "Intervals"].includes(w.kind));
      if (firstQuality) this.athlete.suggestions.push({ id: `return-${spanId}`, group: "Quality", title: "Ease back into running",
        reason: `A new ${span.kind.toLowerCase()} report is open. Keep the next quality session easy.`,
        workoutId: firstQuality.id, action: "ease", status: "Open" });
      return { kind: "saved", span: spanSnapshot({ ...span, id: spanId }) };
    }, "Calendar");
  }

  // BACKEND: TimeOffHolder and runningcoach-data calendar writes.
  deleteSpan(id: string): Promise<SpanWriteResult> {
    return this.write(() => {
      const spanId = requireValue(this.checkedRows.get(id), "Review the time off entry again.");
      this.checkedRows.delete(id);
      this.athlete.spans = this.athlete.spans.filter(s => s.id !== spanId);
      return { kind: "removed" };
    }, "Calendar");
  }

  // BACKEND: SuggestionsHolder injury resolution and runningcoach-data calendar writes.
  resolveSpan(id: string, end: Day): Promise<SpanWriteResult> {
    return this.write(() => {
      const spanId = requireValue(this.checkedRows.get(id), "Review the time off entry again.");
      const span = requireValue(this.athlete.spans.find(s => s.id === spanId), "Time off no longer exists.");
      if (end < span.start || end > today) throw new Error("Choose a date between the start date and today.");
      Object.assign(span, { end, resolved: true, ongoing: false });
      this.checkedRows.delete(id);
      span.checkedRowRef = `row-${++this.nextId}`;
      this.checkedRows.set(span.checkedRowRef, span.id);
      return { kind: "saved", span: spanSnapshot(span) };
    }, "Calendar");
  }

  /** BACKEND: SharedGeneratorHolder rebuilding its preview when the request changes (runningcoach-domain generator). */
  private rebuild(world: World) {
    const { request } = validateDraft(world.draft, this.state.preferences.units, world.data.runs.length > 0, today);
    const key = request ? JSON.stringify(request) : "";
    if (key === world.previewKey) return;
    world.previewKey = key;
    const run = ++world.previewRun;
    if (!request) { world.preview = { status: "waiting" }; return; }
    world.preview = { status: "building" };
    const vdot = anchorOf(world.draft, world.data).vdot ?? 42.1;
    setTimeout(() => {
      if (run !== world.previewRun) return;
      world.preview = { status: "ready", value: generate(request, world.data.spans, vdot) };
      this.emit();
    }, 140 + this.latency);
  }

  // BACKEND: SharedGeneratorHolder form input.
  updateDraft(edit: Parameters<Services["updateDraft"]>[0]) {
    return this.local(world => {
      if (edit.revision !== world.draftRevision || edit.selectionEpoch !== this.index) {
        throw new Error("The plan draft changed; review the latest form and try again.");
      }
      world.draft = clone(edit.draft);
      world.draftRevision++;
      this.rebuild(world);
    });
  }

  // BACKEND: SharedGeneratorHolder race-result entry.
  async addRaceResult(result: RaceResult) {
    const checked = checkRaceResult(result, today);
    await this.local(world => {
      world.draft = { ...world.draft, raceResult: checked };
      world.draftRevision++;
      this.rebuild(world);
    });
  }

  private readyPreview() {
    const world = this.current;
    if (world.preview.status === "ready" && world.preview.value) return world.preview.value;
    const { errors } = validateDraft(world.draft, this.state.preferences.units, world.data.runs.length > 0, today);
    throw new Error(Object.values(errors)[0] ?? "Wait for the preview to finish.");
  }

  // BACKEND: ReplaceRead.
  async reviewReplace(): Promise<ReplaceReview> {
    const preview = this.readyPreview();
    await wait(this.latency / 3);
    const added = preview.weeks.flatMap(w => w.workouts);
    return clone({ name: preview.name, added: added.length, first: added[0]?.day, last: added.at(-1)?.day,
      replaced: this.athlete.workouts.filter(w => w.planId && w.day >= preview.request.start),
      appliedName: this.athlete.plans.find(p => p.id === this.athlete.appliedPlanId)?.name });
  }

  // BACKEND: SharedReplaceWrite and runningcoach-data plan folder writes.
  createPlan(apply: boolean): Promise<PlanReceipt> {
    const preview = this.readyPreview();
    return this.write(() => {
      if (this.athlete.plans.some(p => p.name === preview.name)) throw new Error(`A folder named "${preview.name}" already exists; choose another plan name.`);
      const { vdot: _vdot, notices: _notices, checks: _checks, loads: _loads, ...base } = clone(preview);
      const plan: Plan = { ...base, id: `plan-${++this.nextId}` };
      const replaced = apply ? this.athlete.workouts.filter(w => w.planId && w.day >= plan.request.start).length : 0;
      this.athlete.plans.push(plan);
      if (apply) this.apply(plan);
      return { applied: apply, written: plan.weeks.flatMap(w => w.workouts).length, removedFrom: replaced ? plan.request.start : undefined };
    }, "Plan");
  }

  // BACKEND: SharedReplaceWrite calendar replacement.
  private apply(plan: Plan) {
    this.athlete.workouts = [
      ...this.athlete.workouts.filter(w => !w.planId || w.day < plan.request.start),
      ...plan.weeks.flatMap(week => week.workouts.filter(w => w.day >= plan.request.start).map(w => ({ ...w, id: `${plan.id}:${w.id}`, planId: plan.id }))),
    ];
    this.athlete.appliedPlanId = plan.id;
  }

  // BACKEND: GeneratorSession goal and plan notes writes.
  updateGoal(id: string, goal: string) {
    if (!goalValid(goal)) return Promise.reject(new Error(GOAL_MESSAGE));
    return this.write(() => { requireValue(this.athlete.plans.find(p => p.id === id), "Plan no longer exists.").request.goal = goal.trim(); }, "Plan");
  }

  // BACKEND: RealignHolder.
  openRealign() { return this.local(world => { world.realign = { open: true }; }); }
  closeRealign() { return this.local(world => { world.realign = { open: false }; }); }

  // BACKEND: RealignHolder proposal from runningcoach-domain Realigner.
  async previewRealign(planId: string, race?: Day): Promise<RealignProposal> {
    await wait(this.latency);
    const plan = requireValue(this.athlete.plans.find(p => p.id === planId), "Plan no longer exists.");
    const start = addDays(today, 1);
    if (plan.request.type === "Race" && (!race || race <= start)) throw new Error("The race date must be after the start date.");
    const aligned = makePreview({ ...plan.request, race: race ?? plan.request.race, start, name: plan.name }, this.athlete.spans);
    const now = new Map(plan.weeks.map(w => [w.start, w]));
    const replaced = plan.weeks.flatMap(w => w.workouts).filter(w => w.day >= today).length;
    const token = `realign-${++this.nextId}`;
    this.current.proposals.set(token, { planId, fingerprint: JSON.stringify(plan), aligned, replaced });
    const changes = aligned.weeks.map(week => ({ week, before: now.get(week.start) }))
      .filter(({ week, before }) => Math.abs(week.miles - (before?.miles ?? 0)) >= .5)
      .sort((a, b) => Math.abs(b.week.miles - (b.before?.miles ?? 0)) - Math.abs(a.week.miles - (a.before?.miles ?? 0)))
      .slice(0, 3).sort((a, b) => a.week.start < b.week.start ? -1 : 1);
    return clone({
      token, planId, from: today, race: plan.request.type === "Race" ? race : undefined, weeks: aligned.weeks,
      before: aligned.weeks.map(w => now.get(w.start)), replaced, changes,
      peakNow: Math.max(0, ...plan.weeks.filter(w => w.start >= addDays(today, -6)).map(w => w.miles)),
      peakNext: Math.max(0, ...aligned.weeks.map(w => w.miles)),
    });
  }

  // BACKEND: RealignHolder apply through SharedReplaceWrite: exactly the previewed proposal.
  realign(token: string) {
    return this.write(() => {
      const world = this.current;
      const proposal = requireValue(world.proposals.get(token), "Review the realignment again.");
      const plan = requireValue(this.athlete.plans.find(p => p.id === proposal.planId), "Plan no longer exists.");
      if (JSON.stringify(plan) !== proposal.fingerprint) throw new Error("The plan changed. Review the realignment again.");
      const { aligned } = proposal;
      const kept = plan.weeks.filter(w => w.start < aligned.weeks[0]?.start);
      Object.assign(plan, { request: aligned.request, weeks: [...kept, ...aligned.weeks], fitness: aligned.fitness });
      this.apply(plan);
      for (const s of this.athlete.suggestions) if (s.action === "realign" && s.status === "Open") Object.assign(s, { status: "Accepted", receipt: "Changes applied." });
      world.realign = { open: false };
      world.proposals.clear();
      return proposal.replaced;
    }, "Plan");
  }

  // BACKEND: Away revision and runningcoach-domain AwayRule.
  applyAway(id: string) {
    return this.write(() => {
      const span = requireValue(this.athlete.spans.find(s => s.id === id), "Time off no longer exists.");
      const plan = requireValue(this.athlete.plans.find(p => p.id === this.athlete.appliedPlanId), "Away revisions require the plan applied to the athlete's calendar.");
      const revised = makePreview({ ...plan.request, start: addDays(today, 1), name: plan.name }, this.athlete.spans);
      const kept = plan.weeks.filter(w => w.start < revised.weeks[0]?.start);
      Object.assign(plan, { request: revised.request, weeks: [...kept, ...revised.weeks], fitness: revised.fitness });
      this.apply(plan);
      span.resolved = true;
    }, "Suggestions");
  }

  // BACKEND: SuggestionsHolder filter and plan selection.
  setFilter(filter: SuggestionFilter) { return this.local(world => { world.filter = filter; }); }
  selectSuggestionsPlan(id: string) { return this.local(world => { world.suggestionsPlan = id; }); }

  // BACKEND: SuggestionsHolder and AnalysisService.
  async analyse() {
    await this.refresh();
    const retained = this.athlete.suggestions.filter(s => s.status !== "Open" || s.id.startsWith("return-"));
    const next = fixtureSuggestions(this.athlete.workouts, !!this.athlete.appliedPlanId);
    this.athlete.suggestions = [...retained, ...next.filter(s => !retained.some(r => r.id === s.id))];
    this.current.analysedAt = Date.now();
    this.emit();
  }

  // BACKEND: AcceptService preview and runningcoach-domain rules.
  private suggestionCheck(id: string): SuggestionReview {
    const suggestion = requireValue(this.athlete.suggestions.find(s => s.id === id), "Suggestion no longer exists.");
    if (suggestion.group === "For information" || suggestion.action === "realign") return clone({ suggestion, changes: [] });
    const workout = requireValue(this.athlete.workouts.find(w => w.id === suggestion.workoutId), "Workout no longer exists. Analyse again.");
    if (suggestion.action === "move" && suggestion.target) {
      const { swap, target } = this.moveCheck(workout.id, suggestion.target);
      return clone({ suggestion, changes: [
        { before: workout, after: { ...workout, day: target } },
        ...(swap ? [{ before: swap, after: { ...swap, day: workout.day } }] : []),
      ] });
    }
    const miles = suggestion.action === "shorten" ? Math.round(workout.miles * 1.6) / 2 : workout.miles;
    const kind = suggestion.action === "ease" ? "Easy" : workout.kind;
    return clone({ suggestion, changes: [{ before: workout, after: { ...workout, kind, miles,
      minutes: suggestion.action === "shorten" ? Math.round(workout.minutes * .8) : workout.minutes,
      title: `${kind} ${miles.toFixed(1)} mi`, notes: "Run at easy effort." } }] });
  }

  async reviewSuggestion(id: string) {
    await wait(this.latency / 3);
    return this.suggestionCheck(id);
  }

  // BACKEND: SuggestionsHolder, AcceptService and runningcoach-domain analysis/rules.
  decideSuggestion(id: string, accept: boolean, review?: SuggestionReview) {
    return this.write(() => {
      const suggestion = requireValue(this.athlete.suggestions.find(s => s.id === id), "Suggestion no longer exists.");
      if (suggestion.status !== "Open") throw new Error("This suggestion has already been reviewed.");
      if (accept) {
        const current = this.suggestionCheck(id);
        if (!current.changes.length) throw new Error("This suggestion is for information only.");
        if (JSON.stringify(current) !== JSON.stringify(review)) throw new Error("The calendar changed. Review the suggestion again.");
        this.athlete.workouts = this.athlete.workouts.map(w => current.changes.find(change => change.before.id === w.id)?.after ?? w);
      }
      suggestion.status = accept ? "Accepted" : "Rejected";
      suggestion.receipt = accept ? "Changes applied." : "Suggestion rejected. No changes were made.";
      if (suggestion.action === "realign") this.current.realign = { open: false };
    }, "Suggestions");
  }

  // BACKEND: ThresholdConfirm and runningcoach-data athlete settings.
  setThreshold(pace: string) {
    const match = /^(\d{1,2}):([0-5]\d)$/.exec(pace.trim());
    if (!match) return Promise.reject(new Error("Enter a threshold pace as m:ss."));
    const perUnit = this.state.preferences.units === "Miles" ? 1 : 1.609344;
    return this.write(() => { this.athlete.threshold = (Number(match[1]) * 60 + Number(match[2])) * perUnit; }, "Suggestions");
  }

  // BACKEND: CalendarRecovery, PlanRecovery and SuggestionsRecovery.
  async recover(request: RecoverRequest) {
    const recovery = requireValue(this.athlete.recovery.find(item => item.pendingId === request.pendingId), "Pending write no longer exists.");
    if (request.action !== "check" && !request.attestation) throw new Error("Confirm the recovery warning before continuing.");
    if (request.action !== "check" && recovery.kind === "Plan" && !request.attestation?.challenge) {
      throw new Error("Check this pending Plan write again before continuing.");
    }
    if (request.action === "sendAgain") throw new Error("This recovery action is not available yet.");
    if (request.action === "check") {
      await this.refresh();
      return recovery.kind === "Plan" ? {
        pendingId: request.pendingId,
        action: request.action,
        revision: ++this.nextId,
        challenge: {
          step: "workout",
          fingerprint: "synthetic-plan-check",
          warning: "The workout request may already have landed. Check intervals.icu before continuing or releasing this plan write.",
        },
      } : undefined;
    }
    await this.write(() => {
      this.athlete.recovery = this.athlete.recovery.filter(item => item.pendingId !== request.pendingId);
    });
  }
}
