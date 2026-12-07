package com.runningcoach.web

/**
 * Why the page must not start, checked before it loads credentials or draws anything, or null when it may.
 *
 * - Framed: GitHub Pages cannot send `frame-ancestors` or `X-Frame-Options`, so refusing to run in a frame is the
 *   defence against clickjacking. A frame whose top window cannot even be compared counts as framed.
 * - Service worker: RunningCoach registers none, so a controlling worker is stale or comes from elsewhere on the shared
 *   Pages origin. This only catches a worker that is not trying to evade it: a hostile worker serves this page and its
 *   scripts itself, so it can remove the check. Keeping the origin free of other scripts is the real protection.
 */
internal fun startupRefusal(): StartupRefusal? =
    when {
        isFramed() -> StartupRefusal.FRAMED
        isControlledByServiceWorker() -> StartupRefusal.SERVICE_WORKER
        else -> null
    }

internal enum class StartupRefusal(
    val message: String,
    val ownTabLink: Boolean,
) {
    FRAMED("RunningCoach does not run inside another page. ", ownTabLink = true),
    SERVICE_WORKER(
        "RunningCoach did not start: a service worker it does not install controls this page. " +
            "Clear this site's data in your browser settings, then reload.",
        ownTabLink = false,
    ),
}

private fun isFramed(): Boolean = js("{ try { return window.top !== window.self; } catch (e) { return true; } }")

private fun isControlledByServiceWorker(): Boolean = js("!!(navigator.serviceWorker && navigator.serviceWorker.controller)")

/** Replaces the page with [refusal]'s message and, for a frame, a link that opens the app in its own tab. */
internal fun showRefusal(refusal: StartupRefusal) = showMessage(refusal.message, refusal.ownTabLink)

private fun showMessage(
    text: String,
    ownTabLink: Boolean,
): Unit =
    js(
        """{
        const message = document.createElement("p");
        message.textContent = text;
        if (ownTabLink) {
            const link = document.createElement("a");
            link.href = window.location.href;
            link.target = "_top";
            link.rel = "noopener noreferrer";
            link.textContent = "Open RunningCoach in its own tab";
            message.append(link);
        }
        document.body.replaceChildren(message);
    }""",
    )
