import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import {
  AdapterError,
  AdapterServices,
  UnavailableError,
  type CalendarBridge,
  type CeilingEdit,
  type DisplayPreferencePatch,
  type RecoverRequest,
  type SessionBridge,
  type SettingsSnapshot,
  type SessionSnapshotV1,
} from "@runningcoach/ui";

const bridge: SessionBridge = {
  async subscribe(listener) {
    const unlisten = await listen<SessionSnapshotV1>("runningcoach:session-state", event => listener(event.payload));
    return () => { void unlisten(); };
  },
  snapshot() {
    return invoke<SessionSnapshotV1>("session_snapshot");
  },
  recover(request) {
    return invoke("recover", { ...request } satisfies RecoverRequest).then(() => undefined);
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

/** Desktop-only composition of the typed F4 bridge with the unavailable later-slice routes. */
export class TauriServices extends AdapterServices {
  constructor() {
    super(bridge, [], { calendar: calendarBridge, auth: authBridge, settings: settingsBridge });
  }
}

const authBridge = {
  async signIn(method, _remember, ownerId, key, signal) {
    if (method !== "API key") throw new UnavailableError("signIn");
    await cancellableInvoke("signIn", "auth_connect_key", { ownerId, key }, signal);
  },
  logOut(clear) {
    return invoke("auth_logout", { clearLocalData: clear });
  },
  replaceKey(key) {
    return invoke("auth_replace_key", { key });
  },
} satisfies NonNullable<NonNullable<ConstructorParameters<typeof AdapterServices>[2]>["auth"]>;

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
