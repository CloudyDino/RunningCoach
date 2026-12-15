// Opt-in browser checks for the Wasm build; not part of `./gradlew build`. See docs/web-app/RELEASE_CHECKS.md.
import { defineConfig, devices } from "@playwright/test";

const dist = "../build/dist/wasmJs";
const production = `${dist}/productionExecutable`;

const PHONE_SPECS = /phone.*\.spec\.mjs$/;

/** A phone of [width] by [height] CSS px, emulated with touch in the browser's mobile mode. */
const phone = (width, height) => ({ viewport: { width, height }, isMobile: true, hasTouch: true, deviceScaleFactor: 2 });

// Headless Firefox does not create the WebGL2 context Skiko needs on Linux, so there it runs headed under Xvfb (see
// docs/web-app/RELEASE_CHECKS.md); elsewhere it stays headless.
const firefox = {
    ...devices["Desktop Firefox"],
    launchOptions: { headless: process.platform !== "linux" },
};

// RUNNINGCOACH_PRODUCTION_PORT and RUNNINGCOACH_PREVIEW_PORT move each server; WEB_TESTS_PORT moves both (the preview's
// is the next port), e.g. when another checkout already uses these.
const base = process.env.WEB_TESTS_PORT ? Number(process.env.WEB_TESTS_PORT) : undefined;
export const PRODUCTION_PORT = Number(process.env.RUNNINGCOACH_PRODUCTION_PORT ?? base ?? 4173);
export const PREVIEW_PORT = Number(process.env.RUNNINGCOACH_PREVIEW_PORT ?? (base ? base + 1 : 4174));

export default defineConfig({
    testDir: "tests",
    timeout: 60_000,
    fullyParallel: true,
    forbidOnly: !!process.env.CI,
    retries: process.env.CI ? 1 : 0,
    reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
    use: { trace: "retain-on-failure" },
    // Desktop projects run every spec but the phone ones; phone projects run only `phone*.spec.mjs`, by touch.
    projects: [
        { name: "chromium", testIgnore: PHONE_SPECS, use: { ...devices["Desktop Chrome"] } },
        { name: "firefox", testIgnore: PHONE_SPECS, use: { ...firefox } },
        { name: "webkit", testIgnore: PHONE_SPECS, use: { ...devices["Desktop Safari"] } },
        { name: "phone-sm", testMatch: PHONE_SPECS, use: { ...devices["Desktop Chrome"], ...phone(320, 568) } },
        { name: "phone", testMatch: PHONE_SPECS, use: { ...devices["Desktop Chrome"], ...phone(390, 844) } },
        { name: "phone-webkit", testMatch: PHONE_SPECS, use: { ...devices["iPhone 13"], viewport: { width: 390, height: 844 } } },
        // Firefox has no mobile emulation (isMobile), so this is a touch-enabled Firefox at a phone's size.
        {
            name: "phone-firefox",
            testMatch: PHONE_SPECS,
            use: { ...firefox, viewport: { width: 390, height: 844 }, hasTouch: true },
        },
        { name: "phone-land", testMatch: PHONE_SPECS, use: { ...devices["Desktop Chrome"], ...phone(844, 390) } },
    ],
    // Both builds are served only under /RunningCoach/, as on GitHub Pages. The preview has no CSP of its own, so it
    // gets the production page's policy as a header, plus hashes for its own inline import map and style.
    webServer: [
        {
            command: `node serve.mjs ${production} ${PRODUCTION_PORT}`,
            url: `http://127.0.0.1:${PRODUCTION_PORT}/RunningCoach/`,
            reuseExistingServer: !process.env.CI,
        },
        {
            command: `node serve.mjs ${dist}/preview ${PREVIEW_PORT} --csp-from ${production}/index.html --hash-inline`,
            url: `http://127.0.0.1:${PREVIEW_PORT}/RunningCoach/preview.html`,
            reuseExistingServer: !process.env.CI,
        },
    ],
});
