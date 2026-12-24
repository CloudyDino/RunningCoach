import type {
  AppEvent, AppState, CalendarReadState, DashboardReadDTO, Loadable, RecoverRequest, RecoveryReceipt, ServiceErrorCode,
  ServiceFailure, Services, SettingsSnapshot, Unavailable, GeneratorState, PlanDraftEdit, SpanEditorTarget,
  SpanEditorTicket, SpanSaveOperation, SpanWriteResult, TimeOffSnapshot, CalendarEditCapability,
} from "./types";
import { timeOffFromSnapshot } from "./timeOff";
import type { Day } from "../dates";
import { dashboardReadState } from "./projections";

export interface SessionSnapshotV1 {
  schemaVersion?: number;
  generation: number;
  revision: number;
  selectionEpoch?: number | null;
  state?: AppState;
  dashboard?: DashboardReadDTO | Loadable<DashboardReadDTO> | null;
  calendar?: CalendarReadState | null;
  timeOff?: TimeOffSnapshot | null;
  availability?: "disconnected" | "connected" | "unavailable";
  connectionStatus?: "disconnected" | "unknown" | "connected" | "reconnecting" | "offline";
  ownerId?: string | null;
  athleteIds?: string[];
  athleteNames?: Record<string, string>;
  selectedAthleteId?: string | null;
  dashboardGeneration?: number;
  dashboardSelectionEpoch?: number | null;
  inFlightAthletes?: string[];
  auth?: {
    starting: boolean;
    saving: boolean;
    replacingKey: boolean;
    loggingOut: boolean;
    oauthConnecting?: boolean;
    oauth?: boolean;
    oauthRevokeWarning?: string;
    ownerId: string;
    remember: boolean;
    error?: string | null;
    keyError?: string | null;
    keyReplaced: boolean;
    canLogoutKeep?: boolean;
  };
}

export type Unsubscribe = () => void;
export type RefreshContribution = () => Promise<void>;

export interface PlanReadBridge {
  updateDraft(edit: PlanDraftEdit): Promise<GeneratorState>;
  addRaceResult(result: Parameters<Services["addRaceResult"]>[0]): Promise<GeneratorState>;
}

export interface CalendarBridge {
  refresh(): Promise<void>;
  showMonth(request: { month: string }): Promise<void>;
  selectFolder(request: { folderId: string | null }): Promise<void>;
  selectEntry(request: { key: string | null }): Promise<void>;
  prepareEdit(request: { entryKey: string; revision: number }): Promise<CalendarEditCapability>;
  chooseMethod(request: { reference: string; revision: number; method: string }): Promise<CalendarEditCapability>;
}

/** 02's internal read contribution. It deliberately does not add a Services command. */
export interface DashboardContribution {
  refresh(): Promise<void>;
}
export type DashboardBridge = DashboardContribution;

export interface AvailabilityBridge {
  openSpanEditor(target: SpanEditorTarget): Promise<SpanEditorTicket>;
  saveSpan(operation: SpanSaveOperation): Promise<SpanWriteResult>;
  deleteSpan(checkedRowRef: string): Promise<SpanWriteResult>;
  resolveSpan(checkedRowRef: string, end: string): Promise<SpanWriteResult>;
}

export interface SettingsBridge {
  refresh(): Promise<SettingsSnapshot>;
  setPreferences(patch: Parameters<Services["setPreferences"]>[0]): Promise<SettingsSnapshot>;
  setCeiling(edit: Parameters<Services["setCeiling"]>[0]): Promise<SettingsSnapshot>;
}

/** Optional screen bridges a target composes in once their slice is wired; absent means unavailable. */
export interface ScreenBridges {
  dashboard?: DashboardContribution;
  plan?: PlanReadBridge;
  calendar?: CalendarBridge;
  availability?: AvailabilityBridge;
  auth?: AuthBridge;
  settings?: SettingsBridge;
}

export interface SessionBridge {
  subscribe(listener: (snapshot: SessionSnapshotV1) => void): Promise<Unsubscribe> | Unsubscribe;
  snapshot(): Promise<SessionSnapshotV1>;
  recover(request: RecoverRequest): Promise<RecoveryReceipt | void>;
}

export interface AuthBridge {
  signIn(
    method: Parameters<Services["signIn"]>[0],
    remember: boolean,
    ownerId: string,
    key: string,
    signal?: AbortSignal,
  ): Promise<void>;
  logOut(clear: boolean): Promise<void>;
  replaceKey(key: string): Promise<void>;
  setRememberCredentials(remember: boolean): Promise<void>;
}

export class AdapterError extends Error implements ServiceFailure {
  constructor(
    readonly code: ServiceErrorCode,
    readonly member: keyof Services,
    message: string,
  ) {
    super(message);
    this.name = code === "UNAVAILABLE" ? "Unavailable" : "ServiceError";
  }
}

export class UnavailableError extends AdapterError implements Unavailable {
  declare readonly code: "UNAVAILABLE";

  constructor(member: keyof Services) {
    super("UNAVAILABLE", member, `${member} is not available yet.`);
  }
}

const failureMessages: Partial<Record<ServiceErrorCode, string>> = {
  CANCELLED: "The request was cancelled.",
  REJECTED: "RunningCoach could not complete that request.",
  SESSION_CLOSED: "This session is no longer active. Refresh and try again.",
  SERVICE_ERROR: "RunningCoach could not complete that request. Try again.",
};

/** Do not expose native/Wasm exceptions, URLs, credentials or backend internals to the UI. */
export function scrubError(error: unknown, member: keyof Services): AdapterError {
  if (error instanceof AdapterError) return error;
  const code = typeof error === "object" && error !== null && "code" in error && typeof error.code === "string"
    ? error.code
    : undefined;
  const message = typeof error === "object" && error !== null && "message" in error && typeof error.message === "string"
    ? error.message
    : undefined;
  if (code === "UNAVAILABLE" || code === "UNSUPPORTED") return new UnavailableError(member);
  if (code === "INVALID_INPUT" || code === "BUSY" || code === "ACTIVE_WRITE"
    || code === "CLEAR_BUSY" || code === "CLEAR_PENDING" || code === "CLEAR_LOST_OR_UNREADABLE") {
    return new AdapterError("REJECTED", member, message ?? failureMessages.REJECTED!);
  }
  const safeCode: ServiceErrorCode = code === "CANCELLED" ? "CANCELLED"
    : code === "REJECTED" || code === "INVALID_INPUT" ? "REJECTED"
      : code === "SESSION_CLOSED" || code === "STALE_SESSION" ? "SESSION_CLOSED"
        : "SERVICE_ERROR";
  return new AdapterError(safeCode, member, failureMessages[safeCode]!);
}

function readSnapshot(value: SessionSnapshotV1): SessionSnapshotV1 {
  if (!value || typeof value !== "object"
    || !Number.isSafeInteger(value.generation) || value.generation < 0
    || !Number.isSafeInteger(value.revision) || value.revision < 0
    || (value.state !== undefined && (!value.state || typeof value.state !== "object"))
    || (value.calendar != null && typeof value.calendar !== "object")
    || (value.dashboard != null && typeof value.dashboard !== "object")
    || (value.state === undefined && value.calendar == null && value.dashboard == null
      && !["disconnected", "connected", "unavailable"].includes(value.availability ?? ""))) {
    throw new AdapterError("SERVICE_ERROR", "subscribe", failureMessages.SERVICE_ERROR!);
  }
  return value;
}

function today(): Day {
  const now = new Date();
  return `${now.getFullYear().toString().padStart(4, "0")}-${(now.getMonth() + 1).toString().padStart(2, "0")}-${now.getDate().toString().padStart(2, "0")}` as Day;
}

/** A truth-preserving shell for A1: only connection/account state is available; later holders are explicit. */
function appState(snapshot: SessionSnapshotV1): AppState {
  if (snapshot.state) return snapshot.state;
  const date = today();
  const ownerId = snapshot.ownerId ?? snapshot.auth?.ownerId ?? "";
  const athleteIds = snapshot.athleteIds ?? (ownerId ? [ownerId] : []);
  const athleteId = snapshot.selectedAthleteId ?? ownerId ?? "";
  const names = snapshot.athleteNames ?? {};
  const athletes = athleteIds.map(id => ({ id, name: names[id]?.trim() || id }));
  return {
    connection: snapshot.availability === "connected" && ownerId
      ? { method: snapshot.auth?.oauth ? "OAuth" : "API key", ownerId, remember: snapshot.auth?.remember ?? false }
      : null,
    athletes,
    athleteId,
    preferences: { units: "Miles", theme: "Match system", form: "Follow intervals.icu", ceiling: 0 },
    auth: {
      starting: snapshot.auth?.starting ?? snapshot.availability === "unavailable",
      saving: snapshot.auth?.saving ?? false,
      replacingKey: snapshot.auth?.replacingKey ?? false,
      loggingOut: snapshot.auth?.loggingOut ?? false,
      oauthConnecting: snapshot.auth?.oauthConnecting ?? false,
      oauth: snapshot.auth?.oauth ?? false,
      ...(snapshot.auth?.oauthRevokeWarning ? { oauthRevokeWarning: snapshot.auth.oauthRevokeWarning } : {}),
      ownerId: snapshot.auth?.ownerId ?? ownerId,
      remember: snapshot.auth?.remember ?? false,
      ...(snapshot.auth?.error ? { error: snapshot.auth.error } : {}),
      ...(snapshot.auth?.keyError ? { keyError: snapshot.auth.keyError } : {}),
      keyReplaced: snapshot.auth?.keyReplaced ?? false,
      canLogoutKeep: snapshot.auth?.canLogoutKeep ?? false,
    },
    availableTabs: snapshot.calendar ? ["Calendar", "Settings"] : ["Settings"],
    athlete: { workouts: [], spans: [], plans: [], appliedPlanId: null, suggestions: [],
      runs: [], threshold: 0, recovery: [] },
    lock: snapshot.inFlightAthletes?.length ? { reason: "A plan write is still running." } : null,
    updatedAt: null,
    today: date,
    dashboard: dashboardLoadable(snapshot.dashboard),
    calendar: snapshot.calendar
      ? {
        month: snapshot.calendar.month ?? `${date.slice(0, 7)}-01` as Day,
        folderId: snapshot.calendar.selectedFolderId ?? snapshot.calendar.appliedFolderId ?? "",
        archived: false,
        weeks: [],
        read: snapshot.calendar,
      }
      : { month: `${date.slice(0, 7)}-01` as Day, folderId: "", archived: false, weeks: [] },
    generator: {
      draft: { name: "", type: "Race", method: "Daniels", start: date, race: date,
        raceDistance: "", goal: "", weeks: "", runs: 0, days: [], longDay: 0, startVolume: "",
        peakVolume: "", downEvery: null, hardEfforts: [], postRaceDate: "" },
      errors: {}, anchor: { source: "none" }, historyWeeks: 0,
      draftRevision: 0, selectionEpoch: 0, volumeUnit: "mi",
      preview: { status: "waiting" },
    },
    suggestions: { filter: "To review", groups: [], away: [], actionable: 0, toReview: 0, history: [] },
    realign: { open: false },
    timeOff: { today: null, current: [], recent: [], older: [], showOlder: false },
  };
}

function dashboardLoadable(
  dashboard: SessionSnapshotV1["dashboard"],
): Loadable<NonNullable<AppState["dashboard"]["value"]>> {
  if (!dashboard) {
    return { loading: false, error: "Dashboard is not connected to a read service in this build." };
  }
  if (!("schemaVersion" in dashboard)) {
    return {
      loading: dashboard.loading,
      ...(dashboard.error ? { error: dashboard.error } : {}),
      ...(dashboard.value ? { value: dashboardReadState(dashboard.value) } : {}),
    };
  }
  return {
    loading: dashboard.loading,
    ...(dashboard.error ? { error: dashboard.error } : {}),
    value: dashboardReadState(dashboard),
  };
}

function snapshotDashboardValue(
  dashboard: SessionSnapshotV1["dashboard"],
): DashboardReadDTO | undefined {
  if (!dashboard) return undefined;
  if ("schemaVersion" in dashboard) return dashboard;
  return dashboard.value;
}

/**
 * F4's target-neutral state adapter. Platform entry points supply only the narrow bridge;
 * all non-F4 members remain unavailable until their owning slice registers them.
 */
export class AdapterServices implements Services {
  private listeners = new Set<(event: AppEvent) => void>();
  private stopBridge: Unsubscribe | undefined;
  private generation = -1;
  private revision = -1;
  private start: Promise<void> | undefined;
  private stopping = false;
  private subscriptionEpoch = 0;
  private latestState: AppState | undefined;

  constructor(
    private readonly bridge: SessionBridge,
    private readonly refreshContributions: readonly RefreshContribution[] = [],
    bridges: ScreenBridges = {},
  ) {
    this.plan = bridges.plan;
    this.dashboard = bridges.dashboard;
    this.calendarBridge = bridges.calendar;
    this.availability = bridges.availability;
    this.authBridge = bridges.auth;
    this.settings = bridges.settings;
  }

  private readonly plan: PlanReadBridge | undefined;
  private readonly dashboard: DashboardContribution | undefined;
  private readonly calendarBridge: CalendarBridge | undefined;
  private readonly availability: AvailabilityBridge | undefined;
  private readonly authBridge: AuthBridge | undefined;
  private readonly settings: SettingsBridge | undefined;

  subscribe(listener: (event: AppEvent) => void): Unsubscribe {
    this.listeners.add(listener);
    if (this.listeners.size === 1) void this.startBridge();
    let active = true;
    return () => {
      if (!active) return;
      active = false;
      this.listeners.delete(listener);
      if (this.listeners.size === 0) this.stop();
    };
  }

  private async startBridge() {
    if (this.start) return this.start;
    this.stopping = false;
    const epoch = ++this.subscriptionEpoch;
    this.generation = -1;
    this.revision = -1;
    this.start = (async () => {
      try {
        // Installation must complete before the snapshot so an event cannot be missed in between.
        const stop = await this.bridge.subscribe(snapshot => this.accept(snapshot));
        if (this.stopping || this.listeners.size === 0 || epoch !== this.subscriptionEpoch) {
          stop();
          return;
        }
        this.stopBridge = stop;
        this.accept(await this.bridge.snapshot());
      } catch (error) {
        this.emit({ type: "failure", failure: scrubError(error, "subscribe") });
      }
    })();
    await this.start;
  }

  private stop() {
    this.stopping = true;
    this.subscriptionEpoch++;
    this.stopBridge?.();
    this.stopBridge = undefined;
    this.start = undefined;
  }

  private emit(event: AppEvent) {
    for (const listener of [...this.listeners]) listener(event);
  }

  private accept(value: SessionSnapshotV1) {
    let snapshot: SessionSnapshotV1;
    try { snapshot = readSnapshot(value); }
    catch (error) { this.emit({ type: "failure", failure: scrubError(error, "subscribe") }); return; }
    if (snapshot.generation < this.generation) return;
    if (snapshot.generation === this.generation && snapshot.revision <= this.revision) return;
    this.generation = snapshot.generation;
    this.revision = snapshot.revision;
    if (snapshot.state || snapshot.availability) {
      const next = snapshot.state ?? appState(snapshot);
      let state = snapshot.calendar
        ? {
          ...next,
          availableTabs: next.availableTabs
            ? next.availableTabs.includes("Calendar")
              ? next.availableTabs
              : [...next.availableTabs, "Calendar" as const]
            : undefined,
          calendar: { ...next.calendar, read: snapshot.calendar },
          timeOff: snapshot.timeOff ? timeOffFromSnapshot(snapshot.timeOff) : next.timeOff,
        }
        : snapshot.timeOff
          ? { ...next, timeOff: timeOffFromSnapshot(snapshot.timeOff) }
          : next;
      if (snapshot.dashboard !== undefined) {
        const dashboard = dashboardLoadable(snapshot.dashboard);
        const actionable = dashboard.value?.analysis.writableCount;
        state = {
          ...state,
          dashboard,
          ...(actionable == null ? {} : {
            suggestions: {
              ...state.suggestions,
              actionable,
            },
          }),
          ...(snapshotDashboardValue(snapshot.dashboard)?.today
            ? { today: snapshotDashboardValue(snapshot.dashboard)!.today! }
            : {}),
        };
      }
      this.latestState = this.latestSettings ? this.withSettings(state, this.latestSettings) : state;
      this.emit({ type: "state", state: this.latestState });
      return;
    }

    if (snapshot.calendar) {
      this.emit({ type: "calendar", calendar: snapshot.calendar });
      return;
    }
    this.emit({ type: "failure", failure: new UnavailableError("refresh") });
  }

  private acceptGenerator(generator: GeneratorState) {
    const state = this.latestState;
    if (!state) throw new UnavailableError("updateDraft");
    const next = { ...state, generator };
    this.latestState = next;
    this.emit({ type: "state", state: next });
  }

  private latestSettings: SettingsSnapshot | undefined;

  private withSettings(state: AppState, snapshot: SettingsSnapshot): AppState {
    return {
      ...state,
      settings: snapshot,
      preferences: {
        ...state.preferences,
        units: snapshot.display.units,
        theme: snapshot.display.theme,
        form: snapshot.display.formDisplay,
      },
    };
  }

  private acceptSettings(snapshot: SettingsSnapshot) {
    this.latestSettings = snapshot;
    const state = this.latestState;
    if (!state) return;
    const next = this.withSettings(state, snapshot);
    this.latestState = next;
    this.emit({ type: "state", state: next });
  }

  async refresh() {
    this.emit({ type: "loading" });
    try {
      if (this.start) await this.start;
      const [_, settings] = await Promise.all([
        Promise.all([
          ...this.refreshContributions.map(load => load()),
          ...(this.calendarBridge ? [this.calendarBridge.refresh()] : []),
          ...(this.dashboard && this.latestState?.availableTabs?.includes("Dashboard")
            ? [this.dashboard.refresh()]
            : []),
        ]),
        this.settings ? this.settings.refresh().catch(error => {
          if (!this.latestState?.connection && scrubError(error, "refresh").code === "UNAVAILABLE") return undefined;
          throw error;
        }) : Promise.resolve(undefined),
      ]);
      this.accept(await this.bridge.snapshot());
      if (settings) this.acceptSettings(settings);
    } catch (error) {
      throw scrubError(error, "refresh");
    }
  }

  async recover(request: RecoverRequest) {
    if (!request.pendingId.trim()) {
      throw new AdapterError("REJECTED", "recover", "The pending write could not be identified.");
    }
    if (request.action !== "check" && !request.attestation) {
      throw new AdapterError("REJECTED", "recover", "Confirm the recovery warning before continuing.");
    }
    try { return await this.bridge.recover({ ...request }); }
    catch (error) { throw scrubError(error, "recover"); }
  }

  private unavailablePromise(member: keyof Services): Promise<never> {
    // The attached handler keeps fire-and-forget view calls from becoming unhandled rejections.
    const error = new UnavailableError(member);
    this.emit({ type: "failure", failure: error });
    const rejected = Promise.reject(error);
    void rejected.catch(() => {});
    return rejected;
  }

  signIn = async (...args: Parameters<Services["signIn"]>): ReturnType<Services["signIn"]> => {
    if (!this.authBridge) return this.unavailablePromise("signIn");
    try {
      const [method, remember, ownerId = "", key = "", signal] = args;
      await this.authBridge.signIn(method, remember, ownerId, key, signal);
    } catch (error) { throw scrubError(error, "signIn"); }
  };
  logOut = async (...args: Parameters<Services["logOut"]>): ReturnType<Services["logOut"]> => {
    if (!this.authBridge) return this.unavailablePromise("logOut");
    try { await this.authBridge.logOut(...args); }
    catch (error) { throw scrubError(error, "logOut"); }
  };
  replaceKey = async (...args: Parameters<Services["replaceKey"]>): ReturnType<Services["replaceKey"]> => {
    if (!this.authBridge) return this.unavailablePromise("replaceKey");
    try { await this.authBridge.replaceKey(...args); }
    catch (error) { throw scrubError(error, "replaceKey"); }
  };
  setRememberCredentials = async (...args: Parameters<Services["setRememberCredentials"]>): ReturnType<Services["setRememberCredentials"]> => {
    if (!this.authBridge) return this.unavailablePromise("setRememberCredentials");
    try { await this.authBridge.setRememberCredentials(...args); }
    catch (error) { throw scrubError(error, "setRememberCredentials"); }
  };
  selectAthlete = (..._args: Parameters<Services["selectAthlete"]>): ReturnType<Services["selectAthlete"]> => this.unavailablePromise("selectAthlete");
  lookupAthlete = (..._args: Parameters<Services["lookupAthlete"]>): ReturnType<Services["lookupAthlete"]> => this.unavailablePromise("lookupAthlete");
  addAthlete = (..._args: Parameters<Services["addAthlete"]>): ReturnType<Services["addAthlete"]> => this.unavailablePromise("addAthlete");
  removeAthlete = (..._args: Parameters<Services["removeAthlete"]>): ReturnType<Services["removeAthlete"]> => this.unavailablePromise("removeAthlete");
  setPreferences = async (...args: Parameters<Services["setPreferences"]>): ReturnType<Services["setPreferences"]> => {
    if (!this.settings) return this.unavailablePromise("setPreferences");
    try { this.acceptSettings(await this.settings.setPreferences(args[0])); }
    catch (error) { throw scrubError(error, "setPreferences"); }
  };
  setCeiling = async (...args: Parameters<Services["setCeiling"]>): ReturnType<Services["setCeiling"]> => {
    if (!this.settings) return this.unavailablePromise("setCeiling");
    try { this.acceptSettings(await this.settings.setCeiling(args[0])); }
    catch (error) { throw scrubError(error, "setCeiling"); }
  };
  showMonth = async (month: string): Promise<void> => {
    if (!this.calendarBridge) return this.unavailablePromise("showMonth");
    try {
      await this.calendarBridge.showMonth({ month });
      this.accept(await this.bridge.snapshot());
    } catch (error) {
      throw scrubError(error, "showMonth");
    }
  };
  selectFolder = async (id: string): Promise<void> => {
    if (!this.calendarBridge) return this.unavailablePromise("selectFolder");
    try {
      await this.calendarBridge.selectFolder({ folderId: id || null });
      this.accept(await this.bridge.snapshot());
    } catch (error) {
      throw scrubError(error, "selectFolder");
    }
  };
  selectEntry = async (key: string | null): Promise<void> => {
    if (!this.calendarBridge) return this.unavailablePromise("selectEntry");
    try {
      await this.calendarBridge.selectEntry({ key });
      this.accept(await this.bridge.snapshot());
    } catch (error) {
      throw scrubError(error, "selectEntry");
    }
  };
  prepareCalendarEdit = async (entryKey: string, revision: number): Promise<CalendarEditCapability> => {
    if (!this.calendarBridge) return this.unavailablePromise("prepareCalendarEdit");
    try { return await this.calendarBridge.prepareEdit({ entryKey, revision }); }
    catch (error) { throw scrubError(error, "prepareCalendarEdit"); }
  };
  chooseCalendarMethod = async (reference: string, revision: number, method: string): Promise<CalendarEditCapability> => {
    if (!this.calendarBridge) return this.unavailablePromise("chooseCalendarMethod");
    try { return await this.calendarBridge.chooseMethod({ reference, revision, method }); }
    catch (error) { throw scrubError(error, "chooseCalendarMethod"); }
  };
  checkMove = (..._args: Parameters<Services["checkMove"]>): ReturnType<Services["checkMove"]> => this.unavailablePromise("checkMove");
  moveWorkout = (..._args: Parameters<Services["moveWorkout"]>): ReturnType<Services["moveWorkout"]> => this.unavailablePromise("moveWorkout");
  checkDelete = (..._args: Parameters<Services["checkDelete"]>): ReturnType<Services["checkDelete"]> => this.unavailablePromise("checkDelete");
  deleteWorkout = (..._args: Parameters<Services["deleteWorkout"]>): ReturnType<Services["deleteWorkout"]> => this.unavailablePromise("deleteWorkout");
  openSpanEditor = async (...args: Parameters<Services["openSpanEditor"]>): ReturnType<Services["openSpanEditor"]> => {
    if (!this.availability) return this.unavailablePromise("openSpanEditor");
    try { return await this.availability.openSpanEditor(args[0]); }
    catch (error) { throw scrubError(error, "openSpanEditor"); }
  };
  saveSpan = async (...args: Parameters<Services["saveSpan"]>): ReturnType<Services["saveSpan"]> => {
    if (!this.availability) return this.unavailablePromise("saveSpan");
    try { return await this.availability.saveSpan(args[0]); }
    catch (error) { throw scrubError(error, "saveSpan"); }
  };
  deleteSpan = async (...args: Parameters<Services["deleteSpan"]>): ReturnType<Services["deleteSpan"]> => {
    if (!this.availability) return this.unavailablePromise("deleteSpan");
    try { return await this.availability.deleteSpan(args[0]); }
    catch (error) { throw scrubError(error, "deleteSpan"); }
  };
  resolveSpan = async (...args: Parameters<Services["resolveSpan"]>): ReturnType<Services["resolveSpan"]> => {
    if (!this.availability) return this.unavailablePromise("resolveSpan");
    try { return await this.availability.resolveSpan(args[0], args[1]); }
    catch (error) { throw scrubError(error, "resolveSpan"); }
  };
  updateDraft = async (...args: Parameters<Services["updateDraft"]>): ReturnType<Services["updateDraft"]> => {
    if (!this.plan) return this.unavailablePromise("updateDraft");
    try { this.acceptGenerator(await this.plan.updateDraft(args[0])); }
    catch (error) { throw scrubError(error, "updateDraft"); }
  };
  addRaceResult = async (...args: Parameters<Services["addRaceResult"]>): ReturnType<Services["addRaceResult"]> => {
    if (!this.plan) return this.unavailablePromise("addRaceResult");
    try { this.acceptGenerator(await this.plan.addRaceResult(args[0])); }
    catch (error) { throw scrubError(error, "addRaceResult"); }
  };
  reviewReplace = (..._args: Parameters<Services["reviewReplace"]>): ReturnType<Services["reviewReplace"]> => this.unavailablePromise("reviewReplace");
  createPlan = (..._args: Parameters<Services["createPlan"]>): ReturnType<Services["createPlan"]> => this.unavailablePromise("createPlan");
  updateGoal = (..._args: Parameters<Services["updateGoal"]>): ReturnType<Services["updateGoal"]> => this.unavailablePromise("updateGoal");
  openRealign = (..._args: Parameters<Services["openRealign"]>): ReturnType<Services["openRealign"]> => this.unavailablePromise("openRealign");
  closeRealign = (..._args: Parameters<Services["closeRealign"]>): ReturnType<Services["closeRealign"]> => this.unavailablePromise("closeRealign");
  previewRealign = (..._args: Parameters<Services["previewRealign"]>): ReturnType<Services["previewRealign"]> => this.unavailablePromise("previewRealign");
  realign = (..._args: Parameters<Services["realign"]>): ReturnType<Services["realign"]> => this.unavailablePromise("realign");
  setFilter = (..._args: Parameters<Services["setFilter"]>): ReturnType<Services["setFilter"]> => this.unavailablePromise("setFilter");
  selectSuggestionsPlan = (..._args: Parameters<Services["selectSuggestionsPlan"]>): ReturnType<Services["selectSuggestionsPlan"]> => this.unavailablePromise("selectSuggestionsPlan");
  analyse = (..._args: Parameters<Services["analyse"]>): ReturnType<Services["analyse"]> => this.unavailablePromise("analyse");
  reviewSuggestion = (..._args: Parameters<Services["reviewSuggestion"]>): ReturnType<Services["reviewSuggestion"]> => this.unavailablePromise("reviewSuggestion");
  decideSuggestion = (..._args: Parameters<Services["decideSuggestion"]>): ReturnType<Services["decideSuggestion"]> => this.unavailablePromise("decideSuggestion");
  applyAway = (..._args: Parameters<Services["applyAway"]>): ReturnType<Services["applyAway"]> => this.unavailablePromise("applyAway");
  setThreshold = (..._args: Parameters<Services["setThreshold"]>): ReturnType<Services["setThreshold"]> => this.unavailablePromise("setThreshold");
}
