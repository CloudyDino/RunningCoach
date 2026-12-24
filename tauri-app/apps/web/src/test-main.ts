import { mount } from "svelte";
import { App, createFixtureServices, webChrome, scenarioFromUrl } from "@runningcoach/ui";
import { startupRefusal } from "./startup";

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
  mount(App, {
    target: document.body,
    props: { chrome: webChrome, services: createFixtureServices(scenarioFromUrl(location.search)) },
  });
}
