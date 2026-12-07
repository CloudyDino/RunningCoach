// Clickjacking: Pages cannot send frame-ancestors, so the app refuses to start inside a frame (SEC-2).
import { expect, test } from "@playwright/test";
import { PREVIEW_URL, PRODUCTION_URL, waitForCompose, watch } from "./support.mjs";

// Another origin (the preview server's port) whose page Playwright supplies itself. Chromium's Local Network Access
// checks block a routed page from framing a loopback address, which only matters for this local setup.
const FRAMER = new URL("/framer.html", PREVIEW_URL).href;

test.use({
    launchOptions: [
        async ({ browserName }, use) =>
            use(browserName === "chromium" ? { args: ["--disable-features=LocalNetworkAccessChecks"] } : {}),
        { scope: "worker" },
    ],
});

test("refuses to start inside a cross-origin frame and offers its own tab", async ({ page }) => {
    await page.route(FRAMER, (route) =>
        route.fulfill({ contentType: "text/html", body: `<!doctype html><iframe src="${PRODUCTION_URL}" width="800" height="600"></iframe>` }),
    );
    const log = await watch(page);

    await page.goto(FRAMER);
    const frame = page.frameLocator("iframe");
    const link = frame.getByRole("link", { name: "Open RunningCoach in its own tab" });
    await expect(link).toBeVisible({ timeout: 30_000 });
    await expect(link).toHaveAttribute("target", "_top");
    await expect(link).toHaveAttribute("href", PRODUCTION_URL);
    await expect(frame.locator("canvas")).toHaveCount(0);
    expect(log.violations, "CSP violations").toEqual([]);
    expect(log.errors, "page and console errors").toEqual([]);

    await link.click();
    await expect(page).toHaveURL(PRODUCTION_URL);
    await waitForCompose(page);
});
