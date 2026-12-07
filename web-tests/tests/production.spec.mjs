import { readFileSync } from "node:fs";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { expect, test } from "@playwright/test";
import { expectClean, PRODUCTION_URL, watch } from "./support.mjs";

const DIST = fileURLToPath(new URL("../../build/dist/wasmJs/productionExecutable/", import.meta.url));

test.describe("production distribution under /RunningCoach/", () => {
    test("loads its JavaScript and Wasm from the subpath and runs under the CSP", async ({ page }) => {
        const log = await watch(page);
        const started = page.waitForEvent("console", (m) => m.text() === "RunningCoach web is under development.");
        await page.goto(PRODUCTION_URL);
        await started;
        await page.waitForLoadState("networkidle");

        const wasm = log.requests.filter((url) => url.endsWith(".wasm"));
        expect(wasm.length, "Wasm modules requested").toBeGreaterThanOrEqual(1);
        expectClean(log, PRODUCTION_URL);
    });

    test("links its icon relatively", async ({ page }) => {
        await page.goto(PRODUCTION_URL);
        const icon = await page.locator('link[rel="icon"]').evaluate((link) => link.href);
        expect(icon.startsWith(PRODUCTION_URL)).toBe(true);
        expect((await page.request.get(icon)).status()).toBe(200);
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
        expect(policy).not.toContain("unsafe-inline");
        expect(policy).not.toMatch(/'unsafe-eval'/);
        expect(html).not.toMatch(/<script(?![^>]*\ssrc=)[^>]*>/);
    });
});
