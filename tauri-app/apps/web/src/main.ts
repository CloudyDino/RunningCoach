import { mount } from "svelte";
import App from "./App.svelte";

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
});

export default app;
