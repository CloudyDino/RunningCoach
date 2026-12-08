// The Pages origin is shared with the account's other Pages sites, and RunningCoach registers no service worker, so
// a page controlled by one must refuse to start. Playwright supplies the worker script in place of another site's.
import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose, watch } from "./support.mjs";

const WORKER = `${PRODUCTION_URL}foreign-worker.js`;

test.skip(({ browserName }) => browserName === "firefox", "Playwright cannot supply a service worker's script in Firefox");

test("refuses to start when a foreign service worker controls the page", async ({ page, context }) => {
    await context.route(WORKER, (route) =>
        route.fulfill({ contentType: "text/javascript", body: "self.addEventListener('activate', (e) => e.waitUntil(clients.claim()));" }),
    );
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.evaluate(async (url) => {
        await navigator.serviceWorker.register(url);
        await navigator.serviceWorker.ready;
    }, WORKER);

    const log = await watch(page);
    const started = [];
    page.on("console", (m) => m.text() === "RunningCoach web is under development." && started.push(m.text()));
    await page.reload();
    expect(await page.evaluate(() => !!navigator.serviceWorker.controller), "a service worker controls the reloaded page").toBe(true);
    await expect(page.getByText("a service worker it does not install controls this page")).toBeVisible();
    expect(started, "main() went past the service-worker check").toEqual([]);
    expect(log.errors, "page and console errors").toEqual([]);
});
