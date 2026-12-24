import "@fontsource-variable/roboto";
import "@fontsource-variable/jetbrains-mono";
import "./theme.css";

export { default as App } from "./App.svelte";
export { desktopChrome, webChrome } from "./platform";
export { StubServices, scenarioFromUrl } from "./services/stub";
export { createFixtureServices } from "./services/fixtureCalendar";
export { AdapterServices, AdapterError, UnavailableError, scrubError } from "./services/adapter";
export type { CalendarBridge, PlanReadBridge, ScreenBridges } from "./services/adapter";
export type { RefreshContribution, SessionBridge, SessionSnapshotV1, Unsubscribe } from "./services/adapter";
export { ownership, ownerMembers } from "./services/ownership";
export type { Services, RecoverRequest, AppState, AppEvent } from "./services/types";
