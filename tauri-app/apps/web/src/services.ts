import {
  AdapterServices, type RecoverRequest, type SessionBridge, type SessionSnapshotV1, type Unsubscribe,
} from "@runningcoach/ui";

export interface WasmSession {
  default(): Promise<unknown>;
  session_subscribe(listener: (snapshot: SessionSnapshotV1) => void): Unsubscribe | Promise<Unsubscribe>;
  session_snapshot(): SessionSnapshotV1 | Promise<SessionSnapshotV1>;
  session_recover(request: RecoverRequest): void | Promise<void>;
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

/** Browser-only composition. Generated Wasm stays behind this adapter boundary. */
export class WasmServices extends AdapterServices {
  constructor(sessionBridge: SessionBridge = bridge) {
    super(sessionBridge);
  }
}
