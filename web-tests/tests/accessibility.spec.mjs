// Accessibility: Compose 1.13 for web mirrors its semantics tree into hidden, absolutely positioned DOM nodes
// (`#cmp_a11y_root` in the canvas host's shadow root) that assistive technology reads. axe-core audits that mirror.
// Violations already known are listed below with their cause; any other rule failing is a regression. When a known
// gap is fixed, the test notes it so the entry can be removed. See docs/web-app/RELEASE_CHECKS.md.
import { AxeBuilder } from "@axe-core/playwright";
import { expect, test } from "@playwright/test";
import { PREVIEW_URL, waitForCompose } from "./support.mjs";

const KNOWN_GAPS = {
    // Compose's web mirror (framework):
    "aria-roles": "the canvas carries role=generic, which is not allowed on a focusable element",
    "aria-required-attr": "radio buttons are mirrored with aria-selected instead of aria-checked",
    "aria-allowed-attr":
        "radio buttons use aria-selected; scroll containers get aria-orientation without a role; a selected button (a calendar " +
        "chip, span bar or agenda row) gets aria-selected, which screen readers ignore there, so its label also says \"selected\"",
    "aria-required-parent": "tabs are not wrapped in a tablist; Compose has no tablist role",
    "scrollable-region-focusable": "mirrored scroll containers are not keyboard focusable",
    // RunningCoach page and UI (app):
    region: "the preview's Compose container is not inside a landmark such as <main>",
    "landmark-one-main": "the preview page has no <main>; the app's index.html should put the Compose container in one",
};

test("the Compose accessibility tree has no new axe violations", async ({ page }, testInfo) => {
    await page.setViewportSize({ width: 1280, height: 900 });
    await page.goto(PREVIEW_URL);
    await waitForCompose(page);

    const { violations } = await new AxeBuilder({ page }).analyze();
    await testInfo.attach("axe-violations.json", { body: JSON.stringify(violations, null, 2), contentType: "application/json" });
    await testInfo.attach("aria-snapshot.yml", { body: await page.locator("body").ariaSnapshot(), contentType: "text/yaml" });

    const found = violations.map((v) => v.id);
    for (const id of found.filter((id) => id in KNOWN_GAPS)) {
        testInfo.annotations.push({ type: "known gap", description: `${id}: ${KNOWN_GAPS[id]}` });
    }
    for (const id of Object.keys(KNOWN_GAPS).filter((id) => !found.includes(id))) {
        testInfo.annotations.push({ type: "gap no longer found", description: `${id}: remove it from KNOWN_GAPS` });
    }
    const unexpected = violations
        .filter((v) => !(v.id in KNOWN_GAPS))
        .map((v) => `${v.id} (${v.impact}): ${v.help}; ${v.nodes.map((n) => n.html.slice(0, 80)).join(" | ")}`);
    expect(unexpected, "new accessibility violations").toEqual([]);
});

test("controls are exposed with roles and names", async ({ page }) => {
    await page.goto(PREVIEW_URL);
    await waitForCompose(page);
    expect(await page.locator("html").getAttribute("lang")).toBe("en");
    for (const role of ["button", "tab", "textbox", "radio", "heading"]) {
        expect(await page.getByRole(role).count(), `${role} nodes in the accessibility tree`).toBeGreaterThan(0);
    }
    const unnamed = await page.getByRole("button").evaluateAll((els) => els.filter((e) => !(e.getAttribute("aria-label") || e.textContent.trim())).length);
    expect(unnamed, "buttons without an accessible name").toBe(0);
    // A field is named by its label (with its help or error), never by its placeholder.
    await expect(page.getByRole("textbox", { name: "Plan name", exact: true })).toBeAttached();
    await expect(page.getByRole("textbox", { name: "Goal time, h:mm:ss", exact: true })).toBeAttached();
    await expect(page.getByRole("heading", { name: "UI preview", exact: true })).toBeAttached();
    await expect(page.getByRole("heading", { level: 1 })).toHaveText("RunningCoach UI preview");
});
