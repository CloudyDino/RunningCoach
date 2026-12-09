// The P0 phone fixes, by touch at each phone project's size: time off from the calendar's agenda by a tap or a long
// press and drag, a workout lifted by a long press, a swipe that still scrolls, the review sheet's Apply and Cancel and
// the date picker's OK and Cancel inside the viewport. Writes go to the synthetic upstream only, and none are made here.
import { expect, test } from "@playwright/test";
import { bringIntoView, centre, inViewport, longPressDrag, swipe, tap } from "./touch.mjs";
import { date, openReview, openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });

const MIN_TARGET = 44;

/** The day number [day] of the shown month (December 2026) in its agenda row, the first reading it. */
const dayNumber = (page, day) => page.getByText(String(day), { exact: true }).first();

async function openCalendar(page, { planApplied = true } = {}) {
    // A calendar workout outside any plan, which the browser may move while no plan is applied.
    const loose = { id: 6101, category: "WORKOUT", start_date_local: `${date(4)}T07:00:00`, name: "Loose run", type: "Run" };
    const fake = await syntheticUpstream(page, { extraEvents: [loose], planApplied });
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).tap({ force: true });
    await expect(page.getByText("December 2026")).toBeAttached({ timeout: 30_000 });
    await expect(looseRun(page)).toBeAttached({ timeout: 30_000 });
    return fake;
}

/** The loose workout's card, read as its title, kind and figure. */
const looseRun = (page) => page.getByRole("button", { name: /^Loose run,/ });

// The time-off editor's date fields, First day then Last day; their labels are not tied to them in the accessibility DOM.
const firstDay = (page) => page.getByRole("textbox").nth(0);
const lastDay = (page) => page.getByRole("textbox").nth(1);

test("a tap on an empty day opens its time-off editor, as a click does on desktop", async ({ page }) => {
    const fake = await openCalendar(page);
    await bringIntoView(page, dayNumber(page, 17));
    await tap(page, dayNumber(page, 17));

    await expect(page.getByText("ADD TO CALENDAR")).toBeAttached();
    await expect(firstDay(page)).toHaveText(/Thu 17 Dec 2026/);
    await expect(lastDay(page)).toHaveText(/Thu 17 Dec 2026/);
    expect(fake.writes).toEqual([]);
});

test("a long press then a drag across days offers the range to time off, which opens its editor", async ({ page }) => {
    const fake = await openCalendar(page);
    await bringIntoView(page, dayNumber(page, 15));
    await longPressDrag(page, await centre(dayNumber(page, 15)), await centre(dayNumber(page, 17)));

    await expect(page.getByText("15–17 Dec · 3 days")).toBeAttached();
    await expect(page.getByText("ADD TO CALENDAR"), "nothing opens before the bar is answered").toHaveCount(0);
    for (const label of ["Mark away", "Injury", "Cancel"]) {
        await expect.poll(() => inViewport(page, page.getByRole("button", { name: label, exact: true }))).toBe(true);
    }
    await tap(page, page.getByRole("button", { name: "Injury", exact: true }));

    await expect(page.getByText("ADD TO CALENDAR")).toBeAttached();
    await expect(page.getByText("15–17 Dec · 3 days")).toHaveCount(0);
    await expect(firstDay(page)).toHaveText(/Tue 15 Dec 2026/);
    await expect(lastDay(page)).toHaveText(/Thu 17 Dec 2026/);
    expect(fake.writes).toEqual([]);
});

test("a swipe over the calendar's days scrolls the page and marks nothing", async ({ page }) => {
    await openCalendar(page);
    const { height } = page.viewportSize();
    // A day in the lower part of the viewport, before anything scrolled.
    let day;
    for (let d = 1; d <= 31 && !day; d++) {
        const box = await dayNumber(page, d).boundingBox();
        if (box && box.y > height * 0.45 && box.y < height * 0.8) day = dayNumber(page, d);
    }
    expect(day, "a day number low in the viewport").toBeTruthy();
    const before = (await day.boundingBox()).y;
    const at = await centre(day);
    await swipe(page, at, { x: at.x, y: height * 0.2 });
    await page.waitForTimeout(300);

    expect((await day.boundingBox()).y).toBeLessThan(before - 10);
    await expect(page.getByText("ADD TO CALENDAR")).toHaveCount(0);
});

test("a workout lifts only after a long press: a swipe over it scrolls, a held drag goes through the checked move", async ({ page }) => {
    const fake = await openCalendar(page, { planApplied: false });
    const chip = looseRun(page);
    await bringIntoView(page, chip);
    const before = (await chip.boundingBox()).y;
    const at = await centre(chip);
    await swipe(page, at, { x: at.x, y: at.y - 120 });
    await page.waitForTimeout(500);
    expect((await chip.boundingBox()).y, "the page scrolled under the swipe").toBeLessThan(before - 20);
    await expect(page.getByRole("button", { name: "Continue", exact: true }), "and nothing moved").toHaveCount(0);

    await bringIntoView(page, chip);
    await longPressDrag(page, await centre(chip), await centre(dayNumber(page, 12)));
    // A first move in this browser starts its record of changes, as with the mouse; nothing is written before Save.
    const proceed = page.getByRole("button", { name: "Continue", exact: true });
    await expect(proceed).toBeAttached({ timeout: 15_000 });
    // In the workout's sheet, which rises over the agenda.
    await expect.poll(() => inViewport(page, proceed)).toBe(true);
    await tap(page, proceed);
    await expect(page.getByRole("button", { name: "Save", exact: true })).toBeEnabled({ timeout: 15_000 });
    await expect(page.getByText(/Sat 12 Dec/).first()).toBeAttached();
    expect(fake.writes).toEqual([]);
});

test("the review sheet shows Apply and Cancel inside the viewport, and Cancel writes nothing", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openSignedIn(page);
    await openReview(page);
    const apply = page.getByRole("button", { name: "Apply to Synthetic's calendar" });
    const cancel = page.getByRole("button", { name: "Cancel", exact: true });

    // Whole, and wide enough to read and tap: at 320 px a shared row once squeezed Cancel to 26 px (R1).
    for (const button of [apply, cancel]) {
        await expect.poll(() => inViewport(page, button)).toBe(true);
        expect((await button.boundingBox()).width).toBeGreaterThanOrEqual(MIN_TARGET);
    }
    await tap(page, cancel);
    await expect(apply).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test("the date picker shows every day with OK and Cancel inside the viewport, and OK fills the field", async ({ page }) => {
    await openCalendar(page);
    await bringIntoView(page, dayNumber(page, 17));
    await tap(page, dayNumber(page, 17));
    const pick = page.getByRole("button", { name: "Pick a date" }).first();
    await bringIntoView(page, pick);
    await tap(page, pick);

    const ok = page.getByRole("button", { name: "OK", exact: true });
    await expect(ok).toBeAttached();
    await expect.poll(() => inViewport(page, ok)).toBe(true);
    await expect.poll(() => inViewport(page, page.getByRole("button", { name: "Cancel", exact: true }).last())).toBe(true);
    // Every day of the month shows: none cut off at the side (the grid needs its full width, so a narrow one is scaled).
    const days = await page.getByRole("button", { name: /\b\d+ December 2026$/ }).evaluateAll((els) =>
        els.map((e) => e.getBoundingClientRect().toJSON()));
    expect(days).toHaveLength(31);
    const { width } = page.viewportSize();
    expect(days.filter((r) => r.left < -0.5 || r.right > width + 0.5)).toEqual([]);
    await tap(page, ok);
    await expect(ok).toHaveCount(0);
    await expect(firstDay(page)).toHaveText(/Thu 17 Dec 2026/);
});
