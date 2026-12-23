import { expect, test } from "@playwright/test";
import { waitForCompose } from "./support.mjs";
import { addForeignPlan, date, openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });

async function openGenerator(page) {
    await openSignedIn(page);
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

test("the plan form omits automatically calculated starting inputs and the projection notice", async ({ page }) => {
    await syntheticUpstream(page);
    await openGenerator(page);

    for (const label of ["Starting fitness", "Fitness (CTL)", "Fatigue (ATL)", "Longest recent run"]) {
        await expect(page.getByText(label, { exact: true }), `${label} is not an input`).toHaveCount(0);
    }
    await expect(page.getByText("Starting weekly volume", { exact: true })).toBeAttached();
    await expect(page.getByText("Fitness anchor", { exact: true })).toBeAttached();
    await expect(page.getByText(/No remaining planned runs are on the calendar/)).toHaveCount(0);
    await expect(page.getByText(/Projected longest recent run/)).toHaveCount(0);
});

test("reviewed replacement keeps earlier workouts and deletes events from the new start", async ({ page }) => {
    const fake = await syntheticUpstream(page, {
        extraEvents: [{
            id: 6004,
            category: "WORKOUT",
            start_date_local: `${date(8)}T07:00:00`,
            name: "Easy 6 km",
            plan_folder_id: 3001,
            plan_workout_id: 5001,
        }],
    });
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    await expect(page.getByText(/Workouts before .* will be kept/)).toBeVisible();
    expect(fake.writes).toEqual([]);
    await page.getByRole("button", { name: "Apply to Synthetic's calendar" }).click({ force: true });
    await expect(page.getByText("Applied to Synthetic Runner's calendar.")).toBeVisible({ timeout: 60_000 });
    expect(fake.writes.filter(w => w.method === "DELETE").map(w => w.path)).toEqual(["/events/6004"]);
    expect(fake.events.map(e => e.id)).toEqual(expect.arrayContaining([6001, 6002, 6003]));
    expect(fake.events.map(e => e.id)).not.toContain(6004);
    const newFolder = fake.folders.find(f => f.id !== 3001);
    expect(newFolder.description).toContain('"distanceUnit":"KM"');
    expect(fake.workouts.filter(w => w.folder_id === newFolder.id).some(w => w.description.includes("km"))).toBe(true);
});

test("an applied plan is selected on Calendar without a manual refresh", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    await page.getByRole("button", { name: "Apply to Synthetic's calendar" }).click({ force: true });
    await expect(page.getByText("Applied to Synthetic Runner's calendar.")).toBeVisible({ timeout: 60_000 });

    await page.waitForTimeout(5_000);
    const newFolder = fake.folders.find(folder => folder.id === fake.applied);
    expect(newFolder).toBeDefined();
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: `Plan ${newFolder.name} · Daniels`, exact: true }))
        .toBeVisible({ timeout: 10_000 });
});

test("a replacement review is refused when the applied plan changes", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    fake.changeApplied();
    await page.getByRole("button", { name: "Apply to Synthetic's calendar" }).click({ force: true });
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
    await expect(page.getByRole("button", { name: "Refresh", exact: true })).toBeEnabled();
    await page.getByRole("button", { name: /^Plan / }).click({ force: true });
    await page.getByRole("button", { name: `${folder.name} · Daniels`, exact: true }).click({ force: true });
    const workoutChip = page.getByRole("button", { name: new RegExp(`^${movingWorkout.name.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}(,| |$)`) });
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

// As on the desktop, a picked plan this browser has no record of shows its workout with Move to… refused for want of
// the plan's method, and no Delete, never a failed check.
test("a picked plan this browser has no record of shows its workout with the move refused", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    const foreign = addForeignPlan(fake);
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    await page.getByRole("button", { name: /^Plan / }).click({ force: true });
    await page.getByRole("button", { name: foreign.folder, exact: true }).click({ force: true });
    await page.getByRole("button", { name: new RegExp(`^${foreign.workout}( |,|$)`) }).click({ force: true, timeout: 30_000 });
    await expect(page.getByText("Choose this plan's method to move its workouts.", { exact: true })).toBeVisible({ timeout: 30_000 });
    await expect(page.getByText(/Could not check or save this change/)).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Delete workout" })).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test("Away revisions are available and the Plan header opens Realign", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    await page.getByRole("button", { name: "Apply to Synthetic's calendar" }).click({ force: true });
    await expect(page.getByText("Applied to Synthetic Runner's calendar.")).toBeVisible({ timeout: 60_000 });
    const originalPlan = fake.applied;
    fake.addAway();

    await page.getByRole("tab", { name: "Suggestions", exact: true }).click({ force: true });
    await expect(page.getByText(/Away/).first()).toBeVisible({ timeout: 30_000 });
    // As on the desktop, the Away card opens from its row; the Away group comes first.
    await page.getByRole("button", { name: "Review", exact: true }).first().click({ force: true, timeout: 30_000 });
    await expect(page.getByRole("button", { name: "Apply", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Apply", exact: true }).click({ force: true });
    await expect(page.getByText("Applied to Synthetic Runner's calendar.")).toBeVisible({ timeout: 60_000 });
    const revision = fake.folders.find(folder => folder.id === fake.applied);
    expect(revision.id).not.toBe(originalPlan);
    expect(revision.description).toContain(`"revisedFrom":${originalPlan}`);

    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: `Plan ${revision.name} · Daniels`, exact: true }))
        .toBeVisible({ timeout: 10_000 });
    await page.getByRole("tab", { name: "Plan", exact: true }).click({ force: true });
    await expect(page.getByRole("button", { name: "Realign", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Realign", exact: true }).click({ force: true });
    await expect(page.getByText(/Realign Maintenance/)).toBeVisible({ timeout: 30_000 });
});

test("mouse drag of a plan workout opens the move review and cancel restores its placement", async ({ page }) => {
    const fake = await syntheticUpstream(page, { extendPlanForMoves: true });
    await page.setViewportSize({ width: 1440, height: 1800 });
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });

    // The chip names its planned distance too, once the workout has steps.
    const chip = page.getByRole("button", { name: /^Easy 8 km,/ });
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
