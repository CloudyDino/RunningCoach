import {
  AdapterServices, type CalendarBridge, type RecoverRequest, type SessionBridge,
  type SessionSnapshotV1, type SpanEditorTarget, type SpanSaveOperation, type Unsubscribe,
} from "@runningcoach/ui";

export interface WasmSession {
  default(): Promise<unknown>;
  session_subscribe(listener: (snapshot: SessionSnapshotV1) => void): Unsubscribe | Promise<Unsubscribe>;
  session_snapshot(): SessionSnapshotV1 | Promise<SessionSnapshotV1>;
  session_recover(request: RecoverRequest): void | Promise<void>;
  calendarRefresh(): void | Promise<void>;
  calendarShowMonth(request: { month: string }): void | Promise<void>;
  calendarSelectFolder(request: { folderId: string | null }): void | Promise<void>;
  calendarSelectEntry(request: { key: string | null }): void | Promise<void>;
  availabilityOpenSpanEditor(target: SpanEditorTarget): unknown | Promise<unknown>;
  availabilitySaveSpan(operation: SpanSaveOperation): unknown | Promise<unknown>;
  availabilityDeleteSpan(request: { checkedRowRef: string }): unknown | Promise<unknown>;
  availabilityResolveSpan(request: { checkedRowRef: string; end: string }): unknown | Promise<unknown>;
}

let modulePromise: Promise<WasmSession> | undefined;
async function loadSession(): Promise<WasmSession> {
  modulePromise ??= (async () => {
    const base = import.meta.env.BASE_URL;
    const module = await import(/* @vite-ignore */ `${base}wasm/runningcoach_wasm_core.js`) as WasmSession;
    await module.default();
    return module;
  })();
  return modulePromise;
}

const bridge: SessionBridge = {
  async subscribe(listener) {
    const module = await loadSession();
    const dispose = await module.session_subscribe(listener);
    if (typeof dispose !== "function") throw new Error("The Wasm subscription did not return disposal.");
    return dispose;
  },
  async snapshot() {
    const module = await loadSession();
    return module.session_snapshot();
  },
  async recover(request) {
    const module = await loadSession();
    await module.session_recover(request);
  },
};

const calendarBridge: CalendarBridge = {
  async refresh() {
    const module = await loadSession();
    await module.calendarRefresh();
  },
  async showMonth(request) {
    const module = await loadSession();
    await module.calendarShowMonth(request);
  },
  async selectFolder(request) {
    const module = await loadSession();
    await module.calendarSelectFolder(request);
  },
  async selectEntry(request) {
    const module = await loadSession();
    await module.calendarSelectEntry(request);
  },
};

/** Browser-only composition. Generated Wasm stays behind this adapter boundary. */
export class WasmServices extends AdapterServices {
  constructor(sessionBridge: SessionBridge = bridge) {
    super(sessionBridge, [], { calendar: calendarBridge });
  }
}
