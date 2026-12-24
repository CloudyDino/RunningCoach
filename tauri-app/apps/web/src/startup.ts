/**
 * Why the page must not start, checked before it loads credentials or draws anything (Kotlin StartupGuards.kt).
 */
export function startupRefusal(): { message: string; ownTabLink: boolean } | undefined {
  let framed: boolean;
  try { framed = window.top !== window.self; } catch { framed = true; }
  if (framed) return { message: "RunningCoach does not run inside another page. ", ownTabLink: true };
  if (navigator.serviceWorker?.controller) return {
    message: "RunningCoach did not start: a service worker it does not install controls this page. "
      + "Clear this site's data in your browser settings, then reload.",
    ownTabLink: false,
  };
}
