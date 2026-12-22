import { mount } from "svelte";
import { App, webChrome, StubServices, scenarioFromUrl } from "@runningcoach/ui";

if (window.top !== window.self) {
  document.body.textContent = "RunningCoach must be opened in its own window.";
  throw new Error("RunningCoach refused to start inside a frame.");
}

if (navigator.serviceWorker?.controller) {
  document.body.textContent =
    "A service worker is controlling this page. Remove it and reload RunningCoach.";
  throw new Error("RunningCoach refused to start under a service worker.");
}

const app = mount(App, {
  target: document.body,
  props: { chrome: webChrome, services: new StubServices(scenarioFromUrl(location.search)) },
});

export default app;
