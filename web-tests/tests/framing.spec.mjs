// Clickjacking: Pages cannot send frame-ancestors, so the app refuses to start inside a frame (SEC-2).
import { expect, test } from "@playwright/test";
import { PREVIEW_URL, PRODUCTION_URL, watch } from "./support.mjs";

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
    const started = [];
    page.on("console", (m) => m.text() === "RunningCoach web is under development." && started.push(m.text()));

    await page.goto(FRAMER);
    const frame = page.frameLocator("iframe");
    const link = frame.getByRole("link", { name: "Open RunningCoach in its own tab" });
    await expect(link).toBeVisible({ timeout: 30_000 });
    await expect(link).toHaveAttribute("target", "_top");
    await expect(link).toHaveAttribute("href", PRODUCTION_URL);
    await expect(frame.getByText("RunningCoach web is under development.")).toHaveCount(0);
    expect(started, "main() went past the frame check").toEqual([]);
    expect(log.violations, "CSP violations").toEqual([]);
    expect(log.errors, "page and console errors").toEqual([]);

    const running = page.waitForEvent("console", (m) => m.text() === "RunningCoach web is under development.");
    await link.click();
    await expect(page).toHaveURL(PRODUCTION_URL);
    await running;
});
