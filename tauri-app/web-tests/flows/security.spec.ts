// The web build's startup guards and page policy, ported from the Kotlin web-tests (framing, service worker, CSP).
import { DESKTOP_URL, WEB_URL } from "../playwright.config";
import { expect, test } from "./guard";

// Another origin (the desktop preview's port) whose page Playwright supplies itself. Chromium's Local Network Access
// checks block a routed page from framing a loopback address, which only matters for this local setup.
const FRAMER = new URL("/framer.html", DESKTOP_URL).href;
const WORKER = `${WEB_URL}foreign-worker.js`;

test.use({
  launchOptions: [
    async ({ browserName }, use) => use(browserName === "chromium" ? { args: ["--disable-features=LocalNetworkAccessChecks"] } : {}),
    { scope: "worker" },
  ],
});

test("sends no referrer and keeps the Kotlin page policy", async ({ page }) => {
  await page.goto("./");
  await expect(page.locator('meta[name="referrer"]')).toHaveAttribute("content", "no-referrer");
  await expect(page.locator('meta[http-equiv="Content-Security-Policy"]')).toHaveAttribute("content",
    "default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; connect-src 'self' https://intervals.icu; style-src 'self'; "
    + "font-src 'self'; img-src 'self'; manifest-src 'self'; base-uri 'none'; form-action 'none'; object-src 'none'");
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  const inlined = await page.evaluate(() => [...document.styleSheets].flatMap(sheet => [...sheet.cssRules])
    .map(rule => rule.cssText).filter(text => text.includes("url(data:")));
  expect(inlined, "assets inlined as data: URLs").toEqual([]);
});

test("refuses to start inside a cross-origin frame and offers its own tab", async ({ page }) => {
  await page.route(FRAMER, route => route.fulfill({
    contentType: "text/html", body: `<!doctype html><meta name="viewport" content="width=device-width"><iframe src="${WEB_URL}" style="width:100%;height:600px;border:0"></iframe>`,
  }));
  await page.goto(FRAMER);
  const frame = page.frameLocator("iframe");
  const link = frame.getByRole("link", { name: "Open RunningCoach in its own tab" });
  await expect(link).toBeVisible();
  await expect(frame.getByText("RunningCoach does not run inside another page.")).toBeVisible();
  await expect(link).toHaveAttribute("target", "_top");
  await expect(link).toHaveAttribute("href", WEB_URL);
  await expect(frame.getByRole("navigation")).toHaveCount(0);
  await link.click();
  await expect(page).toHaveURL(WEB_URL);
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
});

test("refuses to start when a foreign service worker controls the page", async ({ page, context, browserName }) => {
  test.skip(browserName === "firefox", "Playwright cannot supply a service worker's script in Firefox");
  await context.route(WORKER, route => route.fulfill({
    contentType: "text/javascript", body: "self.addEventListener('activate', (e) => e.waitUntil(clients.claim()));",
  }));
  await page.goto("./");
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  await page.evaluate(async url => { await navigator.serviceWorker.register(url); await navigator.serviceWorker.ready; }, WORKER);
  await page.reload();
  expect(await page.evaluate(() => !!navigator.serviceWorker.controller), "a service worker controls the reloaded page").toBe(true);
  await expect(page.getByText("a service worker it does not install controls this page")).toBeVisible();
  await expect(page.getByRole("navigation")).toHaveCount(0);
});
