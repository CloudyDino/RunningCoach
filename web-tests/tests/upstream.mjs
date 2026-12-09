// A synthetic intervals.icu for specs that sign in: athlete i900001 with an applied plan, a few planned workouts and
// four weeks of runs around a fixed "now". Nothing reaches the live API.
import { expect } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";
import { bringIntoView, tap } from "./touch.mjs";

export const ATHLETE = "i900001";
export const NOW = new Date("2026-12-07T18:00:00Z");

/** The ISO date [offset] days from [NOW]. */
export const date = (offset = 0) => {
    const day = new Date(NOW);
    day.setUTCDate(day.getUTCDate() + offset);
    return day.toISOString().slice(0, 10);
};

/**
 * Routes intervals.icu to an in-memory athlete. Reads answer from its folders, workouts, events and runs; writes change
 * them and are recorded in `writes`. With [loseFolderResponse] the first folder created is kept but its response lost;
 * [extraEvents] join the calendar; without [planApplied] no plan is applied; [extendPlanForMoves] adds a third planned
 * workout, so the plan's week around a moved one keeps its runs.
 */
export async function syntheticUpstream(
    page,
    { loseFolderResponse = false, extraEvents = [], planApplied = true, extendPlanForMoves = false } = {},
) {
    const folders = [{
        id: 3001, athlete_id: ATHLETE, name: "Old plan", type: "PLAN",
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
        ...extraEvents,
    ];
    if (extendPlanForMoves) {
        events.push({
            id: 6004, category: "WORKOUT", start_date_local: `${date(6)}T07:00:00`, name: "Easy 6 km",
            plan_folder_id: 3001, plan_workout_id: 5003,
        });
    }
    const activities = Array.from({ length: 28 }, (_, i) => i).filter(i => i % 7 < 4).map(i => ({
        id: `a${i}`, start_date_local: `${date(-i - 1)}T07:00:00`, type: "Run",
        distance: i === 14 ? 10000 : 8000, moving_time: i === 14 ? 2380 : 2500,
        elapsed_time: i === 14 ? 2380 : 2500, race: i === 14, name: "Synthetic run",
    }));
    let applied = planApplied ? 3001 : null;
    let appliedStart = date(-14);
    let nextId = 10000;
    const writes = [];
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${ATHLETE}`, "");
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
        if (method === "GET" && path === "") json = { id: ATHLETE, name: "Synthetic Runner", measurement_preference: "meters" };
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
            json = applied === null ? { athlete_id: ATHLETE, training_plan_id: null, timezone: "UTC" } : {
                athlete_id: ATHLETE, training_plan_id: applied, training_plan_start_date: appliedStart,
                timezone: "UTC", training_plan: folders.find(f => f.id === applied),
            };
        } else if (path === "/folders") {
            if (method === "POST") {
                json = { ...body, id: nextId++, athlete_id: ATHLETE };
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
            folders.push({ id: 3002, athlete_id: ATHLETE, name: "Changed plan", type: "PLAN", start_date_local: `${date(-14)}T00:00:00` });
            applied = 3002;
        },
    };
}

/**
 * Adds to [fake] a plan folder made elsewhere, not applied and with no plan details, holding one workout three days
 * from now; this browser has no record of it. Returns the folder's name and the workout's.
 */
export function addForeignPlan(fake) {
    const folder = { id: 3010, athlete_id: ATHLETE, name: "Plan from elsewhere", type: "PLAN", start_date_local: `${date(-7)}T00:00:00` };
    fake.folders.push(folder);
    fake.workouts.push({ id: 5010, folder_id: folder.id, day: 10, name: "Elsewhere easy", description: "- 6km Z2 Pace", type: "Run" });
    return { folder: folder.name, workout: "Elsewhere easy" };
}

/** Opens the production app at [NOW], signed in to the synthetic athlete with a remembered (synthetic) key. */
export async function openSignedIn(page) {
    await page.clock.setFixedTime(NOW);
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
}

/**
 * From the signed-in app, builds a Daniels maintenance plan for the synthetic athlete and asks to create and apply it,
 * which opens the review sheet before anything is written. Every control is tapped by touch, scrolled into view first.
 */
export async function openReview(page) {
    const press = async (locator) => {
        await bringIntoView(page, locator);
        await tap(page, locator);
    };
    await press(page.getByRole("tab", { name: "Plan", exact: true }));
    await press(page.getByRole("button", { name: "Daniels" }));
    await expect(page.getByText("Selected: Daniels")).toBeAttached();
    await expect(page.getByRole("button", { name: "Continue" })).toBeEnabled();
    await press(page.getByRole("button", { name: "Continue" }));
    await expect(page.getByText("Maintenance", { exact: true })).toBeAttached({ timeout: 15_000 });
    await press(page.getByText("Maintenance", { exact: true }));
    await expect(page.getByRole("button", { name: "Create and apply" })).toBeEnabled({ timeout: 30_000 });
    await press(page.getByRole("button", { name: "Create and apply" }));
    await expect(page.getByText(/Old plan.*is applied/)).toBeAttached();
}
