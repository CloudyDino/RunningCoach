// The production page does not draw Compose yet, so the development preview stands in for the app: it is served
// under the same subpath and the production CSP. Retarget these checks at the production page once it renders.
import { expect, test } from "@playwright/test";
import { expectClean, PREVIEW_URL, waitForCompose, watch } from "./support.mjs";

const BASE = PREVIEW_URL.slice(0, PREVIEW_URL.lastIndexOf("/") + 1);

test.describe("Compose UI under /RunningCoach/ and the production CSP", () => {
    test("loads Wasm, Skiko and the bundled fonts from the subpath and draws", async ({ page }) => {
        const log = await watch(page);
        await page.goto(PREVIEW_URL);
        await waitForCompose(page);
        await page.waitForLoadState("networkidle");

        const fonts = log.requests.filter((url) => url.startsWith(`${BASE}composeResources/`) && url.endsWith(".ttf"));
        expect(fonts.length, "bundled fonts fetched from the subpath").toBeGreaterThanOrEqual(1);
        expect(log.requests.some((url) => url.endsWith("/skiko.wasm"))).toBe(true);
        expectClean(log, BASE);
    });
});
