import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import {
  AdapterError,
  AdapterServices,
  type CalendarBridge,
  type CeilingEdit,
  type DisplayPreferencePatch,
  type RecoverRequest,
  type RecoveryReceipt,
  type SessionBridge,
  type SettingsSnapshot,
  type SessionSnapshotV1,
} from "@runningcoach/ui";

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

const bridge: SessionBridge = {
  async subscribe(listener) {
    const unlisten = await listen<SessionSnapshotV1>(
      "runningcoach:session-state",
      event => listener(canonicalSnapshot(event.payload)),
    );
    return () => { void unlisten(); };
  },
  async snapshot() {
    return canonicalSnapshot(await invoke<SessionSnapshotV1>("session_snapshot"));
  },
  recover(request) {
    return invoke<RecoveryReceipt>("recover", { ...request } satisfies RecoverRequest);
  },
};

const calendarBridge: CalendarBridge = {
  refresh() {
    return invoke("calendar_refresh").then(() => undefined);
  },
  showMonth(request) {
    return invoke("calendar_show_month", request).then(() => undefined);
  },
  selectFolder(request) {
    return invoke("calendar_select_folder", request).then(() => undefined);
  },
  selectEntry(request) {
    return invoke("calendar_select_entry", request).then(() => undefined);
  },
  prepareEdit(request) {
    return invoke("calendar_prepare_edit", request);
  },
  chooseMethod(request) {
    return invoke("calendar_choose_method", request);
  },
};

const settingsBridge = {
  refresh() {
    return invoke<SettingsSnapshot>("settings_snapshot");
  },
  setPreferences(patch: DisplayPreferencePatch) {
    return invoke<SettingsSnapshot>("settings_set_preferences", { patch });
  },
  setCeiling(edit: CeilingEdit) {
    return invoke<SettingsSnapshot>("settings_set_ceiling", { edit });
  },
} satisfies NonNullable<NonNullable<ConstructorParameters<typeof AdapterServices>[2]>["settings"]>;
const dashboardBridge = {
  refresh() {
    return invoke("dashboard_refresh").then(() => undefined);
  },
};

/** Desktop-only composition of the typed F4 bridge with the unavailable later-slice routes. */
export class TauriServices extends AdapterServices {
  constructor() {
    super(bridge, [], {
      dashboard: dashboardBridge,
      calendar: calendarBridge,
      auth: authBridge,
      settings: settingsBridge,
    });
  }
}

const authBridge = {
  async signIn(method, _remember, ownerId, key, signal) {
    if (method === "API key") {
      await cancellableInvoke("signIn", "auth_connect_key", { ownerId, key }, signal);
      return;
    }
    const attemptId = crypto.randomUUID();
    await cancellableOAuthInvoke(attemptId, signal);
  },
  logOut(clear) {
    return invoke("auth_logout", { clearLocalData: clear });
  },
  replaceKey(key) {
    return invoke("auth_replace_key", { key });
  },
  setRememberCredentials() {
    throw new Error("Remembering credentials is only available in the browser.");
  },
} satisfies NonNullable<NonNullable<ConstructorParameters<typeof AdapterServices>[2]>["auth"]>;

async function cancellableOAuthInvoke(attemptId: string, signal?: AbortSignal): Promise<void> {
  if (signal?.aborted) throw cancelled("signIn");
  const request = invoke("auth_oauth_start", { attemptId }).then(() => undefined);
  if (!signal) return request;
  return new Promise((resolve, reject) => {
    const cancel = () => {
      signal.removeEventListener("abort", cancel);
      void invoke("auth_oauth_cancel", { attemptId }).catch(() => undefined);
      reject(cancelled("signIn"));
    };
    signal.addEventListener("abort", cancel, { once: true });
    request.then(
      () => {
        signal.removeEventListener("abort", cancel);
        resolve();
      },
      error => {
        signal.removeEventListener("abort", cancel);
        reject(error);
      },
    );
  });
}

async function cancellableInvoke(
  member: "signIn",
  command: string,
  args: Record<string, unknown>,
  signal?: AbortSignal,
): Promise<void> {
  if (signal?.aborted) throw cancelled(member);
  const request = invoke(command, args).then(() => undefined);
  if (!signal) return request;
  return new Promise((resolve, reject) => {
    const cancel = () => {
      signal.removeEventListener("abort", cancel);
      reject(cancelled(member));
    };
    signal.addEventListener("abort", cancel, { once: true });
    request.then(
      () => {
        signal.removeEventListener("abort", cancel);
        resolve();
      },
      error => {
        signal.removeEventListener("abort", cancel);
        reject(error);
      },
    );
  });
}

function cancelled(member: "signIn"): AdapterError {
  return new AdapterError("CANCELLED", member, "The request was cancelled.");
}
