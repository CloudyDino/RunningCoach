import { mount } from "svelte";
import { App, desktopChrome, StubServices, scenarioFromUrl } from "@runningcoach/ui";

const app = mount(App, {
  target: document.body,
  props: { chrome: desktopChrome, services: new StubServices(scenarioFromUrl(location.search)) },
});

export default app;