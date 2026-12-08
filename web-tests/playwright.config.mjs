// Opt-in browser checks for the Wasm build; not part of `./gradlew build`. See docs/web-app/RELEASE_CHECKS.md.
import { defineConfig, devices } from "@playwright/test";

const dist = "../build/dist/wasmJs";
const production = `${dist}/productionExecutable`;

export const PRODUCTION_PORT = Number(process.env.RUNNINGCOACH_WEB_PRODUCTION_PORT ?? 4173);
export const PREVIEW_PORT = Number(process.env.RUNNINGCOACH_WEB_PREVIEW_PORT ?? 4174);

export default defineConfig({
    testDir: "tests",
    timeout: 60_000,
    fullyParallel: true,
    forbidOnly: !!process.env.CI,
    retries: process.env.CI ? 1 : 0,
    reporter: process.env.CI ? [["list"], ["html", { open: "never" }]] : "list",
    use: { trace: "retain-on-failure" },
    projects: [
        { name: "chromium", use: { ...devices["Desktop Chrome"] } },
        { name: "firefox", use: { ...devices["Desktop Firefox"] } },
        { name: "webkit", use: { ...devices["Desktop Safari"] } },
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
