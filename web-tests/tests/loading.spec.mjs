import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose, watch } from "./support.mjs";

test("shows a loading indicator until the Compose viewport mounts", async ({ page }) => {
    let release;
    const gate = new Promise((resolve) => { release = resolve; });
    await page.route("**/RunningCoach.js", async (route) => {
        await gate;
        await route.continue();
    });
    const log = await watch(page);
    await page.goto(PRODUCTION_URL, { waitUntil: "domcontentloaded" });
    await expect(page.getByRole("status")).toHaveText("Loading RunningCoach…");
    await expect(page.locator(".startup-spinner")).toBeVisible();
    release();
    await waitForCompose(page);
    await expect(page.getByRole("status")).toHaveCount(0);
    expect(log.violations).toEqual([]);
    expect(log.errors).toEqual([]);
});

test("explains unsupported Wasm GC without loading the app", async ({ page }) => {
    await page.addInitScript(() => { WebAssembly.validate = () => false; });
    const scripts = [];
    page.on("request", (request) => scripts.push(request.url()));
    await page.goto(PRODUCTION_URL);
    await expect(page.getByRole("status")).toHaveText(
        "This browser does not support WebAssembly GC. Update your browser to use RunningCoach.",
    );
    await expect(page.locator("canvas")).toHaveCount(0);
    expect(scripts.some((url) => url.endsWith("/RunningCoach.js"))).toBe(false);
});
