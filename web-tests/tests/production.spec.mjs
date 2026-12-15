import { readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, test } from "@playwright/test";
import { expectClean, PRODUCTION_URL, waitForCompose, watch } from "./support.mjs";

/** Fetches [url] and checks it is a [size] by [size] PNG, from its header. */
async function expectPng(page, url, size) {
    const response = await page.request.get(url);
    expect(response.status(), url).toBe(200);
    const png = await response.body();
    expect(png.subarray(1, 4).toString("ascii"), url).toBe("PNG");
    expect([png.readUInt32BE(16), png.readUInt32BE(20)], url).toEqual([size, size]);
}

const DIST = fileURLToPath(new URL("../../build/dist/wasmJs/productionExecutable/", import.meta.url));

/** The manifest's `display` as docs/web-app/RELEASE_CHECKS.md decides it for sign-in ("Installed web app and sign-in"). */
function documentedDisplay() {
    const doc = readFileSync(fileURLToPath(new URL("../../docs/web-app/RELEASE_CHECKS.md", import.meta.url)), "utf8");
    const display = doc.match(/The manifest's `display` is `([a-z-]+)`/)?.[1];
    expect(display, "the display documented in RELEASE_CHECKS.md").toBeTruthy();
    return display;
}

test.describe("production distribution under /RunningCoach/", () => {
    test("loads its JavaScript and Wasm from the subpath and runs under the CSP", async ({ page }) => {
        const log = await watch(page);
        await page.goto(PRODUCTION_URL);
        await waitForCompose(page);
        await page.waitForLoadState("networkidle");

        const wasm = log.requests.filter((url) => url.endsWith(".wasm"));
        expect(wasm.length, "Wasm modules requested").toBeGreaterThanOrEqual(1);
        expectClean(log, PRODUCTION_URL);
    });

    test("wraps each animation callback in a fresh function and preserves cancellation", async ({ page }) => {
        await page.addInitScript(() => {
            const nativeRequestAnimationFrame = window.requestAnimationFrame.bind(window);
            window.__engineAnimationFrameCallbacks = [];
            window.requestAnimationFrame = (callback) => {
                window.__engineAnimationFrameCallbacks.push(callback);
                return nativeRequestAnimationFrame(callback);
            };
        });
        await page.goto(PRODUCTION_URL);
        await waitForCompose(page);

        const result = await page.evaluate(async () => {
            let calls = 0;
            const callback = () => { calls += 1; };
            const first = window.requestAnimationFrame(callback);
            const firstEngineCallback = window.__engineAnimationFrameCallbacks.at(-1);
            const second = window.requestAnimationFrame(callback);
            const secondEngineCallback = window.__engineAnimationFrameCallbacks.at(-1);
            window.cancelAnimationFrame(first);
            window.cancelAnimationFrame(second);
            await new Promise((resolve) => window.setTimeout(resolve, 100));
            return {
                firstFresh: firstEngineCallback !== callback,
                secondFresh: secondEngineCallback !== callback,
                distinct: firstEngineCallback !== secondEngineCallback,
                calls,
            };
        });

        expect(result).toEqual({ firstFresh: true, secondFresh: true, distinct: true, calls: 0 });
    });

    test("links its icon relatively", async ({ page }) => {
        await page.goto(PRODUCTION_URL);
        const icon = await page.locator('link[rel="icon"]').evaluate((link) => link.href);
        expect(icon.startsWith(PRODUCTION_URL)).toBe(true);
        expect((await page.request.get(icon)).status()).toBe(200);
    });

    test("links a web app manifest that loads under the CSP, with its fields and icons", async ({ page }) => {
        const log = await watch(page);
        await page.goto(PRODUCTION_URL);
        await waitForCompose(page);
        const href = await page.locator('link[rel="manifest"]').evaluate((link) => link.href);
        expect(href).toBe(new URL("manifest.webmanifest", PRODUCTION_URL).href);
        // Fetched by the page itself, so the policy's manifest-src applies.
        const manifest = await page.evaluate(async (url) => (await fetch(url)).json(), href);
        expect(manifest).toMatchObject({
            name: "RunningCoach",
            short_name: "RunningCoach",
            start_url: "/RunningCoach/",
            scope: "/RunningCoach/",
            display: documentedDisplay(),
            background_color: "#0F0F1A",
            theme_color: "#0F0F1A",
        });
        const want = [["192x192", "any"], ["512x512", "any"], ["512x512", "maskable"]];
        for (const [sizes, purpose] of want) {
            const icon = manifest.icons.find((i) => i.sizes === sizes && i.purpose === purpose);
            expect(icon, `${purpose} ${sizes} icon`).toBeTruthy();
            await expectPng(page, new URL(icon.src, href).href, Number(sizes.split("x")[0]));
        }
        const touch = await page.locator('link[rel="apple-touch-icon"]').evaluate((link) => link.href);
        await expectPng(page, touch, 180);
        // Neither web-app-capable tag, which would open an iOS Home Screen icon standalone whatever the display says.
        await expect(page.locator('meta[name="apple-mobile-web-app-capable"], meta[name="mobile-web-app-capable"]')).toHaveCount(0);
        const colours = await page.locator('meta[name="theme-color"]').evaluateAll((m) => m.map((e) => [e.media, e.content]));
        expect(colours).toEqual([["(prefers-color-scheme: light)", "#FFFFFF"], ["(prefers-color-scheme: dark)", "#0F0F1A"]]);
        expect(log.violations, "CSP violations").toEqual([]);
        expect(log.failures, "failed requests").toEqual([]);
    });

    test("has a strict Content-Security-Policy and no inline script", () => {
        const html = readFileSync(join(DIST, "index.html"), "utf8");
        const policy = html.match(/<meta http-equiv="Content-Security-Policy" content="([^"]+)"/)?.[1];
        expect(policy, "CSP meta tag").toBeTruthy();
        const directives = Object.fromEntries(
            policy.split(";").map((d) => d.trim().split(/\s+/)).map(([name, ...sources]) => [name, sources]),
        );
        expect(directives["default-src"]).toEqual(["'none'"]);
        expect(directives["script-src"]).toEqual(["'self'", "'wasm-unsafe-eval'"]);
        expect(directives["connect-src"]).toEqual(["'self'", "https://intervals.icu"]);
        expect(directives["object-src"]).toEqual(["'none'"]);
        expect(directives["base-uri"]).toEqual(["'none'"]);
        expect(directives["manifest-src"]).toEqual(["'self'"]);
        expect(policy).not.toContain("unsafe-inline");
        expect(policy).not.toMatch(/'unsafe-eval'/);
        expect(html).not.toMatch(/<script(?![^>]*\ssrc=)[^>]*>/);
    });
});
