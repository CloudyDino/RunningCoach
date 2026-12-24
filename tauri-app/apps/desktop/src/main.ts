import { mount } from "svelte";
import { App, desktopChrome } from "@runningcoach/ui";
import { TauriServices } from "./services";

const app = mount(App, {
  target: document.body,
  props: { chrome: desktopChrome, services: new TauriServices() },
});

export default app;