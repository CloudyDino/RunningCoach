import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

for (const [status, message] of [
    [401, "Your sign-in expired or was revoked. Disconnect in Settings, then sign in again."],
    [403, "intervals.icu refused this request (HTTP 403). Check your sign-in permissions in intervals.icu Settings → Apps."],
    [429, "intervals.icu is busy (HTTP 429). Wait a moment, then refresh."],
    [503, "intervals.icu had a problem answering (HTTP 503). Refresh to try again."],
]) {
    test(`restored OAuth sign-in reports HTTP ${status}`, async ({ page }) => {
        await page.addInitScript(() => {
            localStorage.setItem("runningcoach.signin.remember", "true");
            localStorage.setItem("runningcoach.signin.record", JSON.stringify({
                ownerId: "i900001",
                oauth: true,
                secret: { account: "intervals-oauth-token", value: "synthetic-token", ownerId: "i900001" },
            }));
        });
        await page.route("https://intervals.icu/**", (route) => route.fulfill({
            status,
            headers: { "access-control-allow-origin": "*", "access-control-allow-headers": "*" },
            body: "",
        }));
        await page.goto(PRODUCTION_URL);
        await waitForCompose(page);
        await expect(page.getByText(message)).toBeVisible({ timeout: 45_000 });
    });
}

test("restored API key 401 gives browser-specific guidance", async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.route("https://intervals.icu/**", (route) => route.fulfill({
        status: 401,
        headers: { "access-control-allow-origin": "*", "access-control-allow-headers": "*" },
        body: "",
    }));
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await expect(page.getByText(
        "intervals.icu refused the API key (HTTP 401). Disconnect in Settings and connect again with a current key.",
    )).toBeVisible();
});
