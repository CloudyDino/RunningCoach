import { addDays, daysBetween, today, weekStart } from "../dates";
import { affectedBy, defaults, fixtureAthlete, fixtureFitness, fixtureSuggestions, fixtureWellness, hardShare, makePreview, roster } from "./fixtures";
import { assessReadiness } from "./readiness";
import type { AppEvent, AppState, Athlete, AthleteState, Connection, DashboardState, MoveReview, Plan,
  PlanPreview, PlanRequest, Preferences, RecoveryKind, Scenario, Services, SpanInput, SuggestionReview, Workout } from "./types";

const scenarios: Scenario[] = ["default", "sign-in", "loading", "empty", "error", "pending", "locked", "no-plan"];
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

export class StubServices implements Services {
  private listeners = new Set<(event: AppEvent) => void>();
  private worlds = new Map<string, AthleteState>();
  private state: Omit<AppState, "athlete">;
  private nextId = 0;
  private failNext: boolean;

  // BACKEND: ConnectedSessionServices and the app session bootstrap.
  constructor(scenario: Scenario = "default", private latency = 180) {
    if (scenario === "loading") this.latency = Math.max(latency, 2200);
    this.failNext = scenario === "error";
    roster.forEach((athlete, i) => this.worlds.set(athlete.id, fixtureAthlete(i, scenario === "empty", scenario === "no-plan")));
    this.state = {
      athletes: clone(roster), athleteId: roster[0].id, preferences: { ...defaults },
      connection: scenario === "sign-in" ? null : { method: "API key", ownerId: roster[0].id, remember: false },
      lock: scenario === "locked" ? { reason: "An earlier request may still be running." } : null,
      updatedAt: null,
    };
    if (scenario === "pending") this.athlete.recovery = [
      { kind: "Calendar", message: "A calendar change may not have finished." },
      { kind: "Plan", message: "A plan write may not have finished." },
      { kind: "Suggestions", message: "A suggestion write may not have finished." },
    ];
  }

  // BACKEND: ConnectedSessionServices athlete-scoped state.
  private get athlete() { return requireValue(this.worlds.get(this.state.athleteId), "Athlete not found."); }

  // BACKEND: AppEvents state updates.
  subscribe(listener: (event: AppEvent) => void) {
    this.listeners.add(listener);
    listener({ type: "state", state: clone({ ...this.state, athlete: this.athlete }) });
    return () => { this.listeners.delete(listener); };
  }

  // BACKEND: AppEvents state updates.
  private emit() {
    const state = clone({ ...this.state, athlete: this.athlete });
    for (const listener of this.listeners) listener({ type: "state", state });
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
    for (const listener of this.listeners) listener({ type: "loading" });
    await wait(this.latency);
    if (this.failNext) {
      this.failNext = false;
      throw new Error("Couldn't load data from intervals.icu. Try again.");
    }
    this.state.updatedAt = Date.now();
    this.emit();
  }

  // BACKEND: runningcoach-data credentials and OAuth; ConnectHolder.
  async signIn(method: Connection["method"], remember: boolean, ownerId?: string, key?: string, signal?: AbortSignal) {
    if (method === "API key" && (!key?.trim() || !ownerId?.trim())) throw new Error("Enter your API key and athlete id.");
    const id = method === "OAuth" ? roster[0].id : (ownerId ?? "").trim().toLowerCase();
    const athlete = await this.lookupAthlete(id);
    await this.write(() => {
      signal?.throwIfAborted();
      if (!this.worlds.has(id)) this.worlds.set(id, fixtureAthlete(0, true, false));
      if (!this.state.athletes.some(a => a.id === id)) this.state.athletes.unshift(athlete);
      this.state.connection = { method, ownerId: id, remember };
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
        this.worlds.set(roster[0].id, fixtureAthlete(0, true, false));
      }
    });
  }

  // BACKEND: runningcoach-data credential store and intervals.icu client.
  replaceKey(key: string) {
    return this.write(() => { if (!key.trim()) throw new Error("Enter the new API key."); });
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
      this.worlds.set(athlete.id, fixtureAthlete(0, true, false));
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
  setPreferences(patch: Partial<Preferences>) {
    return this.write(() => {
      if (patch.ceiling !== undefined && (!Number.isFinite(patch.ceiling) || patch.ceiling <= 0)) {
        throw new Error("Enter a weekly ceiling greater than zero.");
      }
      Object.assign(this.state.preferences, patch);
    });
  }

  // BACKEND: DashboardHolder with runningcoach-data activity, wellness and calendar reads; runningcoach-domain WellnessReadiness.
  dashboard(): DashboardState {
    const { runs, workouts, spans } = this.athlete;
    const index = Math.max(0, roster.findIndex(a => a.id === this.state.athleteId));
    const byId = new Map(workouts.map(w => [w.id, w]));
    return clone({
      runs, fitness: runs.length ? fixtureFitness(spans, index).filter(p => p.day >= addDays(today, -42)) : [],
      readiness: runs.length ? assessReadiness(fixtureWellness(index)) : null,
      weeklyDistance: runs.length ? Array.from({ length: 13 }, (_, i) => {
        const start = addDays(weekStart(today), (i - 12) * 7);
        const end = addDays(start, 7);
        const week = { start, easy: 0, quality: 0, unplanned: 0 };
        for (const run of runs) {
          if (run.day < start || run.day >= end) continue;
          const workout = run.workoutId ? byId.get(run.workoutId) : undefined;
          if (!workout) { week.unplanned += run.miles; continue; }
          const hard = run.miles * hardShare(workout);
          week.quality += hard;
          week.easy += run.miles - hard;
        }
        return week;
      }) : [],
      upcoming: workouts.filter(w => w.day >= today && w.day < addDays(today, 7)).sort((a, b) => a.day.localeCompare(b.day)),
      race: workouts.find(w => w.kind === "Race" && w.day >= today),
      paces: runs.length ? { vdot: 47.2, rows: [
        { label: "Easy (E)", zone: "Easy", pace: [530, 580] }, { label: "Marathon (M)", zone: "Marathon", pace: [439, 468] },
        { label: "Threshold (T)", zone: "Threshold", pace: [425, 435] }, { label: "Interval (I)", zone: "Interval", pace: [388, 394] },
        { label: "Repetition (R)", zone: "Repetition", pace: [363, 369] },
      ] } : null,
    });
  }

  // BACKEND: runningcoach-domain MoveCheck and CalendarMoves.
  reviewMove(workoutId: string, target: Workout["day"]): MoveReview {
    const workout = requireValue(this.athlete.workouts.find(w => w.id === workoutId), "Workout no longer exists.");
    const swap = this.athlete.workouts.find(w => w.day === target && w.id !== workoutId);
    const warnings: string[] = [];
    if (target < today) warnings.push("The destination is before today.");
    if (this.athlete.spans.some(s => affectedBy(s, target) && s.availability !== "Normal")) {
      warnings.push("The destination falls in a time-off period.");
    }
    if (Math.abs(daysBetween(workout.day, target)) >= 7) warnings.push("This change moves the workout to another training week.");
    return clone({ workout, target, swap, warnings });
  }

  // BACKEND: CalendarMoves and runningcoach-domain CalendarWorkoutEdits.
  moveWorkout(review: MoveReview, deviation?: string) {
    return this.write(() => {
      const current = this.reviewMove(review.workout.id, review.target);
      if (JSON.stringify(current) !== JSON.stringify(review)) throw new Error("The calendar changed. Review the move again.");
      if (current.target === current.workout.day) return;
      if (current.warnings.length && !deviation?.trim()) throw new Error("Enter a reason to accept the deviation.");
      if (deviation && deviation.length > 200) throw new Error("That would make the reason longer than 200 characters.");
      this.athlete.workouts.forEach(w => {
        if (w.id === current.workout.id) { w.day = current.target; w.deviation = deviation; }
        else if (w.id === current.swap?.id) w.day = current.workout.day;
      });
    }, "Calendar");
  }

  // BACKEND: LooseCalendarActions and runningcoach-data calendar writes.
  saveWorkout(workout: Workout) {
    return this.write(() => {
      if (!workout.title.trim()) throw new Error("Enter a workout name.");
      const index = this.athlete.workouts.findIndex(w => w.id === workout.id);
      if (index >= 0) this.athlete.workouts[index] = clone(workout);
      else this.athlete.workouts.push({ ...clone(workout), id: `workout-${++this.nextId}` });
    }, "Calendar");
  }

  // BACKEND: CalendarDeletes and runningcoach-domain DeleteCheck.
  deleteWorkout(id: string) {
    return this.write(() => {
      const workout = requireValue(this.athlete.workouts.find(w => w.id === id), "Workout no longer exists.");
      this.athlete.workouts = this.athlete.workouts.filter(w => w.id !== id);
      return clone(workout);
    }, "Calendar");
  }

  // BACKEND: CalendarDeletes undo and runningcoach-data calendar writes.
  restoreWorkout(workout: Workout) {
    return this.write(() => {
      if (this.athlete.workouts.some(w => w.id === workout.id)) throw new Error("This workout is already on the calendar.");
      this.athlete.workouts.push(clone(workout));
    }, "Calendar");
  }

  // BACKEND: TimeOffHolder, AwayPeriodsHolder, SpanEditorHolder and runningcoach-data calendar writes.
  saveSpan(span: SpanInput, id?: string) {
    return this.write(() => {
      if (span.end < span.start) throw new Error("The end date must be on or after the start date.");
      if (id) requireValue(this.athlete.spans.find(s => s.id === id), "Time off no longer exists.");
      const spanId = id ?? `span-${++this.nextId}`;
      this.athlete.spans = [...this.athlete.spans.filter(s => s.id !== id), { ...clone(span), id: spanId }];
      const firstQuality = span.ongoing && this.athlete.workouts.find(w => w.day >= today && ["Threshold", "Intervals"].includes(w.kind));
      if (firstQuality) this.athlete.suggestions.push({ id: `return-${spanId}`, group: "Quality", title: "Ease back into running",
        reason: `A new ${span.kind.toLowerCase()} report is open. Keep the next quality session easy.`,
        workoutId: firstQuality.id, action: "ease", status: "Open" });
    }, "Calendar");
  }

  // BACKEND: TimeOffHolder and runningcoach-data calendar writes.
  deleteSpan(id: string) {
    return this.write(() => { this.athlete.spans = this.athlete.spans.filter(s => s.id !== id); }, "Calendar");
  }

  // BACKEND: SuggestionsHolder injury resolution and runningcoach-data calendar writes.
  resolveSpan(id: string, end: Workout["day"]) {
    return this.write(() => {
      const span = requireValue(this.athlete.spans.find(s => s.id === id), "Time off no longer exists.");
      if (end < span.start || end > today) throw new Error("Choose a date between the start date and today.");
      Object.assign(span, { end, resolved: true, ongoing: false });
    }, "Calendar");
  }

  // BACKEND: SharedGeneratorHolder and runningcoach-domain plan generation and verification.
  async buildPlan(request: PlanRequest) {
    const snapshot = clone(request);
    const spans = clone(this.athlete.spans);
    await wait(this.latency);
    return makePreview(snapshot, spans);
  }

  // BACKEND: SharedReplaceWrite and runningcoach-data plan folder writes.
  createPlan(preview: PlanPreview, apply: boolean) {
    return this.write(() => {
      const plan = { ...clone(preview), id: `plan-${++this.nextId}` };
      this.athlete.plans.push(plan);
      if (apply) this.apply(plan);
      return plan.id;
    }, "Plan");
  }

  // BACKEND: SharedReplaceWrite calendar replacement.
  private apply(plan: Plan) {
    this.athlete.workouts = [
      ...this.athlete.workouts.filter(w => !w.planId || w.day < plan.request.start),
      ...plan.weeks.flatMap(week => week.workouts.map(w => ({ ...w, id: `${plan.id}:${w.id}`, planId: plan.id }))),
    ];
    this.athlete.appliedPlanId = plan.id;
  }

  // BACKEND: SharedReplaceWrite and runningcoach-data plan apply.
  applyPlan(id: string) {
    return this.write(() => this.apply(requireValue(this.athlete.plans.find(p => p.id === id), "Plan no longer exists.")), "Plan");
  }

  // BACKEND: GeneratorSession goal and plan notes writes.
  updateGoal(id: string, goal: string) {
    return this.write(() => { requireValue(this.athlete.plans.find(p => p.id === id), "Plan no longer exists.").request.goal = goal; }, "Plan");
  }

  // BACKEND: RealignHolder and runningcoach-domain Realigner.
  realign(id: string, race?: Workout["day"]) {
    return this.write(() => {
      const plan = requireValue(this.athlete.plans.find(p => p.id === id), "Plan no longer exists.");
      const aligned = { ...makePreview({ ...plan.request, race: race ?? plan.request.race, start: addDays(today, 1), name: `${plan.name} (realigned)` },
        this.athlete.spans), id: `plan-${++this.nextId}` };
      this.athlete.plans.push(aligned);
      this.apply(aligned);
    }, "Plan");
  }

  // BACKEND: Away revision and runningcoach-domain AwayRule.
  applyAway(id: string) {
    return this.write(() => {
      const span = requireValue(this.athlete.spans.find(s => s.id === id), "Time off no longer exists.");
      const plan = requireValue(this.athlete.plans.find(p => p.id === this.athlete.appliedPlanId), "Away revisions require the plan applied to the athlete's calendar.");
      const revised = { ...makePreview({ ...plan.request, start: addDays(today, 1), name: `${plan.name} (revised)` },
        this.athlete.spans), id: `plan-${++this.nextId}` };
      this.athlete.plans.push(revised);
      this.apply(revised);
      span.resolved = true;
    }, "Suggestions");
  }

  // BACKEND: SuggestionsHolder and AnalysisService.
  async analyse() {
    await this.refresh();
    const retained = this.athlete.suggestions.filter(s => s.status !== "Open" || s.id.startsWith("return-"));
    const next = fixtureSuggestions(this.athlete.workouts, !!this.athlete.appliedPlanId);
    this.athlete.suggestions = [...retained, ...next.filter(s => !retained.some(r => r.id === s.id))];
    this.emit();
  }

  // BACKEND: AcceptService preview and runningcoach-domain rules.
  reviewSuggestion(id: string): SuggestionReview {
    const suggestion = requireValue(this.athlete.suggestions.find(s => s.id === id), "Suggestion no longer exists.");
    if (suggestion.group === "For information") return clone({ suggestion, changes: [] });
    const workout = requireValue(this.athlete.workouts.find(w => w.id === suggestion.workoutId), "Workout no longer exists. Analyse again.");
    if (suggestion.action === "move" && suggestion.target) {
      const { swap, target } = this.reviewMove(workout.id, suggestion.target);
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

  // BACKEND: SuggestionsHolder, AcceptService and runningcoach-domain analysis/rules.
  decideSuggestion(id: string, accept: boolean, review?: SuggestionReview) {
    return this.write(() => {
      const suggestion = requireValue(this.athlete.suggestions.find(s => s.id === id), "Suggestion no longer exists.");
      if (suggestion.status !== "Open") throw new Error("This suggestion has already been reviewed.");
      if (accept) {
        const current = this.reviewSuggestion(id);
        if (!current.changes.length) throw new Error("This suggestion is for information only.");
        if (JSON.stringify(current) !== JSON.stringify(review)) throw new Error("The calendar changed. Review the suggestion again.");
        this.athlete.workouts = this.athlete.workouts.map(w => current.changes.find(change => change.before.id === w.id)?.after ?? w);
      }
      suggestion.status = accept ? "Accepted" : "Rejected";
      suggestion.receipt = accept ? "Changes applied." : "Suggestion rejected. No changes were made.";
    }, "Suggestions");
  }

  // BACKEND: ThresholdConfirm and runningcoach-data athlete settings.
  setThreshold(value: number) {
    return this.write(() => {
      if (!Number.isFinite(value) || value <= 0) throw new Error("Enter a threshold pace.");
      this.athlete.threshold = value;
    }, "Suggestions");
  }

  // BACKEND: CalendarRecovery, PlanRecovery and SuggestionsRecovery.
  async recover(kind: RecoveryKind, action: "check" | "release") {
    if (action === "check") return this.refresh();
    await this.write(() => { this.athlete.recovery = this.athlete.recovery.filter(r => r.kind !== kind); });
  }

  // BACKEND: LockState and pending-write recovery.
  async releaseLock() {
    await wait(this.latency);
    if (this.state.lock?.reason === "An earlier request may still be running.") {
      this.state.lock = null;
      this.emit();
    }
  }
}
