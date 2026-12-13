// The Plan builder and Suggestions on a phone (PLAN phases 5 and 6), by touch at each phone project's size: Create and
// apply in view without scrolling, above the bottom bar; a suggestion's Reject and Apply side by side, whole touch
// targets well apart; the injury report's fields each the full width. Writes go to the synthetic upstream only.
import { expect, test } from "@playwright/test";
import { bringIntoView, inViewport, tap } from "./touch.mjs";
import { openReview, openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });

const MIN_TARGET = 44;
const REPORT_INJURY = "Report injury or illness";
const button = (page, name) => page.getByRole("button", { name, exact: true });
const press = async (page, locator) => {
    await bringIntoView(page, locator);
    await tap(page, locator);
};

/** The top of the bottom bar, or the viewport's foot in a short window, whose tabs are a rail. */
async function barTop(page) {
    const tab = await page.getByRole("tab", { name: "Plan", exact: true }).boundingBox();
    const { width, height } = page.viewportSize();
    return tab.x + tab.width <= width / 4 ? height : tab.y;
}

test("the Plan builder keeps Create only and Create and apply in view, above the bottom bar, without scrolling", async ({ page }) => {
    await syntheticUpstream(page);
    await openSignedIn(page);
    await press(page, page.getByRole("tab", { name: "Plan", exact: true }));
    await press(page, button(page, "Daniels"));
    await press(page, button(page, "Continue"));
    await expect(page.getByText("Maintenance", { exact: true })).toBeAttached({ timeout: 15_000 });

    for (const name of ["Create only", "Create and apply"]) {
        await expect(button(page, name)).toHaveCount(1);
        await expect.poll(() => inViewport(page, button(page, name)), name).toBe(true);
        const box = await button(page, name).boundingBox();
        expect(box.y + box.height, `${name} sits above the tabs`).toBeLessThanOrEqual((await barTop(page)) + 0.5);
        expect(box.height).toBeGreaterThanOrEqual(MIN_TARGET);
    }
    // The form folds: Availability opens from its row.
    await expect(page.getByText("Runs per week and available days")).toHaveCount(0);
    await press(page, page.getByRole("button", { name: /^Availability/ }));
    await expect(page.getByText("Runs per week and available days")).toBeAttached();
});

test("the phone Plan form omits computed starting inputs and projection notice", async ({ page }) => {
    await syntheticUpstream(page);
    await openSignedIn(page);
    await press(page, page.getByRole("tab", { name: "Plan", exact: true }));
    await press(page, button(page, "Daniels"));
    await press(page, button(page, "Continue"));
    await press(page, page.getByText("Maintenance", { exact: true }));

    for (const label of ["Starting fitness", "Fitness (CTL)", "Fatigue (ATL)"]) {
        await expect(page.getByText(label, { exact: true }), `${label} is not shown`).toHaveCount(0);
    }
    await press(page, page.getByRole("button", { name: /^Volume/ }));
    await expect(page.getByText("Starting weekly volume", { exact: true })).toBeAttached();
    await expect(page.getByText("Longest recent run", { exact: true })).toHaveCount(0);
    await expect(page.getByText(/No remaining planned runs are on the calendar/)).toHaveCount(0);
    await expect(page.getByText(/Projected longest recent run/)).toHaveCount(0);
});

test("a suggestion's card ends in Reject and Apply side by side, and the injury report's fields take the width", async ({ page }) => {
    const fake = await syntheticUpstream(page);
    await openSignedIn(page);
    await openReview(page);
    await press(page, page.getByRole("button", { name: /^Apply to/ }));
    await expect(page.getByText(/^Applied to .*calendar\.$/)).toBeAttached({ timeout: 60_000 });
    fake.addAway();
    const writes = fake.writes.length;

    await press(page, page.getByRole("tab", { name: "Suggestions", exact: true }));
    await expect(page.getByText(/Away/).first()).toBeAttached({ timeout: 30_000 });
    await press(page, button(page, "Review").first());
    const apply = button(page, "Apply");
    const reject = button(page, "Reject");
    await expect(apply).toBeAttached({ timeout: 30_000 });
    await bringIntoView(page, apply);
    const [a, r] = [await apply.boundingBox(), await reject.boundingBox()];
    expect(await inViewport(page, reject)).toBe(true);
    expect(Math.abs(a.y - r.y), "one row").toBeLessThan(1);
    expect(a.x - (r.x + r.width), "well apart").toBeGreaterThanOrEqual(12);
    for (const b of [a, r]) expect(Math.min(b.width, b.height)).toBeGreaterThanOrEqual(MIN_TARGET);
    expect(fake.writes.length, "nothing is written before Apply").toBe(writes);

    await press(page, page.getByRole("button", { name: REPORT_INJURY }));
    const { width } = page.viewportSize();
    for (const field of [page.getByRole("textbox").nth(0), page.getByRole("textbox").nth(1)]) {
        await bringIntoView(page, field);
        const box = await field.boundingBox();
        expect(box.width, "the full width of the form").toBeGreaterThan(Math.min(width, 600) * 0.6);
    }
    await press(page, button(page, "Cancel"));
    expect(fake.writes.length).toBe(writes);
});
