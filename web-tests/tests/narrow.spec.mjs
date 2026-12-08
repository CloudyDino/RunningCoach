// Narrow screens: phone and tablet widths. Screenshots are attached to the report for review; the assertions catch
// page-level horizontal scrolling and controls laid out beyond the viewport, which a canvas would silently clip.
import { expect, test } from "@playwright/test";
import { PREVIEW_URL, waitForCompose } from "./support.mjs";
import { openSignedIn, syntheticUpstream } from "./upstream.mjs";

const VIEWPORTS = [
    { name: "phone-320", width: 320, height: 640 },
    { name: "phone-375", width: 375, height: 812 },
    { name: "tablet-768", width: 768, height: 1024 },
];

const CONTROLS = ["button", "tab", "textbox", "radio", "checkbox", "link", "combobox"];

for (const viewport of VIEWPORTS) {
    test(`fits a ${viewport.width}px-wide screen`, async ({ page }, testInfo) => {
        await page.setViewportSize({ width: viewport.width, height: viewport.height });
        await page.goto(PREVIEW_URL);
        await waitForCompose(page);

        await testInfo.attach(`${viewport.name}.png`, { body: await page.screenshot(), contentType: "image/png" });

        const scroll = await page.evaluate(() => document.documentElement.scrollWidth);
        expect(scroll, "page scroll width").toBeLessThanOrEqual(viewport.width);
        const outside = [];
        for (const role of CONTROLS) {
            const boxes = await page.getByRole(role).evaluateAll((els) =>
                els.map((e) => ({ name: e.getAttribute("aria-label") || e.textContent.trim().slice(0, 40), rect: e.getBoundingClientRect().toJSON() })),
            );
            for (const { name, rect } of boxes) {
                if (rect.width > 0 && (rect.left < 0 || rect.right > viewport.width + 0.5)) outside.push(`${role} "${name}"`);
            }
        }
        expect(outside, "controls laid out beyond the viewport").toEqual([]);
    });
}

// A tablet is no phone (PLAN phase 4): its Calendar keeps the month grid, with week strips, and lists no agenda.
test("a 768 px tablet keeps the Calendar's month grid", async ({ page }) => {
    await page.setViewportSize({ width: 768, height: 1024 });
    await syntheticUpstream(page);
    await openSignedIn(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    await expect(page.getByText("December 2026").first()).toBeAttached({ timeout: 30_000 });

    await expect(page.getByText("7 DEC", { exact: true })).toBeAttached({ timeout: 30_000 });
    await expect(page.getByText("MON", { exact: true })).toHaveCount(1);
    await expect(page.getByText("7–13 DEC")).toHaveCount(0);
});
