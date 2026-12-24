import {
  AdapterError, AdapterServices, type CalendarBridge, type RecoverRequest, type SessionBridge,
  type SessionSnapshotV1, type SettingsSnapshot, type SpanEditorTarget, type SpanSaveOperation, type Unsubscribe,
  type CeilingEdit, type DisplayPreferencePatch,
} from "@runningcoach/ui";
import { BrowserCredentialStore } from "./browserCredentialStore";
import { BrowserDisplay } from "./browserDisplay";
import { WebStorage } from "./browserStorage";

export interface WasmSession {
  default(): Promise<unknown>;
  browser_configure(port: ReturnType<BrowserCredentialStore["wasmPort"]>): void;
  browser_configure_test?(port: ReturnType<BrowserCredentialStore["wasmPort"]>): void;
  connect_key(ownerId: string, key: string, signal?: AbortSignal): Promise<void>;
  restore(): Promise<void>;
  replace_key(key: string): Promise<void>;
  logout(clearLocalData: boolean): Promise<void>;
  session_subscribe(listener: (snapshot: SessionSnapshotV1) => void): Unsubscribe | Promise<Unsubscribe>;
  session_snapshot(): SessionSnapshotV1 | Promise<SessionSnapshotV1>;
  session_recover(request: RecoverRequest): void | Promise<void>;
  settingsSnapshot(): SettingsSnapshot | Promise<SettingsSnapshot>;
  settingsSetPreferences(patch: DisplayPreferencePatch): SettingsSnapshot | Promise<SettingsSnapshot>;
  settingsSetCeiling(edit: CeilingEdit): SettingsSnapshot | Promise<SettingsSnapshot>;
  calendarRefresh(): void | Promise<void>;
  calendarShowMonth(request: { month: string }): void | Promise<void>;
  calendarSelectFolder(request: { folderId: string | null }): void | Promise<void>;
  calendarSelectEntry(request: { key: string | null }): void | Promise<void>;
  availabilityOpenSpanEditor(target: SpanEditorTarget): unknown | Promise<unknown>;
  availabilitySaveSpan(operation: SpanSaveOperation): unknown | Promise<unknown>;
  availabilityDeleteSpan(request: { checkedRowRef: string }): unknown | Promise<unknown>;
  availabilityResolveSpan(request: { checkedRowRef: string; end: string }): unknown | Promise<unknown>;
}

type WasmInitializer = (module: WasmSession, port: ReturnType<BrowserCredentialStore["wasmPort"]>) => void;

function createComposition(initializer: WasmInitializer) {
  const browserCredentials = new BrowserCredentialStore(
    new WebStorage(window.sessionStorage),
    new WebStorage(window.localStorage),
  );
  const browserDisplay = new BrowserDisplay(new WebStorage(window.localStorage));
  let modulePromise: Promise<WasmSession> | undefined;
  async function loadSession(): Promise<WasmSession> {
    modulePromise ??= (async () => {
    const base = import.meta.env.BASE_URL;
    const module = await import(/* @vite-ignore */ `${base}wasm/runningcoach_wasm_core.js`) as WasmSession;
    await module.default();
    initializer(module, browserCredentials.wasmPort());
    await module.restore();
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

  const authBridge = {
    async signIn(
      method: "OAuth" | "API key",
      remember: boolean,
      ownerId: string,
      key: string,
      signal?: AbortSignal,
    ) {
      if (method === "OAuth") {
        throw new AdapterError("REJECTED", "signIn", "OAuth sign-in is not available.");
      }
      if (!ownerId.trim() || !key.trim()) {
        throw new AdapterError("REJECTED", "signIn", "Enter your API key and athlete id.");
      }
      signal?.throwIfAborted();
      browserCredentials.setRemember(remember);
      const module = await loadSession();
      signal?.throwIfAborted();
      await module.connect_key(ownerId.trim(), key.trim(), signal);
    },
    async replaceKey(key: string) {
      if (!key.trim()) {
        throw new AdapterError("REJECTED", "replaceKey", "Enter the new API key.");
      }
      const module = await loadSession();
      await module.replace_key(key.trim());
    },
    async logOut(clear: boolean) {
      const module = await loadSession();
      await module.logout(clear);
      if (clear) {
        browserCredentials.setRemember(false);
        browserDisplay.clear();
      }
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

  const settingsBridge = {
    async refresh() {
      const module = await loadSession();
      return module.settingsSnapshot();
    },
    async setPreferences(patch: DisplayPreferencePatch) {
      const module = await loadSession();
      return module.settingsSetPreferences(patch);
    },
    async setCeiling(edit: CeilingEdit) {
      const module = await loadSession();
      return module.settingsSetCeiling(edit);
    },
  };

  return { bridge, authBridge, calendarBridge, settingsBridge };
}

/** Browser-only composition. Generated Wasm stays behind this adapter boundary. */
export class WasmServices extends AdapterServices {
  constructor(initializer: WasmInitializer = (module, port) => module.browser_configure(port)) {
    const { bridge, authBridge, calendarBridge, settingsBridge } = createComposition(initializer);
    super(bridge, [], { calendar: calendarBridge, auth: authBridge, settings: settingsBridge });
  }
}
