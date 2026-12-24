import { mount } from "svelte";
import { App, desktopChrome, StubServices, scenarioFromUrl } from "@runningcoach/ui";

mount(App, {
  target: document.body,
  props: { chrome: desktopChrome, services: new StubServices(scenarioFromUrl(location.search)) },
});
