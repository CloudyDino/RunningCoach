import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test("unit default follows the owner, not the selected coached athlete", async ({ page }) => {
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            coachedIds: ["i900002"],
            names: { i900001: "Synthetic Coach", i900002: "Synthetic Runner" },
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.route("https://intervals.icu/**", async (route) => {
        const path = new URL(route.request().url()).pathname;
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (route.request().method() === "OPTIONS") {
            return route.fulfill({ status: 204, headers });
        }
        let body;
        if (path === "/api/v1/athlete/i900001") {
            body = { id: "i900001", name: "Synthetic Coach", measurement_preference: "meters" };
        } else if (path === "/api/v1/athlete/i900002") {
            body = { id: "i900002", name: "Synthetic Runner", measurement_preference: "miles" };
        } else if (path.endsWith("/training-plan")) {
            body = { timezone: "UTC" };
        } else {
            body = [];
        }
        await route.fulfill({ status: 200, headers, json: body });
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.getByRole("button", { name: /Synthetic Coach/ }).click({ force: true });
    await page.getByRole("button", { name: /Synthetic Runner/ }).click({ force: true });
    await expect(page.getByRole("button", { name: "Manage athletes…" })).not.toBeVisible();
    await expect(page.getByText("Synthetic Runner").first()).toBeVisible();
    await page.getByRole("tab", { name: "Settings" }).click({ force: true });
    await expect(page.getByRole("tab", { name: "Kilometres", selected: true })).toBeVisible();
    await page.mouse.move(900, 600);
    await page.mouse.wheel(0, 600);
    await page.waitForTimeout(500);
    await page.getByRole("tab", { name: "Miles" }).click({ force: true });
    await expect(page.getByRole("tab", { name: "Miles", selected: true })).toBeVisible();
    await page.getByRole("button", { name: /Synthetic Runner/ }).click({ force: true });
    await page.getByRole("button", { name: /Synthetic Coach/ }).click({ force: true });
    await expect(page.getByRole("button", { name: "Manage athletes…" })).not.toBeVisible();
    await expect(page.getByRole("tab", { name: "Miles", selected: true })).toBeVisible();
});
