import { expect, test } from "@playwright/test";
import { waitForCompose } from "./support.mjs";
import { openSignedIn, syntheticUpstream } from "./upstream.mjs";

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
