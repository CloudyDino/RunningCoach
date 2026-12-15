import { expect } from "@playwright/test";
import { PREVIEW_PORT, PRODUCTION_PORT } from "../playwright.config.mjs";

export const PRODUCTION_URL = `http://127.0.0.1:${PRODUCTION_PORT}/RunningCoach/`;
export const PREVIEW_URL = `http://127.0.0.1:${PREVIEW_PORT}/RunningCoach/preview.html`;

// Browser noise that says nothing about the app: GPU driver hints, Firefox's notice about the Kotlin/Wasm toolchain,
// and engines that ignore the unsupported interactive-widget viewport key.
const IGNORED_CONSOLE = [
    /GL Driver Message/,
    /WebGL warning/,
    /exception handling 'try' instruction is deprecated/,
    /Viewport argument key "interactive-widget" not recognized and ignored\./,
];

/**
 * Records everything a page does that a release check cares about: every request and its status, console errors,
 * uncaught errors and Content-Security-Policy violations. Call before navigating.
 */
export async function watch(page) {
    const log = { requests: [], failures: [], errors: [], violations: [] };
    await page.exposeFunction("__reportViolation", (v) => log.violations.push(v));
    await page.addInitScript(() => {
        document.addEventListener("securitypolicyviolation", (e) =>
            window.__reportViolation(`${e.effectiveDirective} blocked ${e.blockedURI || "inline"} (${e.sourceFile}:${e.lineNumber})`),
        );
    });
    page.on("request", (r) => log.requests.push(r.url()));
    page.on("requestfailed", (r) => log.failures.push(`${r.url()}: ${r.failure()?.errorText}`));
    page.on("response", (r) => r.status() >= 400 && log.failures.push(`${r.url()}: HTTP ${r.status()}`));
    page.on("pageerror", (e) => log.errors.push(e.message));
    page.on("console", (m) => {
        if (m.type() === "error" && !IGNORED_CONSOLE.some((p) => p.test(m.text()))) log.errors.push(m.text());
    });
    return log;
}

/**
 * Asserts the page stayed under [base] (the Pages subpath), every request succeeded, and nothing broke the CSP or threw.
 * Playwright's own ARIA snapshots inject a style the page's CSP refuses in WebKit, so call this before taking one.
 */
export function expectClean(log, base) {
    expect(log.requests.filter((url) => !url.startsWith(base) && !url.startsWith("data:")), "requests outside the subpath").toEqual([]);
    expect(log.failures, "failed requests").toEqual([]);
    expect(log.violations, "CSP violations").toEqual([]);
    expect(log.errors, "page and console errors").toEqual([]);
}

/** Waits until Compose has drawn into its canvas and published its accessibility tree. */
export async function waitForCompose(page) {
    // Wasm start-up can take over the default 5 s while every project runs in parallel.
    await expect(page.locator("canvas")).toBeVisible({ timeout: 30_000 });
    await expect(page.getByRole("button").first()).toBeAttached({ timeout: 30_000 });
}

/** The modifier the app's shortcuts use in this browser, decided the same way as the app's `isMac`. */
export async function commandModifier(page) {
    const mac = await page.evaluate(() =>
        ((navigator.userAgentData && navigator.userAgentData.platform) || navigator.platform || "").toLowerCase().startsWith("mac"),
    );
    return mac ? "Meta" : "Control";
}
