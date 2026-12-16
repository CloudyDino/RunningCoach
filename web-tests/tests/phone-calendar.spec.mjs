// The phone Calendar (PLAN phase 4), by touch at each phone project's size: the month as an agenda of days with no
// month grid, a workout's detail in a bottom sheet with Move to… and Delete, and Move to… through the date picker to
// the checked move, which the synthetic upstream would record but never receives; a plan made here but not applied
// moves its workouts in its folder.
import { expect, test } from "@playwright/test";
import { bringIntoView, centre, inViewport, longPressDrag, swipe, tap } from "./touch.mjs";
import { waitForCompose } from "./support.mjs";
import { addForeignPlan, date, openSignedIn, syntheticUpstream } from "./upstream.mjs";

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

/** A button by its exact name. */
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

test("a tap on the sheet's text or space keeps the checked move open; a tap on the scrim declines it, writing nothing", async ({ page }) => {
    const fake = await openCalendar(page);
    await openLooseRun(page);
    // The sheet is not one button holding its text: only its own controls are.
    await expect(page.getByRole("button", { name: /Loose run/ }).filter({ hasText: "Move to…" })).toHaveCount(0);
    await tap(page, button(page, "Move to…"));
    await tap(page, page.getByRole("button", { name: /\b12 December 2026$/ }));
    await tap(page, button(page, "OK"));
    const preview = page.getByText("Loose run: Fri 11 Dec → Sat 12 Dec");
    await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });

    // The move's line, the sheet's heading and the empty space just after each, inside the sheet.
    const { width } = page.viewportSize();
    for (const text of [preview, page.getByText("FRI 11 DEC · WORKOUT")]) {
        await bringIntoView(page, text);
        await tap(page, text);
        const box = await text.boundingBox();
        await page.touchscreen.tap(box.x + box.width + 6, box.y + box.height / 2);
        await page.waitForTimeout(300);
    }
    await expect(preview).toBeAttached();
    await expect(button(page, "Save")).toBeEnabled();

    // Above the sheet, the scrim: a tap there closes the check first, sending nothing.
    await page.touchscreen.tap(width / 2, 8);
    await expect(button(page, "Save")).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test("a tap on the time-off editor's labels or between its fields keeps its input", async ({ page }) => {
    await openCalendar(page);
    const day = page.getByText("17", { exact: true }).first();
    await bringIntoView(page, day);
    await tap(page, day);
    await expect(page.getByText("ADD TO CALENDAR")).toBeAttached();
    for (const text of [page.getByText("ADD TO CALENDAR"), page.getByText("First day", { exact: true })]) {
        await bringIntoView(page, text);
        await tap(page, text);
        const box = await text.boundingBox();
        // Just below the label, between it and its field.
        await page.touchscreen.tap(box.x + box.width / 2, box.y + box.height + 2);
        await page.waitForTimeout(300);
    }
    await expect(page.getByText("ADD TO CALENDAR")).toBeAttached();
    await expect(page.getByRole("textbox").nth(0)).toHaveText(/Thu 17 Dec 2026/);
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
    await page.waitForTimeout(300);
    const source = await centre(planRun(page));
    const destination = await centre(page.getByText("11", { exact: true }).first());
    await longPressDrag(page, source, destination);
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

// A plan made here but not applied is edited in its folder (as on the desktop): its workout's sheet moves it, with no
// Delete, and nothing reaches the calendar's events or the applied plan.
test("a workout of a picked plan that isn't applied moves through its sheet, with no Delete", async ({ page }) => {
    test.setTimeout(180_000);
    const fake = await syntheticUpstream(page);
    await openSignedIn(page);
    const press = async (locator) => {
        await bringIntoView(page, locator);
        await tap(page, locator);
    };
    await press(page.getByRole("tab", { name: "Plan", exact: true }));
    await press(page.getByRole("button", { name: "Daniels" }));
    await press(page.getByRole("button", { name: "Continue" }));
    await expect(page.getByText("Maintenance", { exact: true })).toBeAttached({ timeout: 15_000 });
    await press(page.getByText("Maintenance", { exact: true }));
    await expect(button(page, "Create only")).toBeEnabled({ timeout: 30_000 });
    await press(button(page, "Create only"));
    await expect(page.getByText(/Created the plan folder with \d+ workouts/)).toBeAttached({ timeout: 60_000 });

    // A planned workout with a free day after it, named apart from the rest.
    const folder = fake.folders.find((f) => f.id !== 3001);
    const planned = fake.workouts.filter((w) => w.folder_id === folder.id);
    const days = new Set(planned.map((w) => w.day));
    const moving = planned.find((w) => w.day >= 4 && !days.has(w.day + 1));
    moving.name = "Moving run";
    const from = moving.day;
    const target = new Date(`${folder.start_date_local.slice(0, 10)}T00:00:00Z`);
    target.setUTCDate(target.getUTCDate() + from + 1);
    const written = fake.writes.length;

    await page.reload();
    await waitForCompose(page);
    await press(page.getByRole("tab", { name: "Calendar", exact: true }));
    await expect(page.getByText("December 2026").first()).toBeAttached({ timeout: 30_000 });
    // The plan picker heads the page, above the agenda, which opens on today's week once the month is read (and may
    // again as reads finish): back up for it. A drag outside the open menu would close it, so its item is tapped where
    // it shows.
    await expect(page.getByRole("button", { name: /^Easy 8 km,/ })).toBeAttached({ timeout: 30_000 });
    const picker = page.getByRole("button", { name: /^Plan / }).first();
    const item = button(page, `${folder.name} · Daniels`);
    const { width, height } = page.viewportSize();
    await expect(async () => {
        for (let i = 0; i < 8 && !(await inViewport(page, picker)); i++) {
            await swipe(page, { x: width - 16, y: height * 0.4 }, { x: width - 16, y: height * 0.8 });
        }
        await tap(page, picker);
        await expect.poll(() => inViewport(page, item), { timeout: 2_000 }).toBe(true);
    }).toPass({ timeout: 45_000 });
    await tap(page, item);
    const run = page.getByRole("button", { name: /^Moving run,/ });
    const month = new Intl.DateTimeFormat("en-GB", { month: "long", year: "numeric", timeZone: "UTC" }).format(target);
    if (month !== "December 2026") await press(button(page, "Next month"));
    await expect(run).toBeAttached({ timeout: 30_000 });
    await press(run);

    await expect(button(page, "Move to…")).toBeEnabled({ timeout: 30_000 });
    await expect.poll(() => inViewport(page, button(page, "Move to…"))).toBe(true);
    await expect(button(page, "Delete workout")).toHaveCount(0);
    await press(button(page, "Move to…"));
    const day = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "long", year: "numeric", timeZone: "UTC" }).format(target);
    // Held sideways the picker is cut short and scrolls within its dialog, above OK.
    const pick = page.getByRole("button", { name: new RegExp(`\\b${day}$`) });
    const ok = button(page, "OK");
    await expect(ok).toBeAttached();
    for (let i = 0; i < 6; i++) {
        const [d, o] = [await pick.boundingBox(), await ok.boundingBox()];
        if (d.y >= 0 && d.y + d.height <= o.y) break;
        await swipe(page, { x: d.x + d.width / 2, y: o.y - 30 }, { x: d.x + d.width / 2, y: o.y - 130 });
    }
    await tap(page, pick);
    await tap(page, ok);
    await expect.poll(async () => (await page.getByRole("checkbox").count()) + (await button(page, "Save").count()), { timeout: 30_000 })
        .toBeGreaterThan(0);
    // A move against the plan's rules is saved only with the deviation accepted, and why.
    if (await page.getByRole("checkbox").count()) {
        await press(page.getByRole("checkbox"));
        await press(page.getByRole("textbox").last());
        await page.keyboard.type("Synthetic test move");
    }
    await expect(button(page, "Save")).toBeEnabled({ timeout: 30_000 });
    expect(fake.writes.length, "nothing is written before Save").toBe(written);
    await press(button(page, "Save"));
    await expect(page.getByText("Moved and verified.", { exact: true })).toBeAttached({ timeout: 60_000 });

    const writes = fake.writes.slice(written);
    expect(writes.filter((w) => w.method === "PUT" && w.path === `/workouts/${moving.id}` && w.body.day === from + 1)).toHaveLength(1);
    expect(writes.filter((w) => w.path.startsWith("/events") || w.path === "/training-plan")).toEqual([]);
});

// As on the desktop, a picked plan this browser has no record of opens its workout's sheet with Move to… refused for
// want of the plan's method, and no Delete, never a failed check.
test("a workout of a picked plan this browser has no record of opens with its move refused", async ({ page }) => {
    test.setTimeout(180_000);
    const fake = await syntheticUpstream(page);
    const foreign = addForeignPlan(fake);
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).tap({ force: true });
    await expect(page.getByRole("button", { name: /^Easy 8 km,/ })).toBeAttached({ timeout: 30_000 });
    const picker = page.getByRole("button", { name: /^Plan / }).first();
    const item = button(page, foreign.folder);
    const { width, height } = page.viewportSize();
    // The agenda brings today's week into view once the month is read, which can leave the picker under the pinned month
    // header: each try swipes back to the agenda's top first, and a menu slow to open is waited for, not tapped shut.
    await expect.poll(() => inViewport(page, page.getByText("7–13 DEC")), { timeout: 30_000 }).toBe(true);
    await expect(async () => {
        if (!(await item.count())) {
            for (let i = 0; i < 3; i++) await swipe(page, { x: width - 16, y: height * 0.4 }, { x: width - 16, y: height * 0.8 });
            await page.waitForTimeout(300);
            await tap(page, picker);
        }
        await expect.poll(() => inViewport(page, item), { timeout: 5_000 }).toBe(true);
    }).toPass({ timeout: 60_000 });
    await tap(page, item);
    const run = page.getByRole("button", { name: new RegExp(`^${foreign.workout},`) });
    await expect(run).toBeAttached({ timeout: 30_000 });
    await bringIntoView(page, run);
    await tap(page, run);

    await expect(page.getByText("Choose this plan's method to move its workouts.", { exact: true })).toBeAttached({ timeout: 30_000 });
    await expect(page.getByText(/Could not check or save this change/)).toHaveCount(0);
    await expect(button(page, "Delete workout")).toHaveCount(0);
    expect(fake.writes).toEqual([]);
});

test.describe("on a tablet by touch", () => {
    test.use({ viewport: { width: 768, height: 1024 } });

    test("the month grid lifts a plan chip by a long press and drops it into the checked move", async ({ page }, testInfo) => {
        test.skip(testInfo.project.name !== "phone", "real touch input (Chromium) at a tablet's size, once");
        const fake = await openPlanCalendar(page);
        // The grid, not the agenda: weekday heads once each.
        await expect(page.getByText("MON", { exact: true })).toHaveCount(1);
        const chip = page.getByRole("button", { name: /^Easy 8 km,/ });
        await longPressDrag(page, await centre(chip), await centre(page.getByText("11", { exact: true }).first()));
        await startPlanRecord(page);

        await expect(page.getByText("Easy 8 km: Wed 9 Dec → Fri 11 Dec")).toBeAttached({ timeout: 30_000 });
        await expect(button(page, "Save")).toBeEnabled({ timeout: 15_000 });
        await tap(page, button(page, "Cancel"));
        expect(fake.writes).toEqual([]);
    });
});
