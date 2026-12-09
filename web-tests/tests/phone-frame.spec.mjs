// The phone frame (PLAN phase 2), by touch at each phone project's size: a bottom tab bar (a compact rail in a short
// window) switches pages, the athlete avatar opens the sheet that leads to Settings, no footer, the page keeps most of
// the screen, and a tap never leaves a tooltip over it. Reads go to the synthetic upstream only.
import { expect, test } from "@playwright/test";
import { bringIntoView, tap } from "./touch.mjs";
import { openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });

const TABS = ["Dashboard", "Calendar", "Plan", "Suggestions"];
const tab = (page, name) => page.getByRole("tab", { name, exact: true });

async function open(page) {
    await syntheticUpstream(page);
    await openSignedIn(page);
    await expect(page.getByText("Synthetic Runner").first()).toBeAttached({ timeout: 30_000 });
}

/** The tabs' boxes, and whether they form a bar along the bottom or a rail along the left. */
async function navigation(page) {
    const boxes = [];
    for (const name of TABS) boxes.push(await tab(page, name).boundingBox());
    const { width, height } = page.viewportSize();
    const bar = boxes.every((b) => b && b.y + b.height >= height - 2 && b.y >= height / 2);
    const rail = boxes.every((b) => b && b.x + b.width <= width / 4);
    return { boxes, bar, rail };
}

/** Whether the four tabs form a bar along the bottom and a rail along the left now, without waiting for any to show. */
async function frameNow(page) {
    const { width, height } = page.viewportSize();
    let bar = true;
    let rail = true;
    for (const name of TABS) {
        const boxes = await tab(page, name).evaluateAll((els) => els.map((e) => e.getBoundingClientRect().toJSON()));
        const shown = boxes.filter((b) => b.width >= 1 && b.height >= 1);
        bar &&= shown.some((b) => b.bottom >= height - 2 && b.top >= height / 2);
        rail &&= shown.some((b) => b.right <= width / 4);
    }
    return { bar, rail };
}

/** Checks every 100 ms for [ms] that the bottom bar shows and no rail does. */
async function expectFrameFor(page, ms, when) {
    for (let t = 100; t <= ms; t += 100) {
        await page.waitForTimeout(100);
        expect(await frameNow(page), `the bottom bar and no rail ${t} ms ${when}`).toEqual({ bar: true, rail: false });
    }
}

/** The part of the viewport the page has, in CSS px: all of it but the bottom bar or the rail. */
async function contentArea(page) {
    const { width, height } = page.viewportSize();
    const { boxes, bar, rail } = await navigation(page);
    const top = Math.min(...boxes.map((b) => b.y));
    const right = Math.max(...boxes.map((b) => b.x + b.width));
    return { width: rail ? width - right : width, height: bar ? top : height };
}

test("four tabs, at the bottom (or in a rail when the window is short), switch the page", async ({ page }) => {
    await open(page);
    const { boxes, bar, rail } = await navigation(page);
    const short = page.viewportSize().height < 480;
    expect(short ? rail : bar, `tabs ${JSON.stringify(boxes)}`).toBe(true);
    await expect(tab(page, "Settings")).toHaveCount(0);
    if (bar) for (const b of boxes) expect(b.height).toBeGreaterThanOrEqual(56);
    await expect(tab(page, "Dashboard")).toHaveAttribute("aria-selected", "true");

    await tap(page, tab(page, "Calendar"));
    await expect(page.getByText("December 2026")).toBeAttached({ timeout: 30_000 });
    await expect(tab(page, "Calendar")).toHaveAttribute("aria-selected", "true");
    await tap(page, tab(page, "Plan"));
    await expect(page.getByRole("button", { name: "Reload athlete data" })).toBeAttached({ timeout: 30_000 });
    await tap(page, tab(page, "Dashboard"));
    await expect(page.getByText("Dashboard", { exact: true }).first()).toBeAttached();
});

test("the avatar opens the athlete sheet, with the footer's links and the connection, and leads to Settings", async ({ page }) => {
    await open(page);
    await tap(page, page.getByRole("button", { name: "Athletes and settings" }));
    for (const name of ["Settings", "Time off", "Download desktop app", "Privacy"]) {
        await expect(page.getByRole("button", { name, exact: true })).toBeVisible();
    }
    await expect(page.getByText("Connected to intervals.icu")).toBeVisible();
    // The athlete by name, read from intervals.icu as the desktop app does, though the saved sign-in holds only the id.
    await expect(page.getByRole("button", { name: /Synthetic Runner/ }).last()).toBeVisible();
    await expect(page.getByText("i900001", { exact: true })).toHaveCount(0);

    await tap(page, page.getByRole("button", { name: "Settings", exact: true }));
    await expect(page.getByText("Time off and injuries")).toBeAttached({ timeout: 30_000 });
    await expect(page.getByRole("button", { name: "Privacy", exact: true })).toHaveCount(0);
});

test("no footer: Download desktop app and Privacy are only in the athlete sheet", async ({ page }) => {
    await open(page);
    for (const name of TABS) {
        await tap(page, tab(page, name));
        await page.waitForTimeout(500);
        await expect(page.getByRole("button", { name: "Download desktop app" })).toHaveCount(0);
        await expect(page.getByRole("button", { name: "Privacy" })).toHaveCount(0);
        await expect(page.getByText("For everyday use, the desktop app is recommended.")).toHaveCount(0);
    }
});

test("the page keeps at least 85% of a 320 by 568 screen", async ({ page }) => {
    const { width, height } = page.viewportSize();
    test.skip(width !== 320 || height !== 568, "for the 320 by 568 project");
    await open(page);
    const area = await contentArea(page);
    expect(area.width * area.height).toBeGreaterThanOrEqual(0.85 * width * height);
});

test("held sideways, the page shows at least 300 px of its height", async ({ page }) => {
    test.skip(page.viewportSize().height >= 480, "for the short (landscape) project");
    await open(page);
    const area = await contentArea(page);
    expect(area.height).toBeGreaterThanOrEqual(300);
    // The rail's last tab is reachable, never clipped (G2).
    const last = await tab(page, "Suggestions").boundingBox();
    expect(last.y + last.height).toBeLessThanOrEqual(page.viewportSize().height);
});

test("a tap leaves no tooltip over the page", async ({ page }) => {
    await open(page);
    await tap(page, tab(page, "Calendar"));
    await expect(page.getByText("December 2026")).toBeAttached({ timeout: 30_000 });
    for (const name of ["Next month", "Previous month", "Refresh"]) {
        await tap(page, page.getByRole("button", { name, exact: true }));
        await page.waitForTimeout(1200);
        // A tooltip's bubble is text; the buttons carry their names as labels, not text.
        await expect(page.getByText(name, { exact: true })).toHaveCount(0);
    }
});

// As Android does with `interactive-widget=resizes-content`, the keyboard makes the page itself shorter while it is up:
// 740 px tall to 380, below a short window's 480. Upright at 360 px wide, and at 540, as an unfolded phone, wider than
// the shortened window is tall.
for (const width of [360, 540]) {
    test(`the on-screen keyboard shortening an upright ${width} px window keeps its frame and the field's focus`, async ({ page }) => {
        await page.setViewportSize({ width, height: 740 });
        await open(page);
        await expect.poll(async () => (await navigation(page)).bar, "the bottom bar to start with").toBe(true);
        await tap(page, tab(page, "Plan"));
        const daniels = page.getByRole("button", { name: "Daniels", exact: true });
        await bringIntoView(page, daniels);
        await tap(page, daniels);
        await tap(page, page.getByRole("button", { name: "Continue", exact: true }));
        const field = page.getByRole("textbox").first();
        await expect(field).toBeAttached({ timeout: 15_000 });
        await bringIntoView(page, field);
        await tap(page, field);
        await page.keyboard.type("Z");
        await expect(field).toHaveText(/Z/);

        await page.setViewportSize({ width, height: 380 });
        await page.waitForTimeout(1500);
        // The bar gives way while typing, as on any phone; a short window would have put the rail in its place.
        for (const name of TABS) {
            const boxes = await tab(page, name).evaluateAll((els) => els.map((e) => e.getBoundingClientRect().toJSON()));
            expect(boxes.filter((b) => b.width >= 1 && b.height >= 1), `${name}: ${JSON.stringify(boxes)}`).toEqual([]);
        }
        await page.keyboard.type("Y");
        await expect(field, "the field kept its focus").toHaveText(/ZY/);

        // The field lets go while the keyboard is still up: focus moves on to the control before it (within Compose's
        // shadow root, which no window listener hears), then the page loses it too, and the keyboard starts to slide
        // away. The bar is back, and no rail ever shows.
        await page.keyboard.press("Shift+Tab");
        await page.evaluate(() => {
            let a = document.activeElement;
            while (a?.shadowRoot?.activeElement) a = a.shadowRoot.activeElement;
            a?.blur();
        });
        await page.setViewportSize({ width, height: 430 });
        await expect.poll(() => frameNow(page), "the bottom bar back after the field let go").toEqual({ bar: true, rail: false });
        await expectFrameFor(page, 400, "while the keyboard slides away");
        // Held only for a while: a window that stays this short and is wider than tall is a short one after all.
        if (width > 430) await expect.poll(async () => (await frameNow(page)).rail, { timeout: 5_000 }).toBe(true);
        await page.setViewportSize({ width, height: 740 });
        await expect.poll(() => frameNow(page), "the bottom bar once the keyboard is gone").toEqual({ bar: true, rail: false });
    });
}
