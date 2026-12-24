import { mount } from "svelte";
import { App, webChrome } from "@runningcoach/ui";
import { WasmServices } from "./services";
import { startupRefusal } from "./startup";
import { BrowserOAuthRedirect } from "./browserOAuthRedirect";
import { WebStorage } from "./browserStorage";

const refusal = startupRefusal();
if (refusal) {
  const message = document.createElement("p");
  message.textContent = refusal.message;
  if (refusal.ownTabLink) {
    const link = document.createElement("a");
    link.href = window.location.href;
    link.target = "_top";
    link.rel = "noopener noreferrer";
    link.textContent = "Open RunningCoach in its own tab";
    message.append(link);
  }
  document.body.replaceChildren(message);
} else {
  void start();
}

async function start() {
  try {
    const redirect = new BrowserOAuthRedirect(
      new WebStorage(window.sessionStorage),
    ).consume();
    if (redirect.type === "authorized") {
      const status = document.createElement("p");
      status.textContent = "Completing sign-in…";
      status.setAttribute("role", "status");
      document.body.replaceChildren(status);
    }
    const services = new WasmServices(undefined, redirect);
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
