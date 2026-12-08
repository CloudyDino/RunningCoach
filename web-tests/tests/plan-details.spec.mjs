import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC" });

const athlete = "i900003";
const folderId = 3003;
const today = "2026-12-07";

test("manual race-goal edit writes only verified plan details", async ({ page }) => {
    const folder = {
        id: folderId,
        athlete_id: athlete,
        name: "Synthetic plan",
        type: "PLAN",
        start_date_local: "2026-11-23T00:00:00",
        description: null,
    };
    const writes = [];
    await page.clock.setFixedTime(new Date(`${today}T18:00:00Z`));
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900003",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900003" },
        }));
    });
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${athlete}`, "");
        const method = request.method();
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, PUT, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (method === "OPTIONS") return route.fulfill({ status: 204, headers });
        const body = request.postDataJSON();
        if (method !== "GET") writes.push({ method, path, body });
        let json;
        if (method === "GET" && path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (method === "GET" && path === "/training-plan") {
            json = {
                athlete_id: athlete,
                training_plan_id: folderId,
                training_plan_start_date: "2026-11-23",
                timezone: "UTC",
                training_plan: folder,
            };
        } else if (method === "GET" && path === "/activities") json = [];
        else if (method === "GET" && path === "/wellness") json = [];
        else if (method === "GET" && path === "/sport-settings") json = [];
        else if (method === "GET" && path === "/events") json = [];
        else if (path === "/folders" && method === "GET") json = [folder];
        else if (path === `/folders/${folderId}` && method === "PUT") {
            expect(Object.keys(body).sort()).toEqual(["description", "id", "name"]);
            expect(body.id).toBe(folderId);
            expect(body.name).toBe(folder.name);
            folder.description = body.description;
            json = folder;
        } else if (method === "GET" && path === "/workouts") json = [];
        else {
            return route.fulfill({ status: 404, headers, json: { error: `Unexpected synthetic request: ${method} ${path}` } });
        }
        return route.fulfill({ status: 200, headers, json });
    });

    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Suggestions", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Continue" })).toBeVisible();
    await page.getByRole("button", { name: "Daniels", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Continue" })).toBeEnabled();
    await page.getByRole("button", { name: "Continue" }).click({ force: true });
    await page.getByRole("button", { name: "Set goal" }).click({ force: true, timeout: 30_000 });
    const goalInput = page.getByRole("textbox").last();
    await goalInput.click({ force: true });
    await page.waitForTimeout(300);
    await page.keyboard.type("55:00", { delay: 50 });
    await page.getByRole("button", { name: "Save goal" }).click({ force: true });

    await expect(page.getByText("Goal saved and plan details updated.")).toBeVisible({ timeout: 30_000 });
    expect(writes).toHaveLength(1);
    expect(writes[0].method).toBe("PUT");
    expect(writes[0].path).toBe(`/folders/${folderId}`);
    expect(folder.description).toContain('"goalTimeSec":3300');
    expect(folder.description).toContain("<!-- runningcoach:v1");
});
