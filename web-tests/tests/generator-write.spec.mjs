import { expect, test } from "@playwright/test";
import { waitForCompose } from "./support.mjs";
import { date, openSignedIn, syntheticUpstream } from "./upstream.mjs";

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

test("reviewed replacement deletes only the confirmed future events", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openGenerator(page);
    await page.getByRole("button", { name: "Create and apply" }).click({ force: true });
    await expect(page.getByText(/Old plan.*is applied/)).toBeVisible();
    expect(fake.writes).toEqual([]);
    await page.getByRole("button", { name: "Apply to Synthetic's calendar" }).click({ force: true });
    await expect(page.getByText("Applied to Synthetic Runner's calendar.")).toBeVisible({ timeout: 60_000 });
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
