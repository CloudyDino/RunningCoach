import { mount } from "svelte";
import { App, createFixtureServices, desktopChrome, scenarioFromUrl } from "@runningcoach/ui";

mount(App, {
  target: document.body,
  props: { chrome: desktopChrome, services: createFixtureServices(scenarioFromUrl(location.search)) },
});
