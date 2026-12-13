import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC", viewport: { width: 1440, height: 1200 } });

test("Suggestions reports an injury as a shared INJURED calendar event", async ({ page }) => {
    const athlete = "i900001";
    const today = new Date("2026-12-07T18:00:00Z");
    const events = [];
    const writes = [];
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${athlete}`, "");
        const method = request.method();
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, POST, PUT, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (method === "OPTIONS") return route.fulfill({ status: 204, headers });
        if (method === "POST" && path === "/events") {
            const body = request.postDataJSON();
            writes.push({ method, path, body });
            const event = { id: 8801, ...body };
            events.push(event);
            return route.fulfill({ status: 200, headers, json: event });
        }
        let json;
        if (path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (path === "/training-plan") json = { athlete_id: athlete, timezone: "UTC" };
        else if (path === "/activities" || path === "/wellness" || path === "/folders" || path === "/sport-settings") json = [];
        else if (path === "/events") {
            json = events.filter(event =>
                event.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
                event.start_date_local.slice(0, 10) <= url.searchParams.get("newest"));
        } else throw new Error(`Unexpected synthetic request: ${method} ${path}`);
        return route.fulfill({ status: 200, headers, json });
    });

    await page.clock.setFixedTime(today);
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.evaluate(async () => {
        await new Promise((resolve, reject) => {
            const request = indexedDB.open("runningcoach.preferences.i900001", 1);
            request.onupgradeneeded = () => request.result.createObjectStore("records");
            request.onerror = () => reject(request.error);
            request.onsuccess = () => {
                const db = request.result;
                const transaction = db.transaction("records", "readwrite");
                transaction.objectStore("records").put({
                    version: 3,
                    revision: "synthetic",
                    payload: `{"ownerAthleteId":"i900001","coachedAthleteIds":[],"athletes":{"i900001":{"volumeCeilingMeters":null,"volumeCeilingSeconds":null,"hardEffortActivityIds":[],"manualRaceResults":[],"injuryReports":[],"rejectedFingerprints":[],"awayPeriods":[],"raceDistanceChoice":null}},"plans":{},"athleteNames":{},"display":{"units":"MILES","theme":"SYSTEM","formDisplay":"FOLLOW_INTERVALS"},"oauthSignIn":false}`,
                    pending: null,
                    scoped: [],
                }, "preferences");
                transaction.oncomplete = () => {
                    db.close();
                    resolve();
                };
                transaction.onerror = () => reject(transaction.error);
            };
        });
    });
    await page.reload();
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Suggestions", exact: true }).click({ force: true });

    await page.getByRole("button", { name: "Report injury or illness", exact: true }).click({ force: true });
    const startDate = page.getByRole("textbox", { name: "Start date" });
    await startDate.click({ force: true });
    await page.waitForTimeout(300);
    await page.keyboard.type("2026-12-06", { delay: 30 });
    const note = page.getByRole("textbox", { name: "Note" });
    await note.click({ force: true });
    await page.waitForTimeout(300);
    await page.keyboard.type("sore calf", { delay: 30 });
    await page.getByRole("button", { name: "Report", exact: true }).click({ force: true });

    await expect.poll(() => writes.length).toBe(1);
    expect(writes[0].method).toBe("POST");
    expect(writes[0].path).toBe("/events");
    expect(writes[0].body.category).toBe("INJURED");
    expect(writes[0].body.start_date_local).toBe("2026-12-06T00:00:00");
    expect(writes[0].body.end_date_local).toBe("2026-12-08T00:00:00");
    expect(writes[0].body.training_availability).toBe("NORMAL");
    expect(writes[0].body.external_id).toMatch(/^runningcoach:injury:v1:active:/);
    expect(writes[0].body.description).toBe("sore calf");
    await expect(page.getByText(/Injury or illness since/)).toBeVisible();
});
