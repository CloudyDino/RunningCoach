import { mount } from "svelte";
import { App, webChrome } from "@runningcoach/ui";
import { WasmServices, type WasmSession } from "./services";
import { startupRefusal } from "./startup";
import { BrowserOAuthRedirect } from "./browserOAuthRedirect";
import { WebStorage } from "./browserStorage";

declare global {
  interface Window {
    __runningCoachWasmTest: {
      seedPendingPlan(ownerId: string): Promise<void>;
    };
  }
}

type BrowserWasmSession = WasmSession & {
  BrowserOwnerStore: new (ownerId: string) => {
    commission(evidence: string): Promise<unknown>;
  };
};

async function loadWasm(): Promise<BrowserWasmSession> {
  const base = import.meta.env.BASE_URL;
  const module = await import(/* @vite-ignore */ `${base}wasm/runningcoach_wasm_core.js`) as BrowserWasmSession;
  await module.default();
  return module;
}

window.__runningCoachWasmTest = {
  async seedPendingPlan(ownerId) {
    const module = await loadWasm();
    const store = new module.BrowserOwnerStore(ownerId);
    await store.commission("startNewSafetyHistory");
    const intent = JSON.stringify({
      schemaVersion: 1,
      id: "playwright-pending-plan",
      operation: "plan",
      details: { schemaVersion: 1, folderId: 3001 },
      resources: [{ Plan: { owner: ownerId, folder: 3001 } }],
    });
    await new Promise<void>((resolve, reject) => {
      const request = indexedDB.open(`rc.owner.${ownerId}`, 1);
      request.onerror = () => reject(new Error("open pending-intent database failed"));
      request.onsuccess = () => {
        const database = request.result;
        const transaction = database.transaction("intents", "readwrite");
        transaction.objectStore("intents").put(intent, "playwright-pending-plan");
        transaction.oncomplete = () => { database.close(); resolve(); };
        transaction.onerror = () => { database.close(); reject(new Error("write pending intent failed")); };
      };
    });
  },
};

const refusal = startupRefusal();
if (refusal) {
  const message = document.createElement("p");
  message.textContent = refusal.message;
  document.body.replaceChildren(message);
} else {
  void start();
}

async function start() {
  try {
    const redirect = new BrowserOAuthRedirect(
      new WebStorage(window.sessionStorage),
    ).consume();
    const services = new WasmServices((module, port) => {
      if (!module.browser_configure_test) throw new Error("The wasm-test initializer is unavailable.");
      module.browser_configure_test(port);
    }, redirect);
    await services.ready();
    mount(App, {
      target: document.body,
      props: { chrome: webChrome, services },
    });
  } catch {
    const message = document.createElement("p");
    message.setAttribute("role", "alert");
    message.textContent = "Could not load RunningCoach. Check your connection and reload.";
    document.body.replaceChildren(message);
  }
}
