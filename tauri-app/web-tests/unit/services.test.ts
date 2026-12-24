import { describe, expect, it, vi } from "vitest";
import {
  AdapterServices, type CalendarBridge, type PlanReadBridge, type SessionBridge, type SessionSnapshotV1,
  type SettingsBridge, UnavailableError,
} from "../../packages/ui/src/services/adapter";
import type {
  AppEvent as EventType, AppState as StateType, GeneratorState, PlanDraft, SettingsSnapshot,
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
    expect(current).toHaveBeenCalledTimes(1);
    expect(calendar.refresh).toHaveBeenCalledTimes(1);
    expect(calendar.showMonth).toHaveBeenCalledWith({ month: "2027-03-01" });
    expect(calendar.selectFolder).toHaveBeenCalledWith({ folderId: "8" });
    expect(calendar.selectFolder).toHaveBeenLastCalledWith({ folderId: null });
    expect(calendar.selectEntry).toHaveBeenNthCalledWith(1, { key: "event:42" });
    expect(calendar.selectEntry).toHaveBeenNthCalledWith(2, { key: null });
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
});

async function viWaitFor(assertion: () => void) {
  await vi.waitFor(assertion);
}
