import { invoke } from "@tauri-apps/api/core";
import { listen } from "@tauri-apps/api/event";
import {
  AdapterServices, type CalendarBridge, type RecoverRequest, type SessionBridge,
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

/** Desktop-only composition of the typed F4 bridge with the unavailable later-slice routes. */
export class TauriServices extends AdapterServices {
  constructor() {
    super(bridge, [], { calendar: calendarBridge });
  }
}
