import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC" });

const athlete = "i900001";
const date = (offset = 0) => {
    const now = new Date("2026-12-07T18:00:00Z");
    now.setUTCDate(now.getUTCDate() + offset);
    return now.toISOString().slice(0, 10);
};

async function syntheticUpstream(page, { loseFolderResponse = false, extendPlanForMoves = false } = {}) {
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
    if (extendPlanForMoves) {
        workouts.push({ id: 5003, folder_id: 3001, day: 20, name: "Easy 6 km", description: "- 6km Z2 Pace", type: "Run" });
    }
    let events = [
        { id: 6001, category: "WORKOUT", start_date_local: `${date(-1)}T07:00:00`, name: "Past", plan_folder_id: 3001, plan_workout_id: 5001 },
        { id: 6002, category: "WORKOUT", start_date_local: `${date(2)}T07:00:00`, name: "Easy 8 km", plan_folder_id: 3001, plan_workout_id: 5002 },
        { id: 6003, category: "WORKOUT", start_date_local: `${date(3)}T07:00:00`, name: "Unrelated" },
    ];
    if (extendPlanForMoves) {
        events.push({
            id: 6004,
            category: "WORKOUT",
            start_date_local: `${date(6)}T07:00:00`,
            name: "Easy 6 km",
            plan_folder_id: 3001,
            plan_workout_id: 5003,
        });
    }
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
        } else if (method === "PUT" && path.startsWith("/events/")) {
            const id = Number(path.split("/").pop());
            events = events.map(event => event.id === id ? { ...event, ...body } : event);
            json = events.find(event => event.id === id);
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
        } else if (method === "PUT" && path.startsWith("/workouts/")) {
            const id = Number(path.split("/").pop());
            const workout = workouts.find(item => item.id === id);
            if (!workout) return route.fulfill({ status: 404, headers, body: "" });
            Object.assign(workout, body);
            if (body.description) {
                const distance = body.description.match(/- Easy ([\d.]+)\s*km\b/i);
                const pace = body.description.match(/(\d+:\d+)\s*\/km-(\d+:\d+)\s*\/km/);
                if (distance && pace) {
                    const seconds = value => {
                        const [minutes, remainder] = value.split(":").map(Number);
                        return minutes * 60 + remainder;
                    };
                    workout.workout_doc = {
                        steps: [{
                            text: "Easy",
                            distance: Number(distance[1]) * 1000,
                            intensity: "active",
                            pace: { start: seconds(pace[1]), end: seconds(pace[2]), units: "secs/km" },
                        }],
                    };
                }
            }
            json = workout;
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

test("a picked non-applied plan accepts a suggestion and moves a workout", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create only" }).click({ force: true });
    await expect(page.getByText(/Created the plan folder with \d+ workouts/)).toBeVisible({ timeout: 60_000 });

    const folder = fake.folders.find(item => item.id !== 3001);
    expect(folder).toBeDefined();
    const planWorkouts = fake.workouts.filter(workout => workout.folder_id === folder.id);
    const firstWeek = Math.min(...planWorkouts.filter(workout => workout.day >= 0).map(workout => Math.floor(workout.day / 7)));
    const qualityWorkouts = planWorkouts
        .filter(workout => workout.day >= 0 && Math.floor(workout.day / 7) === firstWeek)
        .sort((left, right) => left.day - right.day);
    expect(qualityWorkouts.length).toBeGreaterThanOrEqual(3);
    for (const workout of planWorkouts.filter(workout => !qualityWorkouts.includes(workout))) {
        workout.workout_doc.steps[0].pace = { start: 330, end: 340, units: "secs/km" };
    }
    qualityWorkouts.forEach((workout, index) => {
        const zone = index % 2 === 0 ? "T" : "I";
        const pace = zone === "T" ? { start: 250, end: 260 } : { start: 220, end: 230 };
        Object.assign(workout, {
            name: `${zone === "T" ? "Threshold" : "Intervals"} 40 min`,
            description: `- ${zone} 8km ${zone === "T" ? "4:10/km-4:20/km" : "3:40/km-3:50/km"} Pace intensity=active`,
            workout_doc: {
                steps: [{
                    text: zone,
                    distance: 8000,
                    intensity: "ACTIVE",
                    pace: { ...pace, units: "secs/km" },
                }],
            },
        });
    });
    const suggestedWorkout = qualityWorkouts[1];

    await page.getByRole("tab", { name: "Suggestions", exact: true }).click({ force: true });
    const continueButton = page.getByRole("button", { name: "Continue", exact: true });
    if (await continueButton.isVisible().catch(() => false)) await continueButton.click({ force: true });
    await page.getByRole("button", { name: /^Plan / }).click({ force: true });
    await page.getByRole("button", { name: folder.name, exact: true }).click({ force: true });
    await page.getByRole("button", { name: "Review", exact: true }).first().click({ force: true, timeout: 30_000 });
    await expect(page.getByRole("button", { name: "Accept", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Accept", exact: true }).click({ force: true });
    await expect.poll(() => fake.writes.filter(write =>
        write.method === "PUT" && write.path === `/workouts/${suggestedWorkout.id}`).length).toBe(1, { timeout: 30_000 });
    await expect(page.getByText("Written to the plan's folder; it isn't applied to a calendar.", { exact: true }))
        .toBeVisible({ timeout: 30_000 });
    expect(fake.writes.filter(write => write.method === "PUT" && write.path === `/workouts/${suggestedWorkout.id}`))
        .toHaveLength(1);

    const occupiedDays = new Set(planWorkouts.map(workout => workout.day));
    const lastWorkoutDay = Math.max(...planWorkouts.map(workout => workout.day));
    const movingWorkout = planWorkouts.find(workout =>
        workout.id !== suggestedWorkout.id &&
        workout.day >= 4 &&
        workout.day < lastWorkoutDay &&
        !occupiedDays.has(workout.day + 1));
    expect(movingWorkout).toBeDefined();
    const movingDay = movingWorkout.day;
    await page.reload();
    await waitForCompose(page);
    await page.setViewportSize({ width: 1440, height: 1800 });
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    await page.getByRole("button", { name: /^Plan / }).click({ force: true });
    await page.getByRole("button", { name: `${folder.name} · Daniels`, exact: true }).click({ force: true });
    const workoutChip = page.getByRole("button", { name: new RegExp(`^${movingWorkout.name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}( |$)`) });
    await workoutChip.click({ force: true });
    await page.getByRole("button", { name: "Move to…" }).click({ force: true });
    const targetDate = new Date(`${folder.start_date_local.slice(0, 10)}T00:00:00Z`);
    targetDate.setUTCDate(targetDate.getUTCDate() + movingWorkout.day + 1);
    await page.getByRole("button", { name: "Pick a date" }).click({ force: true });
    const targetDateLabel = new Intl.DateTimeFormat("en-GB", {
        weekday: "long", day: "numeric", month: "long", year: "numeric", timeZone: "UTC",
    }).format(targetDate);
    const dateDialog = page.getByRole("dialog");
    await dateDialog.getByRole("button", { name: targetDateLabel, exact: true }).click({ force: true });
    const confirmDate = dateDialog.getByRole("button", { name: "OK", exact: true });
    await expect(confirmDate).toBeEnabled();
    await confirmDate.click({ force: true });
    await expect.poll(async () =>
        (await page.getByRole("checkbox").count()) +
        (await page.getByRole("button", { name: "Save", exact: true }).count()),
    ).toBeGreaterThan(0, { timeout: 30_000 });
    const acceptDeviation = page.getByRole("checkbox");
    if (await acceptDeviation.isVisible().catch(() => false)) {
        await acceptDeviation.click({ force: true });
        await expect(acceptDeviation).toBeChecked();
        const reasonField = page.getByRole("textbox").last();
        const reasonBox = await reasonField.boundingBox();
        expect(reasonBox).not.toBeNull();
        await page.mouse.click(reasonBox.x + reasonBox.width / 2, reasonBox.y + reasonBox.height / 2);
        await page.waitForTimeout(300);
        await page.keyboard.type("Synthetic test move", { delay: 50 });
        await expect(page.getByText(/Why this move is right for you \(19 of 200\)/)).toBeVisible();
        await reasonField.press("Tab");
    }
    await expect(page.getByRole("button", { name: "Save", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Save", exact: true }).click({ force: true });
    await expect(page.getByText("Moved and verified.", { exact: true })).toBeVisible({ timeout: 60_000 });

    const workoutWrites = fake.writes.filter(write => write.method === "PUT" && write.path.startsWith("/workouts/"));
    expect(workoutWrites.some(write => write.path === `/workouts/${suggestedWorkout.id}`)).toBe(true);
    expect(workoutWrites.some(write => write.path === `/workouts/${movingWorkout.id}` &&
        write.body.day === movingDay + 1)).toBe(true);
    expect(fake.writes.some(write => write.path.startsWith("/events/"))).toBe(false);
    expect(fake.writes.some(write => write.path === "/training-plan")).toBe(false);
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

test("mouse drag of a plan workout opens the move review and cancel restores its placement", async ({ page }) => {
    const fake = await syntheticUpstream(page, { extendPlanForMoves: true });
    await page.setViewportSize({ width: 1440, height: 1800 });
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
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });

    // The chip names its planned distance too, once the workout has steps.
    const chip = page.getByRole("button", { name: /^Easy 8 km( |$)/ });
    const chipBox = await chip.boundingBox();
    const target = await page.getByText("11", { exact: true }).boundingBox();
    expect(chipBox).not.toBeNull();
    expect(target).not.toBeNull();
    await page.mouse.move(chipBox.x + chipBox.width / 2, chipBox.y + chipBox.height / 2);
    await page.mouse.down();
    await page.mouse.move(target.x + 30, target.y + 35, { steps: 12 });
    await page.mouse.up();

    await page.getByRole("button", { name: "Daniels", exact: true }).click({ force: true });
    await page.getByRole("button", { name: "Continue", exact: true }).scrollIntoViewIfNeeded();
    await page.getByRole("button", { name: "Continue", exact: true }).click({ force: true });
    await expect(page.getByText("MOVE", { exact: true })).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec", { exact: true })).toBeVisible();
    await page.getByRole("button", { name: "Cancel", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Move to…" })).toBeVisible();
    expect(fake.writes).toEqual([]);

    const restored = await chip.boundingBox();
    expect(restored).not.toBeNull();
    expect(Math.abs(restored.x - chipBox.x)).toBeLessThan(2);

    await page.mouse.move(restored.x + restored.width / 2, restored.y + restored.height / 2);
    await page.mouse.down();
    await page.mouse.move(target.x + 30, target.y + 35, { steps: 12 });
    await page.mouse.up();
    await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec", { exact: true })).toBeVisible();
    await expect(page.getByRole("button", { name: "Save", exact: true })).toBeEnabled();
    await page.getByRole("button", { name: "Save", exact: true }).click({ force: true });
    await expect(page.getByText("Moved and verified.", { exact: true })).toBeVisible();
    expect(fake.writes.filter(write => ["/workouts/5002", "/events/6002"].includes(write.path))).toEqual([
        {
            method: "PUT",
            path: "/workouts/5002",
            body: { name: "Easy 8 km", description: "- 8km Z2 Pace", day: 18 },
        },
        {
            method: "PUT",
            path: "/events/6002",
            body: {
                start_date_local: `${date(4)}T07:00:00`,
                plan_folder_id: 3001,
                plan_workout_id: 5002,
            },
        },
    ]);
    await expect.poll(async () => {
        const moved = await chip.boundingBox();
        const eleven = await page.getByText("11", { exact: true }).boundingBox();
        const twelve = await page.getByText("12", { exact: true }).boundingBox();
        return moved && eleven && twelve && moved.x + moved.width / 2 > eleven.x && moved.x + moved.width / 2 < twelve.x;
    }).toBe(true);
});
