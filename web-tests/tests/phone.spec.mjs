// Phone harness: each main screen at the project's phone size, by touch. It reports every control under the 44 px
// touch-target minimum against a per-project allow-list (tests/phone-targets/<project>.json), failing only on new ones,
// and fails on any control laid out but clipped: under 1 px wide or tall, or partly beyond the viewport's sides.
// Compose draws on a canvas, so controls are read from the accessibility DOM it exports. Regenerate the allow-lists with
// UPDATE_PHONE_TARGETS=1 when targets are fixed; they may only shrink, and are empty since the phone Calendar became an
// agenda (PLAN phase 4).
import { expect, test } from "@playwright/test";
import fs from "node:fs";
import path from "node:path";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";
import { tap } from "./touch.mjs";
import { openReview, openSignedIn, syntheticUpstream } from "./upstream.mjs";

test.use({ timezoneId: "UTC" });
// Each project writes its own allow-list, one screen after another.
if (process.env.UPDATE_PHONE_TARGETS) test.describe.configure({ mode: "serial" });

const MIN_TARGET = 44;
const CONTROLS = ["button", "tab", "textbox", "radio", "checkbox", "link", "combobox", "switch", "slider"];

/** Every control in the accessibility DOM with its role, name and box in CSS px. */
async function controls(page) {
    const found = [];
    for (const role of CONTROLS) {
        const boxes = await page.getByRole(role).evaluateAll((els) =>
            els.map((e) => ({ name: (e.getAttribute("aria-label") || e.textContent || "").replace(/\s+/g, " ").trim().slice(0, 60), rect: e.getBoundingClientRect().toJSON() })),
        );
        found.push(...boxes.map((b) => ({ role, ...b })));
    }
    return found;
}

/** Controls drawn but cut: under 1 px across one way while the other has size, or partly beyond the left or right edge. */
async function clippedControls(page) {
    const width = page.viewportSize().width;
    return (await controls(page))
        .filter(({ rect }) => {
            const thin = (rect.width < 1 && rect.height >= 1) || (rect.height < 1 && rect.width >= 1);
            const sideways = rect.width >= 1 && rect.height >= 1 && (rect.left < -0.5 || rect.right > width + 0.5);
            return thin || sideways;
        })
        .map(({ role, name, rect }) => `${role} "${name}" ${Math.round(rect.width)}×${Math.round(rect.height)} at ${Math.round(rect.left)},${Math.round(rect.top)}`);
}

/** Controls drawn under the touch-target minimum either way, as "role name". */
async function smallTargets(page) {
    return [...new Set((await controls(page))
        .filter(({ rect }) => rect.width >= 1 && rect.height >= 1 && Math.min(rect.width, rect.height) < MIN_TARGET)
        .map(({ role, name }) => `${role} ${name}`))].sort();
}

const SCREENS = {
    "sign-in": async (page) => {
        await page.goto(PRODUCTION_URL);
        await waitForCompose(page);
        await expect(page.getByRole("button", { name: "Connect", exact: true })).toBeAttached();
    },
    dashboard: async (page) => {
        await openSignedIn(page);
        await expect(page.getByText("Synthetic Runner").first()).toBeAttached({ timeout: 30_000 });
    },
    calendar: async (page) => {
        await openSignedIn(page);
        await page.getByRole("tab", { name: "Calendar", exact: true }).tap({ force: true });
        await expect(page.getByText("December 2026")).toBeAttached({ timeout: 30_000 });
    },
    plan: async (page) => {
        await openSignedIn(page);
        await page.getByRole("tab", { name: "Plan", exact: true }).tap({ force: true });
        await expect(page.getByRole("button", { name: "Reload athlete data" })).toBeAttached({ timeout: 30_000 });
        await expect(page.getByRole("button", { name: "Continue" })).toBeAttached({ timeout: 30_000 });
    },
    suggestions: async (page) => {
        await openSignedIn(page);
        await page.getByRole("tab", { name: "Suggestions", exact: true }).tap({ force: true });
        await expect(page.getByRole("button", { name: "Analyse again" })).toBeAttached({ timeout: 30_000 });
    },
    "review sheet": async (page) => {
        await openSignedIn(page);
        await openReview(page);
    },
    "athlete sheet": async (page) => {
        await openSignedIn(page);
        await tap(page, page.getByRole("button", { name: "Athletes and settings" }));
        await expect(page.getByRole("button", { name: "Privacy", exact: true })).toBeAttached({ timeout: 30_000 });
    },
    // A phone reaches Settings only from the athlete sheet.
    settings: async (page) => {
        await openSignedIn(page);
        await tap(page, page.getByRole("button", { name: "Athletes and settings" }));
        await tap(page, page.getByRole("button", { name: "Settings", exact: true }));
        await expect(page.getByText("Time off and injuries")).toBeAttached({ timeout: 30_000 });
    },
};

const baselineFile = (project) => path.join(import.meta.dirname, "phone-targets", `${project}.json`);

for (const [screen, open] of Object.entries(SCREENS)) {
    test(`${screen}: no clipped control, and no touch target under ${MIN_TARGET} px beyond the allow-list`, async ({ page }, testInfo) => {
        await syntheticUpstream(page);
        await open(page);
        // Let reads settle and the layout finish.
        await page.waitForTimeout(1500);
        await testInfo.attach(`${screen}.png`, { body: await page.screenshot(), contentType: "image/png" });

        const small = await smallTargets(page);
        const file = baselineFile(testInfo.project.name);
        const baseline = fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, "utf8")) : {};
        if (process.env.UPDATE_PHONE_TARGETS) {
            // Projects run in parallel, so each writes its own file; screens of one project run in one file in order.
            const current = fs.existsSync(file) ? JSON.parse(fs.readFileSync(file, "utf8")) : {};
            fs.mkdirSync(path.dirname(file), { recursive: true });
            fs.writeFileSync(file, JSON.stringify({ ...current, [screen]: small }, null, 2) + "\n");
        }
        const allowed = new Set(baseline[screen] ?? []);
        await testInfo.attach(`${screen}-small-targets.json`, {
            body: JSON.stringify({ count: small.length, fixed: [...allowed].filter((t) => !small.includes(t)), small }, null, 2),
            contentType: "application/json",
        });
        if (!process.env.UPDATE_PHONE_TARGETS) {
            expect(small.filter((t) => !allowed.has(t)), `new targets under ${MIN_TARGET} px`).toEqual([]);
        }

        expect(await clippedControls(page), "controls clipped by their layout or the viewport").toEqual([]);
    });
}
