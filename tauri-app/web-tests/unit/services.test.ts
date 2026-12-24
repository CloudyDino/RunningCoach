import { describe, expect, it, vi } from "vitest";
import {
  AdapterServices, type CalendarBridge, type DashboardContribution, type PlanReadBridge, type SessionBridge,
  type SessionSnapshotV1, type SettingsBridge, UnavailableError,
} from "../../packages/ui/src/services/adapter";
import { fixtureTimeOffSnapshot } from "../../packages/ui/src/services/timeOff";
import {
  openSpanEditorPolicy, validateSpanResolve, validateSpanSave,
} from "../../packages/ui/src/services/spanEditor";
import type {
  AppEvent as EventType, AppState as StateType, CalendarReadState, DashboardReadDTO, GeneratorState, PlanDraft,
  SettingsSnapshot,
} from "../../packages/ui/src/services/types";

const state = (name = "state") => ({ marker: name } as unknown as StateType);
const snapshot = (generation: number, revision: number, name = `${generation}:${revision}`): SessionSnapshotV1 =>
  ({ generation, revision, state: state(name) });

describe("Services adapter", () => {
  it("subscribes before its initial snapshot and disposes synchronously", async () => {
    const order: string[] = [];
    let disposed = 0;
    let snapshotReady!: (value: SessionSnapshotV1) => void;
    const bridge: SessionBridge = {
      subscribe() {
        order.push("subscribe");
        return () => { disposed++; };
      },
      snapshot() {
        order.push("snapshot");
        return new Promise(resolve => { snapshotReady = resolve; });
      },
      recover() { return Promise.resolve(); },
    };
    const services = new AdapterServices(bridge);
    const events: EventType[] = [];
    const unsubscribe = services.subscribe(event => events.push(event));
    await viWaitFor(() => expect(order).toEqual(["subscribe", "snapshot"]));
    snapshotReady(snapshot(1, 1));
    await viWaitFor(() => expect(events.some(event => event.type === "state")).toBe(true));
    unsubscribe();
    unsubscribe();
    expect(disposed).toBe(1);
  });

  it("merges events only by monotonic generation and revision", async () => {
    let listener!: (value: SessionSnapshotV1) => void;
    const bridge: SessionBridge = {
      subscribe(next) { listener = next; return () => {}; },
      snapshot: async () => snapshot(3, 4, "initial"),
      recover() { return Promise.resolve(); },
    };
    const names: string[] = [];
    const services = new AdapterServices(bridge);
    services.subscribe(event => {
      if (event.type === "state") names.push((event.state as unknown as { marker: string }).marker);
    });
    await viWaitFor(() => expect(names).toEqual(["initial"]));
    listener(snapshot(3, 4, "duplicate"));
    listener(snapshot(2, 99, "old-generation"));
    listener(snapshot(3, 3, "old-revision"));
    listener(snapshot(3, 5, "new-revision"));
    listener(snapshot(4, 0, "new-session"));
    expect(names).toEqual(["initial", "new-revision", "new-session"]);
  });

  it("publishes typed unavailable state without falling through", async () => {
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => snapshot(0, 0),
      recover: async () => { throw new Error("must not be reached"); },
    };
    const services = new AdapterServices(bridge);
    const events: EventType[] = [];
    services.subscribe(event => events.push(event));
    await expect(services.showMonth("2026-12-01")).rejects.toMatchObject({
      name: "Unavailable", code: "UNAVAILABLE", member: "showMonth",
    });
    expect(events).toContainEqual({
      type: "failure",
      failure: expect.objectContaining({ code: "UNAVAILABLE", member: "showMonth" }),
    });
  });

  it("keeps every production availability write route disabled", async () => {
    const services = new AdapterServices({
      subscribe: () => () => {},
      snapshot: async () => snapshot(0, 0),
      recover: async () => {},
    });
    const target = {
      kind: "new" as const,
      category: "HOLIDAY" as const,
      first: "2026-12-21",
      last: "2026-12-21",
    };
    await expect(services.openSpanEditor(target)).rejects.toMatchObject({
      code: "UNAVAILABLE",
      member: "openSpanEditor",
    });
    await expect(services.saveSpan({
      kind: "create",
      intentRef: "ref",
      fields: {
        category: "HOLIDAY",
        first: "2026-12-21",
        last: "2026-12-21",
        availability: "UNAVAILABLE",
        name: "Holiday",
      },
    })).rejects.toMatchObject({ code: "UNAVAILABLE", member: "saveSpan" });
    await expect(services.deleteSpan("row-ref")).rejects.toMatchObject({
      code: "UNAVAILABLE",
      member: "deleteSpan",
    });
    await expect(services.resolveSpan("row-ref", "2026-12-21")).rejects.toMatchObject({
      code: "UNAVAILABLE",
      member: "resolveSpan",
    });
  });

  it("projects checked calendar rows into older groups without making legacy markers resolve-eligible", () => {
    const legacy = {
      key: "span:legacy", eventId: "8001", day: "2026-12-01", first: "2026-12-01", last: "2026-12-06",
      kind: "SICK", name: "Legacy ordinary span", note: "synthetic legacy",
      availability: "UNAVAILABLE", capSec: null, label: "Sick", title: "Legacy ordinary span",
      dates: "2026-12-01 – 2026-12-06", canTrainSports: null,
      externalId: "runningcoach:injury:v1:active:legacy-a",
      injuryReport: false, injuryResolvedOn: null, starts: true, ends: true, showsLabel: true,
    };
    const older = {
      ...legacy, key: "span:older", eventId: "8002", first: "2026-08-01", last: "2026-08-02",
      externalId: null, name: "Older holiday", kind: "HOLIDAY", injuryReport: false,
    };
    const read = {
      today: "2026-12-21", month: "2026-12-01", error: null,
      weeks: [{ days: [{ spans: [legacy, older] }] }],
    } as unknown as CalendarReadState;
    const projected = fixtureTimeOffSnapshot(read, [
      { id: "8001", checkedRowRef: "checked-legacy" },
      { id: "8002", checkedRowRef: "checked-older" },
    ], [], "2026-12-21");

    expect(projected.groups.recent.map(row => row.checkedRowRef)).toEqual(["checked-legacy"]);
    expect(projected.groups.older.map(row => row.checkedRowRef)).toEqual(["checked-older"]);
    expect(projected.groups.recent[0].span.injuryReport).toEqual({ kind: "none" });
    expect(JSON.stringify(projected)).not.toContain("8001");
    expect(JSON.stringify(projected)).not.toContain("runningcoach:injury");
  });

  it("validates span saves through the one ticket and preserves an untouched cap precisely", () => {
    const editor = openSpanEditorPolicy({
      ticketRef: "ticket-ref",
      fields: {
        category: "HOLIDAY", first: "2026-08-01", last: "2026-08-02",
        availability: "LIMITED", capSec: 2701, name: "Custom name", note: "Keep me",
      },
      allowedActions: ["edit", "delete", "resolve"],
      createReportIntentRef: null,
      checkedRowRef: "checked-ref",
      refusal: null,
    });
    expect(validateSpanSave(editor, editor.draft, "edit")).toMatchObject({
      kind: "edit",
      checkedRowRef: "checked-ref",
      fields: { capSec: 2701, name: "Custom name" },
    });
    expect(() => validateSpanSave(editor, { ...editor.draft, minutes: "1.5", minutesTouched: true }, "edit"))
      .toThrow("whole minutes");
    const withoutCap = validateSpanSave(editor, {
      ...editor.draft, minutes: "", minutesTouched: true,
    }, "edit");
    expect(withoutCap.kind).toBe("edit");
    expect("capSec" in withoutCap.fields).toBe(false);
    expect(() => validateSpanSave(editor, editor.draft, "create")).toThrow("not available");
    expect(validateSpanSave(editor, {
      ...editor.draft, category: "SICK", name: "Holiday",
    }, "edit")).toMatchObject({ fields: { category: "SICK", name: "Sick" } });
    expect(validateSpanSave(editor, {
      ...editor.draft, category: "SICK", name: "Conference",
    }, "edit")).toMatchObject({ fields: { category: "SICK", name: "Conference" } });

    const create = openSpanEditorPolicy({
      ticketRef: "create-ticket",
      fields: {
        category: "INJURED", first: "2026-12-21", last: "2026-12-21",
        availability: "NORMAL", name: "Injury",
      },
      allowedActions: ["create", "report"],
      createReportIntentRef: "intent-ref",
      checkedRowRef: null,
      refusal: null,
    });
    expect(validateSpanSave(create, create.draft, "report")).toMatchObject({
      kind: "report", intentRef: "intent-ref",
    });
    expect(() => validateSpanResolve(editor, "2026-08-03", "2026-08-02"))
      .toThrow("after the athlete");
  });

  it("routes Calendar intents and refresh through the 04 bridge", async () => {
    const current = vi.fn(async () => {});
    const calendarSnapshot = { schemaVersion: 1, revision: 7, marker: "calendar" } as never;
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => ({ generation: 1, revision: 1, calendar: calendarSnapshot }),
      recover: async () => {},
    };
    const calendar: CalendarBridge = {
      refresh: vi.fn(async () => {}),
      showMonth: vi.fn(async () => {}),
      selectFolder: vi.fn(async () => {}),
      selectEntry: vi.fn(async () => {}),
      prepareEdit: vi.fn(async () => ({ kind: "ready" as const, reference: "edit-ref", method: "DANIELS" })),
      chooseMethod: vi.fn(async () => ({ kind: "ready" as const, reference: "edit-ref", method: "DANIELS" })),
    };
    const services = new AdapterServices(bridge, [current], { calendar });
    const events: EventType[] = [];
    services.subscribe(event => events.push(event));
    await services.refresh();
    await services.showMonth("2027-03-01");
    await services.selectFolder("8");
    await services.selectFolder("");
    await services.selectEntry("event:42");
    await services.selectEntry(null);
    await expect(services.prepareCalendarEdit("event:42", 9)).resolves.toMatchObject({ kind: "ready" });
    await expect(services.chooseCalendarMethod("edit-ref", 10, "DANIELS")).resolves.toMatchObject({ kind: "ready" });
    expect(current).toHaveBeenCalledTimes(1);
    expect(calendar.refresh).toHaveBeenCalledTimes(1);
    expect(calendar.showMonth).toHaveBeenCalledWith({ month: "2027-03-01" });
    expect(calendar.selectFolder).toHaveBeenCalledWith({ folderId: "8" });
    expect(calendar.selectFolder).toHaveBeenLastCalledWith({ folderId: null });
    expect(calendar.selectEntry).toHaveBeenNthCalledWith(1, { key: "event:42" });
    expect(calendar.selectEntry).toHaveBeenNthCalledWith(2, { key: null });
    expect(calendar.prepareEdit).toHaveBeenCalledWith({ entryKey: "event:42", revision: 9 });
    expect(calendar.chooseMethod).toHaveBeenCalledWith({
      reference: "edit-ref",
      revision: 10,
      method: "DANIELS",
    });
    expect(events).toContainEqual({
      type: "calendar",
      calendar: expect.objectContaining({ revision: 7 }),
    });
  });

  it("routes display patches and ceiling edits through the Settings bridge", async () => {
    const current = {
      marker: "original",
      preferences: { units: "Miles", theme: "Match system", form: "Follow intervals.icu", ceiling: 47 },
    } as unknown as StateType;
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => ({ generation: 1, revision: 1, state: current }),
      recover: async () => {},
    };
    const changed: SettingsSnapshot = {
      display: { units: "Kilometres", theme: "Dark", formDisplay: "Absolute" },
      effectiveForm: { percent: false, source: "owner-profile" },
      ceiling: {
        amountMeters: 75_000,
        amountSeconds: null,
        editable: false,
        reason: "Volume ceiling writes are not available until plan write enablement completes.",
      },
    };
    const settings: SettingsBridge = {
      refresh: vi.fn(async () => changed),
      setPreferences: vi.fn(async () => changed),
      setCeiling: vi.fn(async () => changed),
    };
    const services = new AdapterServices(bridge, [], { settings });
    const states: StateType[] = [];
    services.subscribe(event => { if (event.type === "state") states.push(event.state); });
    await viWaitFor(() => expect(states).toHaveLength(1));

    await services.refresh();
    await services.setPreferences({ units: "Kilometres", theme: "Dark", form: "Absolute" });
    await services.setCeiling({ amount: 75_000, unit: "metres" });

    expect(settings.refresh).toHaveBeenCalledTimes(1);
    expect(settings.setPreferences).toHaveBeenCalledWith({
      units: "Kilometres", theme: "Dark", form: "Absolute",
    });
    expect(settings.setCeiling).toHaveBeenCalledWith({ amount: 75_000, unit: "metres" });
    expect(states.at(-1)).toMatchObject({
      settings: changed,
      preferences: { units: "Kilometres", theme: "Dark", form: "Absolute" },
    });
  });

  it("scrubs bridge failures and validates exact recovery IDs and attestations", async () => {
    const secret = "https://intervals.icu?token=secret";
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => snapshot(0, 0),
      recover: async () => { throw { code: "INTERNAL", message: secret }; },
    };
    const services = new AdapterServices(bridge);
    await expect(services.recover({ pendingId: "", action: "check" })).rejects.toThrow("could not be identified");
    await expect(services.recover({ pendingId: "exact", action: "release" })).rejects.toThrow("Confirm");
    const failure = await services.recover({ pendingId: "exact", action: "check" }).catch(error => error);
    expect(failure.message).not.toContain(secret);
    await expect(services.setPreferences({ theme: "Dark" })).rejects.toBeInstanceOf(UnavailableError);
    await expect(services.setCeiling({ amount: 80_000, unit: "metres" }))
      .rejects.toBeInstanceOf(UnavailableError);
  });

  it("routes an injected plan read edit and republishes the holder state", async () => {
    const original = {
      marker: "original",
      generator: { draftRevision: 4, selectionEpoch: 2 },
    } as unknown as StateType;
    const draft = {
      name: "Base", type: "Base building", method: "Daniels", start: "2026-12-14", race: "",
      raceDistance: "5K", goal: "", weeks: "8", runs: 4, days: [0, 1, 3, 6], longDay: 6,
      startVolume: "20", peakVolume: "35", downEvery: null, hardEfforts: [], postRaceDate: "",
    } satisfies PlanDraft;
    const nextGenerator = {
      draft, draftRevision: 5, selectionEpoch: 2, errors: {}, historyWeeks: 26,
      volumeUnit: "mi", anchor: { source: "none" },
      preview: { status: "waiting" },
    } satisfies GeneratorState;
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => ({ generation: 1, revision: 1, state: original }),
      recover: async () => {},
    };
    const plan: PlanReadBridge = {
      updateDraft: vi.fn(async () => nextGenerator),
      addRaceResult: vi.fn(async () => nextGenerator),
    };
    const services = new AdapterServices(bridge, [], { plan });
    const states: StateType[] = [];
    services.subscribe(event => { if (event.type === "state") states.push(event.state); });
    await viWaitFor(() => expect(states).toHaveLength(1));

    await services.updateDraft({ revision: 4, selectionEpoch: 2, draft });

    expect(plan.updateDraft).toHaveBeenCalledWith({ revision: 4, selectionEpoch: 2, draft });
    expect(states.at(-1)?.generator.draftRevision).toBe(5);
  });

  it("consumes a real Dashboard snapshot without enabling its tab", async () => {
    const entry = {
      date: "2026-12-09", title: "Easy", status: "PLANNED", kind: "EASY", zone: "E", race: false,
      plannedDistanceM: 1609.344, plannedTimeSec: 600, elapsedTimeSec: null, movingTimeSec: null,
      paceSecPerKm: null, paceSecPerMi: null, workoutId: "w1", eventId: null, activityId: null,
      fromAppliedPlan: true, steps: [{
        label: "easy", zone: "E", durationSec: 600, distanceM: 1609.344, distanceUnit: "mi",
        paceSecPerMi: [530, 580], intensity: "active", reps: null, steps: null,
      }],
    } as const;
    const dashboard = {
      schemaVersion: 1, athleteId: "i1", loading: false, error: null, today: "2026-12-09",
      recent: [{
        id: "a1", date: "2026-12-09", name: "Morning run", distanceM: 1609.344,
        elapsedTimeSec: 660, movingTimeSec: 620, movingPaceSecPerKm: 385, movingPaceSecPerMi: 620,
        averageHeartrate: null,
      }],
      weeks: [{ start: "2026-12-07", distanceM: 1609.344, movingTimeSec: 620, runCount: 1 }],
      readiness: null,
      fitness: {
        schemaVersion: 1, today: "2026-12-09", current: "2026-12-09", formAsPercent: true, dashProjected: true,
        days: [{
          date: "2026-12-09", fitness: 50, fatigue: 55, formRaw: -5, formDisplay: -10,
          formPlot: -10, zone: "GREY", projected: false,
        }],
      },
      plan: {
        planId: "p1", planName: "Base", thisWeek: [entry], today: [entry, { ...entry, workoutId: "w2", title: "Strides" }],
        upcoming: [entry, { ...entry, workoutId: "w2", title: "Strides" }], plannedWeeks: [],
        paceCard: { vdot: null, rows: [{ zone: "E", label: "Easy (E)", fastSecPerMi: 530, slowSecPerMi: 580 }] },
        activeSpan: null, planWeek: null, season: null,
        pacesEstimated: false, pacesProjected: false, pacesStartDate: null, pacesBeforeStart: false,
      },
      planUnavailable: false, noPlanApplied: false, ceilingM: null, loadedAt: null, localRecordMissing: false,
      effectiveForm: { schemaVersion: 1, display: "FOLLOW_INTERVALS", formAsPercent: false, ownerReadFailed: false },
      analysis: { state: "ready", loading: false, error: null, rows: [], count: 1, writableCount: 3 },
    } satisfies DashboardReadDTO;
    const original = { marker: "base", availableTabs: ["Settings"], dashboard: { loading: false } } as unknown as StateType;
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => ({ generation: 1, revision: 1, state: original, dashboard }),
      recover: async () => {},
    };
    const states: StateType[] = [];
    new AdapterServices(bridge).subscribe(event => { if (event.type === "state") states.push(event.state); });
    await viWaitFor(() => expect(states).toHaveLength(1));

    expect(states[0].dashboard).toMatchObject({
      loading: false,
      value: {
        planApplied: true,
        today: [
          expect.objectContaining({
            id: "w1", kind: "Easy",
            steps: [expect.objectContaining({ label: "easy", seconds: 600, miles: 1, pace: [530, 580] })],
          }),
          expect.objectContaining({ id: "w2" }),
        ],
        upcoming: expect.arrayContaining([expect.objectContaining({ workouts: expect.any(Array) })]),
        analysis: { writableCount: 3 },
        fitness: { points: [expect.objectContaining({ formRaw: -5, formDisplay: -10, formPlot: -10 })] },
        runs: [expect.objectContaining({ elapsedSeconds: 660, movingSeconds: 620, pace: 620 })],
        paces: { vdot: null },
      },
    });
    expect(states[0].suggestions.actionable).toBe(3);
    expect(states[0].availableTabs).toEqual(["Settings"]);
  });

  it("refreshes an optional Dashboard contribution and preserves unavailable state without one", async () => {
    const dashboard: DashboardContribution = { refresh: vi.fn(async () => {}) };
    const bridge: SessionBridge = {
      subscribe: () => () => {},
      snapshot: async () => ({
        generation: 1,
        revision: 1,
        state: {
          availableTabs: ["Dashboard"],
          dashboard: { loading: false, error: "Dashboard is not connected to a read service in this build." },
        } as unknown as StateType,
      }),
      recover: async () => {},
    };
    const states: StateType[] = [];
    const services = new AdapterServices(bridge, [], { dashboard });
    services.subscribe(event => { if (event.type === "state") states.push(event.state); });
    await viWaitFor(() => expect(states).toHaveLength(1));
    expect(states[0].dashboard.error).toContain("not connected");
    await services.refresh();
    expect(dashboard.refresh).toHaveBeenCalledOnce();
  });
});

async function viWaitFor(assertion: () => void) {
  await vi.waitFor(assertion);
}
