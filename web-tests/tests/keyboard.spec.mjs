// Keyboard: Compose keeps DOM focus on its canvas and draws focus itself, so these checks look at what it draws and
// at its accessibility tree rather than at document.activeElement.
import { expect, test } from "@playwright/test";
import { commandModifier, PREVIEW_URL, waitForCompose } from "./support.mjs";

/** A screenshot with anything that animates on its own (spinners, progress) masked out. */
function still(page) {
    return page.screenshot({ mask: [page.getByRole("progressbar")], animations: "disabled" });
}

/**
 * Waits for a frame that differs from [before] (if given) and then for the drawing to stop changing, so focus and
 * hover transitions have finished. Returns that frame.
 */
async function settled(page, before) {
    let previous = await still(page);
    for (let i = 0; i < 30; i++) {
        await page.waitForTimeout(100);
        const frame = await still(page);
        if (frame.equals(previous) && !(before && frame.equals(before))) return frame;
        previous = frame;
    }
    throw new Error(before ? "Nothing changed on screen" : "The page kept changing for three seconds");
}

test.describe("keyboard", () => {
    test.beforeEach(async ({ page }) => {
        await page.setViewportSize({ width: 1280, height: 900 });
        await page.goto(PREVIEW_URL);
        await waitForCompose(page);
    });

    test("Tab and Shift+Tab move a visible focus indicator", async ({ page }) => {
        // Until the canvas has DOM focus, the first Tab only moves focus into it.
        await page.locator("canvas").focus();
        const start = await settled(page);

        await page.keyboard.press("Tab");
        const first = await settled(page, start);
        await page.keyboard.press("Tab");
        const second = await settled(page, first);
        await page.keyboard.press("Shift+Tab");
        expect((await settled(page, second)).equals(first), "Shift+Tab returns focus to where the first Tab put it").toBe(true);

        const focused = await page.evaluate(() => {
            let element = document.activeElement;
            while (element?.shadowRoot?.activeElement) element = element.shadowRoot.activeElement;
            return element?.tagName;
        });
        expect(focused, "DOM focus stays on the Compose canvas").toBe("CANVAS");
    });

    test("the shortcut list opens with the command key and closes with Escape", async ({ page }) => {
        const entry = page.getByText("Show or hide this list");
        await expect(entry).toHaveCount(0);
        await page.locator("canvas").focus();
        await page.keyboard.press(`${await commandModifier(page)}+Slash`);
        await expect(entry).toHaveCount(1);
        await page.keyboard.press("Escape");
        await expect(entry).toHaveCount(0);
    });
});
