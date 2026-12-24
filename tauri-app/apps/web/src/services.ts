import {
  AdapterError, AdapterServices, type CalendarBridge, type RecoverRequest, type RecoveryReceipt, type SessionBridge,
  type SessionSnapshotV1, type SettingsSnapshot, type SpanEditorTarget, type SpanSaveOperation,
  type Unsubscribe, type CeilingEdit, type DisplayPreferencePatch, type CalendarEditCapability,
} from "@runningcoach/ui";
import { BrowserCredentialStore } from "./browserCredentialStore";
import { BrowserDisplay } from "./browserDisplay";
import { BrowserOAuthRedirect, type OAuthRedirect } from "./browserOAuthRedirect";
import { WebStorage } from "./browserStorage";

export interface WasmSession {
  default(): Promise<unknown>;
  browser_configure(port: ReturnType<BrowserCredentialStore["wasmPort"]>): void;
  browser_configure_test?(port: ReturnType<BrowserCredentialStore["wasmPort"]>): void;
  connect_key(ownerId: string, key: string, signal?: AbortSignal): Promise<void>;
  finish_oauth(code: string, verifier: string): Promise<void>;
  refuse_oauth(message: string): void;
  restore(): Promise<void>;
  replace_key(key: string): Promise<void>;
  logout(clearLocalData: boolean): Promise<void>;
  set_remember_credentials(remember: boolean): Promise<void>;
  session_subscribe(listener: (snapshot: SessionSnapshotV1) => void): Unsubscribe | Promise<Unsubscribe>;
  session_snapshot(): SessionSnapshotV1 | Promise<SessionSnapshotV1>;
  session_recover(request: RecoverRequest): RecoveryReceipt | Promise<RecoveryReceipt>;
  settingsSnapshot(): SettingsSnapshot | Promise<SettingsSnapshot>;
  settingsSetPreferences(patch: DisplayPreferencePatch): SettingsSnapshot | Promise<SettingsSnapshot>;
  settingsSetCeiling(edit: CeilingEdit): SettingsSnapshot | Promise<SettingsSnapshot>;
  calendarRefresh(): void | Promise<void>;
  calendarShowMonth(request: { month: string }): void | Promise<void>;
  calendarSelectFolder(request: { folderId: string | null }): void | Promise<void>;
  calendarSelectEntry(request: { key: string | null }): void | Promise<void>;
  calendarPrepareEdit(request: { entryKey: string; revision: number }): CalendarEditCapability | Promise<CalendarEditCapability>;
  calendarChooseMethod(request: { reference: string; revision: number; method: string }): CalendarEditCapability | Promise<CalendarEditCapability>;
  dashboardRefresh(): void | Promise<void>;
  availabilityOpenSpanEditor(target: SpanEditorTarget): unknown | Promise<unknown>;
  availabilitySaveSpan(operation: SpanSaveOperation): unknown | Promise<unknown>;
  availabilityDeleteSpan(request: { checkedRowRef: string }): unknown | Promise<unknown>;
  availabilityResolveSpan(request: { checkedRowRef: string; end: string }): unknown | Promise<unknown>;
}

type WasmInitializer = (module: WasmSession, port: ReturnType<BrowserCredentialStore["wasmPort"]>) => void;

type CanonicalSessionSnapshotV1 = SessionSnapshotV1 & {
  selectionEpoch?: number | null;
  dashboardGeneration: number;
  dashboardSelectionEpoch: number | null;
};

function canonicalSnapshot(value: SessionSnapshotV1): SessionSnapshotV1 {
  const snapshot = value as CanonicalSessionSnapshotV1;
  if (!Number.isSafeInteger(snapshot.dashboardGeneration)
    || snapshot.dashboardGeneration < 0) {
    throw new AdapterError(
      "SESSION_CLOSED",
      "subscribe",
      "The Dashboard session revision is invalid.",
    );
  }
  if (snapshot.dashboard != null
    && (snapshot.dashboardGeneration !== snapshot.generation
      || (snapshot.dashboardSelectionEpoch ?? null) !== (snapshot.selectionEpoch ?? null))) {
    return {
      ...snapshot,
      dashboard: null,
      dashboardGeneration: snapshot.generation,
      dashboardSelectionEpoch: snapshot.selectionEpoch ?? null,
    };
  }
  return snapshot;
}

function createComposition(initializer: WasmInitializer, initialRedirect: OAuthRedirect) {
  const sessionStorage = new WebStorage(window.sessionStorage);
  const browserCredentials = new BrowserCredentialStore(
    sessionStorage,
    new WebStorage(window.localStorage),
  );
  const browserOAuth = new BrowserOAuthRedirect(sessionStorage);
  const browserDisplay = new BrowserDisplay(new WebStorage(window.localStorage));
  let modulePromise: Promise<WasmSession> | undefined;
  async function loadSession(): Promise<WasmSession> {
    modulePromise ??= (async () => {
      const base = import.meta.env.BASE_URL;
      const module = await import(/* @vite-ignore */ `${base}wasm/runningcoach_wasm_core.js`) as WasmSession;
      await module.default();
      initializer(module, browserCredentials.wasmPort());
      if (initialRedirect.type === "authorized") {
        await runHolderBootstrap(module, () => module.restore());
        const snapshot = await module.session_snapshot();
        if (snapshot.availability !== "connected") {
          await runHolderBootstrap(module, () =>
            module.finish_oauth(initialRedirect.code, initialRedirect.verifier),
          );
        }
      } else {
        await runHolderBootstrap(module, () => module.restore());
        if (initialRedirect.type === "refused") {
          module.refuse_oauth(initialRedirect.message);
        }
      }
      return module;
    })();
    return modulePromise;
  }

  const bridge: SessionBridge = {
    async subscribe(listener) {
      const module = await loadSession();
      const dispose = await module.session_subscribe(snapshot => listener(canonicalSnapshot(snapshot)));
      if (typeof dispose !== "function") throw new Error("The Wasm subscription did not return disposal.");
      return dispose;
    },
    async snapshot() {
      const module = await loadSession();
      return canonicalSnapshot(await module.session_snapshot());
    },
    async recover(request) {
      const module = await loadSession();
      return module.session_recover(request);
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
      signal?.throwIfAborted();
      const module = await loadSession();
      signal?.throwIfAborted();
      await module.set_remember_credentials(remember);
      if (method === "OAuth") {
        try {
          await browserOAuth.start(undefined, signal);
        } catch (error) {
          throw new AdapterError(
            "REJECTED",
            "signIn",
            error instanceof Error ? error.message : "Could not start OAuth sign-in.",
          );
        }
        return;
      }
      try {
        browserOAuth.cancel();
      } catch {
        throw new AdapterError(
          "REJECTED",
          "signIn",
          "Could not replace the pending sign-in attempt. Allow site data and try again.",
        );
      }
      if (!ownerId.trim() || !key.trim()) {
        throw new AdapterError("REJECTED", "signIn", "Enter your API key and athlete id.");
      }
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
    async setRememberCredentials(remember: boolean) {
      const module = await loadSession();
      await module.set_remember_credentials(remember);
    },
    async logOut(clear: boolean) {
      const module = await loadSession();
      await module.logout(clear);
      if (clear) {
        await module.set_remember_credentials(false);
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
    async prepareEdit(request) {
      const module = await loadSession();
      return module.calendarPrepareEdit(request);
    },
    async chooseMethod(request) {
      const module = await loadSession();
      return module.calendarChooseMethod(request);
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

  const dashboardBridge = {
    async refresh() {
      const module = await loadSession();
      await module.dashboardRefresh();
    },
  };

  return {
    bridge,
    authBridge,
    calendarBridge,
    settingsBridge,
    dashboardBridge,
    ready: async () => { await loadSession(); },
  };
}

async function runHolderBootstrap(module: WasmSession, action: () => Promise<void>): Promise<void> {
  try {
    await action();
  } catch (error) {
    const snapshot = await module.session_snapshot();
    if (!snapshot.auth?.error && !snapshot.auth?.keyError) throw error;
  }
}

/** Browser-only composition. Generated Wasm stays behind this adapter boundary. */
export class WasmServices extends AdapterServices {
  private readonly readyPromise: () => Promise<void>;

  constructor(
    initializer: WasmInitializer = (module, port) => module.browser_configure(port),
    initialRedirect: OAuthRedirect = { type: "none" },
  ) {
    const { bridge, authBridge, calendarBridge, settingsBridge, dashboardBridge, ready }
      = createComposition(initializer, initialRedirect);
    super(bridge, [], {
      dashboard: dashboardBridge,
      calendar: calendarBridge,
      auth: authBridge,
      settings: settingsBridge,
    });
    this.readyPromise = ready;
  }

  ready(): Promise<void> {
    return this.readyPromise();
  }
}
