// The phone Calendar (PLAN phase 4), by touch at each phone project's size: the month as an agenda of days with no
// month grid, a workout's detail in a bottom sheet with Move to… and Delete, and Move to… through the date picker to
// the checked move, which the synthetic upstream would record but never receives.
import { expect, test } from "@playwright/test";
import { bringIntoView, centre, inViewport, longPressDrag, swipe, tap } from "./touch.mjs";
import { date, openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });

async function openCalendar(page) {
    // A calendar workout outside any plan, which the browser may move while no plan is applied.
    const loose = { id: 6101, category: "WORKOUT", start_date_local: `${date(4)}T07:00:00`, name: "Loose run", type: "Run" };
    const fake = await syntheticUpstream(page, { extraEvents: [loose], planApplied: false });
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).tap({ force: true });
    await expect(page.getByText("December 2026").first()).toBeAttached({ timeout: 30_000 });
    await expect(looseRun(page)).toBeAttached({ timeout: 30_000 });
    return fake;
}

const looseRun = (page) => page.getByRole("button", { name: /^Loose run,/ });

/** A button by its exact name; the sheet's scrim is a button holding the whole sheet's text. */
const button = (page, name) => page.getByRole("button", { name, exact: true });

/** Opens the loose workout's sheet and starts this browser's record of changes, as a first edit here asks. */
async function openLooseRun(page) {
    await bringIntoView(page, looseRun(page));
    await tap(page, looseRun(page));
    await expect(page.getByText("FRI 11 DEC · WORKOUT")).toBeAttached();
    await expect(button(page, "Continue")).toBeAttached({ timeout: 15_000 });
    await tap(page, button(page, "Continue"));
    await expect(button(page, "Move to…")).toBeEnabled({ timeout: 15_000 });
}

test("the Calendar lists the month day by day, with each week's figures and no month grid", async ({ page }) => {
    await openCalendar(page);
    // Every day of the month has its row; the grid would show each weekday once, as its column head.
    for (const day of [1, 15, 31]) await expect(page.getByText(String(day), { exact: true }).first()).toBeAttached();
    expect(await page.getByText("MON", { exact: true }).count()).toBeGreaterThan(1);
    await expect(page.getByText("7–13 DEC")).toBeAttached();
    await expect(page.getByText("7 DEC", { exact: true })).toHaveCount(0);
    // Today's week is brought into view on open.
    await expect.poll(() => inViewport(page, page.getByText("7–13 DEC"))).toBe(true);
});

test("the month, its arrows and Today stay pinned in view while the agenda scrolls under them", async ({ page }) => {
    await openCalendar(page);
    const pinned = [page.getByText("December 2026").first(), button(page, "Previous month"), button(page, "Next month"), button(page, "Today")];
    const before = await Promise.all(pinned.map((p) => p.boundingBox()));
    const week = page.getByText("7–13 DEC");
    const weekBefore = await week.boundingBox();
    const { width, height } = page.viewportSize();
    await swipe(page, { x: width - 16, y: height * 0.7 }, { x: width - 16, y: height * 0.45 });

    await expect.poll(async () => (await week.boundingBox())?.y, "the agenda scrolled").toBeLessThan(weekBefore.y - 20);
    for (const [i, p] of pinned.entries()) {
        const box = await p.boundingBox();
        expect(Math.abs(box.y - before[i].y), `${p} stays put`).toBeLessThan(1);
        expect(await inViewport(page, p)).toBe(true);
    }
});

test("a tap on a workout opens its detail in a sheet with Move to… and Delete workout in view", async ({ page }) => {
    const fake = await openCalendar(page);
    await openLooseRun(page);

    for (const name of ["Move to…", "Delete workout", "Close"]) {
        await expect.poll(() => inViewport(page, button(page, name)), name).toBe(true);
    }
    await tap(page, button(page, "Close"));
    await expect(button(page, "Move to…")).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test("Move to… opens the date picker, then the checked move with Save, and Cancel writes nothing", async ({ page }) => {
    const fake = await openCalendar(page);
    await openLooseRun(page);
    await tap(page, button(page, "Move to…"));

    const ok = button(page, "OK");
    await expect(ok).toBeAttached();
    await expect.poll(() => inViewport(page, ok)).toBe(true);
    await tap(page, page.getByRole("button", { name: /\b12 December 2026$/ }));
    await tap(page, ok);

    await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });
    await expect(page.getByText("Loose run: Fri 11 Dec → Sat 12 Dec")).toBeAttached();
    await expect.poll(() => inViewport(page, button(page, "Save"))).toBe(true);
    expect(fake.writes, "nothing is written before Save").toEqual([]);
    await tap(page, button(page, "Cancel"));
    await expect(button(page, "Save")).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

// Plan workouts move by touch as by mouse (the plan-chip drag): through the same checked move, with nothing written
// before Save.
async function openPlanCalendar(page) {
    const fake = await syntheticUpstream(page, { extendPlanForMoves: true });
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).tap({ force: true });
    await expect(page.getByText("December 2026").first()).toBeAttached({ timeout: 30_000 });
    await expect(page.getByRole("button", { name: /^Easy 8 km/ }).first()).toBeAttached({ timeout: 30_000 });
    return fake;
}

const planRun = (page) => page.getByRole("button", { name: /^Easy 8 km,/ });

/** Answers the first plan edit's questions, the plan's method and this browser's record, as the desktop asks the first. */
async function startPlanRecord(page) {
    await expect(button(page, "Daniels")).toBeAttached({ timeout: 15_000 });
    await bringIntoView(page, button(page, "Daniels"));
    await tap(page, button(page, "Daniels"));
    await bringIntoView(page, button(page, "Continue"));
    await tap(page, button(page, "Continue"));
}

test("a plan workout lifted by a long press and let go on another day opens its checked move", async ({ page }) => {
    const fake = await openPlanCalendar(page);
    await bringIntoView(page, planRun(page));
    await longPressDrag(page, await centre(planRun(page)), await centre(page.getByText("11", { exact: true }).first()));
    await startPlanRecord(page);

    await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec")).toBeAttached({ timeout: 30_000 });
    await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });
    // In the workout's sheet, scrolled to its foot.
    await bringIntoView(page, button(page, "Save"));
    expect(await inViewport(page, button(page, "Cancel"))).toBe(true);
    expect(fake.writes, "nothing is written before Save").toEqual([]);
    await tap(page, button(page, "Cancel"));
    await expect(button(page, "Save")).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test("a plan workout's sheet moves it through Move to… and the date picker, to the same checked move", async ({ page }) => {
    const fake = await openPlanCalendar(page);
    await bringIntoView(page, planRun(page));
    await tap(page, planRun(page));
    await startPlanRecord(page);
    await expect(button(page, "Move to…")).toBeEnabled({ timeout: 15_000 });
    await bringIntoView(page, button(page, "Move to…"));
    await tap(page, button(page, "Move to…"));
    const ok = button(page, "OK");
    await expect(ok).toBeAttached();
    await tap(page, page.getByRole("button", { name: /\b11 December 2026$/ }));
    await tap(page, ok);

    await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec")).toBeAttached({ timeout: 30_000 });
    await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });
    expect(fake.writes).toEqual([]);
    await tap(page, button(page, "Cancel"));
    expect(fake.writes).toEqual([]);
});

test.describe("on a tablet by touch", () => {
    test.use({ viewport: { width: 768, height: 1024 } });

    test("the month grid lifts a plan chip by a long press and drops it into the checked move", async ({ page }, testInfo) => {
        test.skip(testInfo.project.name !== "phone", "real touch input (Chromium) at a tablet's size, once");
        const fake = await openPlanCalendar(page);
        // The grid, not the agenda: weekday heads once each.
        await expect(page.getByText("MON", { exact: true })).toHaveCount(1);
        const chip = page.getByRole("button", { name: /^Easy 8 km( |$)/ });
        await longPressDrag(page, await centre(chip), await centre(page.getByText("11", { exact: true }).first()));
        await startPlanRecord(page);

        await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec")).toBeAttached({ timeout: 30_000 });
        await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });
        await tap(page, button(page, "Cancel"));
        expect(fake.writes).toEqual([]);
    });
});
