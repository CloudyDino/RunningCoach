import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC", viewport: { width: 1440, height: 1200 } });

test("a loose calendar workout suggestion can be accepted and verified", async ({ page }) => {
    const athlete = "i900001";
    const today = new Date("2026-12-07T18:00:00Z");
    const date = (offset) => {
        const value = new Date(today);
        value.setUTCDate(value.getUTCDate() + offset);
        return value.toISOString().slice(0, 10);
    };
    const activities = Array.from({ length: 6 }, (_, index) => {
        const monday = new Date(`${date(-7 * (index + 1))}T00:00:00Z`);
        return [[1, 6], [2, 8], [3, 6], [5, 8], [6, 12]].map(([day, distance]) => {
            const start = new Date(monday);
            start.setUTCDate(start.getUTCDate() + day);
            const runDate = start.toISOString().slice(0, 10);
            return {
                id: `r${runDate}`,
                start_date_local: `${runDate}T07:00:00`,
                type: "Run",
                distance: distance * 1000,
                moving_time: distance * 340,
                elapsed_time: distance * 340,
            };
        });
    }).flat();
    let event = {
        id: 8801,
        category: "WORKOUT",
        start_date_local: "2026-12-09T07:15:00",
        name: "Easy run",
        type: "Run",
        description: "Easy, conversational.\n\n- Easy 8km 4:30/km-4:40/km Pace",
        workout_doc: {
            steps: [{ text: "Easy", distance: 8000, duration: 2200, pace: { start: 270, end: 280, units: "secs/km" } }],
        },
    };
    const writes = [];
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
        if (method === "PUT" && path === "/events/8801") {
            const body = request.postDataJSON();
            writes.push({ method, path, body });
            event = { ...event, ...body };
            return route.fulfill({ status: 200, headers, json: event });
        }
        let json;
        if (path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (path === "/training-plan") json = { athlete_id: athlete, timezone: "UTC" };
        else if (path === "/activities") {
            json = activities.filter(activity =>
                activity.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
                activity.start_date_local.slice(0, 10) <= url.searchParams.get("newest"));
        } else if (path.startsWith("/activities/")) {
            json = path.slice("/activities/".length).split(",").map(id => ({ id, icu_intervals: [] }));
        } else if (path === "/events") {
            json = event.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
                event.start_date_local.slice(0, 10) <= url.searchParams.get("newest") ? [event] : [];
        } else if (path === "/sport-settings") json = [{ id: 501, types: ["Run"], threshold_pace: 4.0 }];
        else if (path === "/wellness" || path === "/folders") json = [];
        else throw new Error(`Unexpected synthetic request: ${method} ${path}`);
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
                    payload: `{"ownerAthleteId":"i900001","coachedAthleteIds":[],"athletes":{"i900001":{"volumeCeilingMeters":null,"volumeCeilingSeconds":null,"hardEffortActivityIds":[],"manualRaceResults":[{"date":"2026-11-27","distanceMeters":5000.0,"timeSeconds":1317.0}],"injuryReports":[],"rejectedFingerprints":[],"awayPeriods":[],"raceDistanceChoice":null}},"plans":{},"athleteNames":{},"display":{"units":"MILES","theme":"SYSTEM","formDisplay":"FOLLOW_INTERVALS"},"oauthSignIn":false}`,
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
    const continueButton = page.getByRole("button", { name: "Continue", exact: true });
    if (await continueButton.isVisible().catch(() => false)) await continueButton.click({ force: true });
    // As on the desktop, each suggestion is a row that opens to its card.
    await page.getByRole("button", { name: "Review", exact: true }).first().click({ force: true, timeout: 30_000 });
    await expect(page.getByText(/asks for .* faster than your current easy pace/i).first()).toBeVisible({ timeout: 30_000 });
    await page.getByRole("button", { name: "Accept", exact: true }).click({ force: true });
    // The receipt names the athlete as the desktop does: by name once it is read, else by id.
    await expect(page.getByText(/^Applied to (Synthetic Runner|i900001|the athlete)'s calendar\.$/)).toBeVisible({ timeout: 30_000 });
    expect(writes).toHaveLength(1);
    expect(writes[0].method).toBe("PUT");
    expect(writes[0].path).toBe("/events/8801");
    expect(Object.keys(writes[0].body).sort()).toEqual(["description", "name"]);
    expect(event.description).not.toContain("4:30/km");
});
