import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC" });

const athlete = "i900001";
const date = (offset = 0) => {
    const now = new Date("2026-12-07T18:00:00Z");
    now.setUTCDate(now.getUTCDate() + offset);
    return now.toISOString().slice(0, 10);
};

async function syntheticUpstream(page, { loseFolderResponse = false } = {}) {
    const folders = [{
        id: 3001, athlete_id: athlete, name: "Old plan", type: "PLAN",
        start_date_local: `${date(-14)}T00:00:00`,
    }];
    const workouts = [
        { id: 5001, folder_id: 3001, day: 0, name: "Easy 8 km", description: "- 8km Z2 Pace", type: "Run",
            workout_doc: { steps: [{ text: "Easy", distance: 8000, intensity: "ACTIVE" }] } },
        { id: 5002, folder_id: 3001, day: 16, name: "Easy 8 km", description: "- 8km Z2 Pace", type: "Run",
            workout_doc: { steps: [{ text: "Easy", distance: 8000, intensity: "ACTIVE" }] } },
    ];
    let events = [
        { id: 6001, category: "WORKOUT", start_date_local: `${date(-1)}T07:00:00`, name: "Past", plan_folder_id: 3001, plan_workout_id: 5001 },
        { id: 6002, category: "WORKOUT", start_date_local: `${date(2)}T07:00:00`, name: "Easy 8 km", plan_folder_id: 3001, plan_workout_id: 5002 },
        { id: 6003, category: "WORKOUT", start_date_local: `${date(3)}T07:00:00`, name: "Unrelated" },
    ];
    const activities = Array.from({ length: 28 }, (_, i) => i).filter(i => i % 7 < 4).map(i => ({
        id: `a${i}`, start_date_local: `${date(-i - 1)}T07:00:00`, type: "Run",
        distance: i === 14 ? 10000 : 8000, moving_time: i === 14 ? 2380 : 2500,
        elapsed_time: i === 14 ? 2380 : 2500, race: i === 14, name: "Synthetic run",
    }));
    let applied = 3001;
    let appliedStart = date(-14);
    let nextId = 10000;
    const writes = [];
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${athlete}`, "");
        const method = request.method();
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, POST, PUT, DELETE, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (method === "OPTIONS") return route.fulfill({ status: 204, headers });
        const body = request.postDataJSON();
        if (method !== "GET") writes.push({ method, path, body });
        let json;
        if (method === "GET" && path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (method === "GET" && path === "/activities") {
            json = activities.filter(a => a.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
                a.start_date_local.slice(0, 10) <= url.searchParams.get("newest"));
        } else if (method === "GET" && path.startsWith("/activities/")) {
            json = path.slice("/activities/".length).split(",").map(id => ({ id, icu_intervals: [] }));
        } else if (method === "GET" && path === "/wellness") json = [];
        else if (method === "GET" && path === "/sport-settings") json = [{ id: 501, types: ["Run"], threshold_pace: 4.0 }];
        else if (method === "GET" && path === "/events") {
            json = events.filter(e => e.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
                e.start_date_local.slice(0, 10) <= url.searchParams.get("newest"));
        } else if (method === "DELETE" && path.startsWith("/events/")) {
            events = events.filter(e => e.id !== Number(path.split("/").pop()));
            return route.fulfill({ status: 200, headers, body: "" });
        } else if (path === "/training-plan") {
            if (method === "PUT") {
                applied = body.training_plan_id;
                appliedStart = body.training_plan_start_date;
                for (const w of workouts.filter(w => w.folder_id === applied)) {
                    const start = new Date(`${appliedStart.slice(0, 10)}T00:00:00Z`);
                    start.setUTCDate(start.getUTCDate() + w.day);
                    events.push({ id: nextId++, category: "WORKOUT", start_date_local: start.toISOString().slice(0, 10) + "T00:00:00",
                        name: w.name, description: w.description, type: w.type, plan_folder_id: applied, plan_workout_id: w.id });
                }
            }
            json = { athlete_id: athlete, training_plan_id: applied, training_plan_start_date: appliedStart,
                timezone: "UTC", training_plan: folders.find(f => f.id === applied) };
        } else if (path === "/folders") {
            if (method === "POST") {
                json = { ...body, id: nextId++, athlete_id: athlete };
                folders.push(json);
                if (loseFolderResponse) {
                    loseFolderResponse = false;
                    return route.abort("failed");
                }
            } else json = folders;
        } else if (path === "/workouts") {
            if (method === "POST") {
                json = { ...body, id: nextId++,
                    workout_doc: { steps: [{ text: "Easy", distance: 8000, intensity: "ACTIVE" }] } };
                workouts.push(json);
            } else json = workouts.filter(w => w.folder_id === Number(url.searchParams.get("folderId")));
        } else {
            throw new Error(`Unexpected synthetic request: ${method} ${path}`);
        }
        return route.fulfill({ status: 200, headers, json });
    });
    return {
        writes, folders, workouts,
        get events() { return events; },
        get applied() { return applied; },
        addAway() {
            events.push({
                id: 7001, category: "HOLIDAY",
                start_date_local: `${date(10)}T00:00:00`,
                end_date_local: `${date(12)}T00:00:00`,
                name: "Synthetic trip", training_availability: "UNAVAILABLE",
            });
        },
        changeApplied() {
            folders.push({ id: 3002, athlete_id: athlete, name: "Changed plan", type: "PLAN", start_date_local: `${date(-14)}T00:00:00` });
            applied = 3002;
        },
    };
}

async function openGenerator(page) {
    await page.clock.setFixedTime(new Date("2026-12-07T18:00:00Z"));
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Plan", exact: true }).click({ force: true });
    await page.getByRole("button", { name: "Daniels" }).click({ force: true });
    await expect(page.getByText("Selected: Daniels")).toBeVisible();
    await expect(page.getByRole("button", { name: "Continue" })).toBeEnabled();
    await page.getByRole("button", { name: "Continue" }).click({ force: true });
    await page.getByText("Maintenance", { exact: true }).click({ force: true, timeout: 15_000 });
    await expect(page.getByText("Show all weeks")).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText(/Easy .* km/).first()).toBeVisible();
    await expect(page.getByRole("button", { name: "Create and apply" })).toBeEnabled({ timeout: 30_000 });
}

test("reviewed replacement deletes only the confirmed future events", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    expect(fake.writes).toEqual([]);
    await page.getByRole("button", { name: "Apply to i900001's calendar" }).click({ force: true });
    await expect(page.getByText("Applied to i900001's calendar.")).toBeVisible({ timeout: 60_000 });
    expect(fake.writes.filter(w => w.method === "DELETE").map(w => w.path)).toEqual(["/events/6002"]);
    expect(fake.events.map(e => e.id)).toEqual(expect.arrayContaining([6001, 6003]));
    const newFolder = fake.folders.find(f => f.id !== 3001);
    expect(newFolder.description).toContain('"distanceUnit":"KM"');
    expect(fake.workouts.filter(w => w.folder_id === newFolder.id).some(w => w.description.includes("km"))).toBe(true);
});

test("a replacement review is refused when the applied plan changes", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    fake.changeApplied();
    await page.getByRole("button", { name: "Apply to i900001's calendar" }).click({ force: true });
    await expect(page.getByText(/Changed plan.*is applied/)).toBeVisible({ timeout: 30_000 });
    expect(fake.writes).toEqual([]);
});

test("a lost folder response is recovered via Check again", async ({ page }) => {
    const fake = await syntheticUpstream(page, { loseFolderResponse: true });
    await openGenerator(page);
    await page.getByRole("button", { name: "Create only" }).click({ force: true });
    await expect(page.getByRole("button", { name: "Check again" })).toBeVisible({ timeout: 30_000 });
    await page.reload();
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Plan", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Check again" })).toBeVisible({ timeout: 30_000 });
    await page.getByRole("button", { name: "Check again" }).click({ force: true });
    await expect(page.getByText(/Created the plan folder with \d+ workouts/)).toBeVisible({ timeout: 60_000 });
    await expect(page.getByRole("button", { name: "Check again" })).toHaveCount(0);
    expect(fake.writes.filter(w => w.method === "POST" && w.path === "/folders")).toHaveLength(1);
    expect(fake.workouts.filter(w => w.folder_id !== 3001).length).toBeGreaterThan(0);
});

test("Away revisions are available and the Plan header opens Realign", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    await page.getByRole("button", { name: "Apply to i900001's calendar" }).click({ force: true });
    await expect(page.getByText(/^Applied to (Synthetic Runner|i900001)'s calendar\.$/)).toBeVisible({ timeout: 60_000 });
    const originalPlan = fake.applied;
    fake.addAway();

    await page.getByRole("tab", { name: "Suggestions", exact: true }).click({ force: true });
    await expect(page.getByText(/Away/).first()).toBeVisible({ timeout: 30_000 });
    // As on the desktop, the Away card opens from its row; the Away group comes first.
    await page.getByRole("button", { name: "Review", exact: true }).first().click({ force: true, timeout: 30_000 });
    await expect(page.getByRole("button", { name: "Apply", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Apply", exact: true }).click({ force: true });
    await expect(page.getByText(/^Applied to (Synthetic Runner|i900001)'s calendar\.$/)).toBeVisible({ timeout: 60_000 });
    const revision = fake.folders.find(folder => folder.id === fake.applied);
    expect(revision.id).not.toBe(originalPlan);
    expect(revision.description).toContain(`"revisedFrom":${originalPlan}`);

    await page.getByRole("tab", { name: "Plan", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Realign", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Realign", exact: true }).click({ force: true });
    await expect(page.getByText(/Realign Maintenance/)).toBeVisible({ timeout: 30_000 });
});
