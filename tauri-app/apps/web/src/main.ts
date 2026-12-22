import { mount } from "svelte";
import { App, webChrome, StubServices, scenarioFromUrl } from "@runningcoach/ui";

/**
 * Why the page must not start, checked before it loads credentials or draws anything (Kotlin StartupGuards.kt).
 * - Framed: GitHub Pages cannot send `frame-ancestors`, so refusing to run in a frame is the clickjacking defence. A
 *   frame whose top window cannot even be compared counts as framed.
 * - Service worker: RunningCoach registers none, so a controlling worker is stale or from elsewhere on the shared origin.
 */
function startupRefusal(): { message: string; ownTabLink: boolean } | undefined {
  let framed: boolean;
  try { framed = window.top !== window.self; } catch { framed = true; }
  if (framed) return { message: "RunningCoach does not run inside another page. ", ownTabLink: true };
  if (navigator.serviceWorker?.controller) return {
    message: "RunningCoach did not start: a service worker it does not install controls this page. "
      + "Clear this site's data in your browser settings, then reload.",
    ownTabLink: false,
  };
}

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
    props: { chrome: webChrome, services: new StubServices(scenarioFromUrl(location.search)) },
  });
}
