import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";
import { inViewport } from "./touch.mjs";

test.use({ timezoneId: "UTC" });

for (const viewport of [{ width: 1280, height: 900 }, { width: 390, height: 844 }, { width: 320, height: 700 }]) {
test(`connects a synthetic athlete and shows read-only views at ${viewport.width}px`, async ({ page }) => {
    await page.setViewportSize(viewport);
    // Below 600 px the phone frame shows: a bottom bar, and Settings only from the athlete sheet.
    const phone = viewport.width < 600;
    await page.addInitScript(() => {
        window.__persistenceRequests = 0;
        // WebKit can recreate the storage wrapper, losing an override on the instance.
        Object.defineProperty(Object.getPrototypeOf(navigator.storage), "persist", {
            value: () => { window.__persistenceRequests++; return Promise.resolve(false); },
        });
    });
    const calls = [];
    const today = new Date().toISOString().slice(0, 10);
    await page.route("https://intervals.icu/**", async (route) => {
        const request = route.request();
        const path = new URL(request.url()).pathname;
        calls.push({ method: request.method(), path });
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (request.method() === "OPTIONS") {
            await route.fulfill({ status: 204, headers });
            return;
        }
        let body;
        if (path === "/api/v1/athlete/i900002") {
            body = { id: "i900002", name: "Synthetic Runner", measurement_preference: "meters" };
        } else if (path === "/api/v1/athlete/i900002/training-plan") {
            body = { timezone: "UTC" };
        } else if (path === "/api/v1/athlete/i900002/activities") {
            body = [{ id: "a1", start_date_local: `${today}T07:00:00`, type: "Run", distance: 5000, name: "Synthetic run" }];
        } else if (path === "/api/v1/athlete/i900002/wellness") {
            body = [];
        } else if (path === "/api/v1/athlete/i900002/folders") {
            body = [];
        } else if (path === "/api/v1/athlete/i900002/events") {
            body = [{ id: 1, category: "WORKOUT", start_date_local: `${today}T00:00:00`, name: "Synthetic workout" }];
        } else {
            await route.fulfill({ status: 404, headers, json: { error: "Unexpected synthetic request" } });
            return;
        }
        await route.fulfill({ status: 200, headers, json: body });
    });

    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    const fields = page.getByRole("textbox");
    await fields.nth(0).click({ force: true });
    await page.waitForTimeout(300);
    await page.keyboard.type("synthetic-key-not-real", { delay: 50 });
    await page.getByRole("textbox", { name: /^Your athlete id\b/ }).click({ force: true });
    await page.waitForTimeout(300);
    await page.keyboard.type("i900002", { delay: 50 });
    await page.waitForTimeout(300);
    await page.getByRole("button", { name: "Connect", exact: true }).click({ force: true });
    await expect(page.getByText("Synthetic Runner").first()).toBeVisible();
    expect(await page.evaluate(() => window.__persistenceRequests)).toBe(1);
    await expect(page.getByText("Synthetic run").first()).toBeVisible();
    expect(await page.evaluate(async () => (await indexedDB.databases()).map((db) => db.name))).not.toContain("runningcoach.preferences.i900002");
    if (!phone) await expect(page.getByText("For everyday use, the desktop app is recommended.")).toBeVisible();
    // The suggestions card, analysed read-only before this browser keeps any record, as the desktop's.
    await expect(page.getByText("Suggestions", { exact: true }).last()).toBeVisible();
    await expect(page.getByText("No plan is applied.", { exact: true })).toBeVisible();

    await page.getByRole("tab", { name: "Calendar" }).click({ force: true });
    await expect(page.getByText("Synthetic workout").first()).toBeVisible();
    await expect(page.getByRole("button", { name: "Previous month" })).toBeVisible();
    await page.waitForLoadState("networkidle");
    const loadedRequests = calls.length;
    await page.getByRole("tab", { name: "Dashboard" }).click({ force: true });
    await expect(page.getByText("Synthetic run").first()).toBeVisible();
    await page.getByRole("tab", { name: "Calendar" }).click({ force: true });
    await expect(page.getByText("Synthetic workout").first()).toBeVisible();
    await page.waitForTimeout(500);
    expect(calls.length).toBe(loadedRequests);
    await page.getByRole("button", { name: "Previous month" }).click({ force: true });
    await expect.poll(() => calls.length).toBeGreaterThan(loadedRequests);
    await expect(page.getByRole("button", { name: "Next month" })).toBeVisible();
    await page.waitForLoadState("networkidle");
    const monthRequests = calls.length;
    const refresh = page.getByRole("button", { name: "Refresh" });
    await expect.poll(async () => {
        if (await refresh.isEnabled()) await refresh.click({ force: true });
        return calls.length;
    }).toBeGreaterThan(monthRequests);
    const planTab = page.getByRole("tab", { name: "Plan", exact: true });
    await expect(planTab).toBeEnabled();
    await planTab.dispatchEvent("click");
    await expect(page.getByText(
        "RunningCoach on the web keeps its own record of changes in this browser. Changes made in the desktop app, or before this browser's data was cleared, aren't known here.",
    )).toBeVisible();
    await page.getByRole("tab", { name: "Suggestions", exact: true }).dispatchEvent("click");
    await expect(page.getByText("RunningCoach on the web keeps its own record in this browser; changes made elsewhere aren't known here.")).toBeVisible();
    if (phone) {
        await page.getByRole("button", { name: "Athletes and settings" }).click({ force: true });
        await expect(page.getByRole("button", { name: "Settings", exact: true })).toBeVisible();
        await page.getByRole("button", { name: "Settings", exact: true }).click({ force: true });
        await expect(page.getByText("For everyday use, the desktop app is recommended.")).toBeAttached();
    } else {
        await page.getByRole("tab", { name: "Settings" }).click({ force: true });
    }
    if (viewport.width === 1280) {
        // By mouse at a desktop's size, as in the desktop app; a phone frame or a touch says to press and hold.
        await expect(page.getByText("Add from the Calendar: click a day or drag across days.")).toBeVisible();
        await expect(page.getByText(/New injury and illness reports are shared through intervals\.icu/)).toBeVisible();
        await expect(page.getByRole("tab", { name: "Kilometres", selected: true })).toBeVisible();
        await page.getByRole("tab", { name: "Miles" }).click({ force: true });
        expect(await page.evaluate(() => localStorage.getItem("runningcoach.display.units"))).toBe("MILES");
        await page.getByRole("tab", { name: "Dark" }).click({ force: true });
        expect(await page.evaluate(() => localStorage.getItem("runningcoach.display.theme"))).toBe("DARK");
        await page.reload();
        await expect(page.getByRole("tab", { name: "Settings" })).toBeVisible({ timeout: 30_000 });
        await page.getByRole("tab", { name: "Settings" }).click({ force: true });
        await expect(page.getByRole("tab", { name: "Miles", selected: true })).toBeVisible();
        await expect(page.getByRole("tab", { name: "Dark", selected: true })).toBeVisible();
        // A key replace starts every screen afresh on the new session and stays on Settings.
        await page.getByRole("button", { name: "Replace key" }).click({ force: true });
        await expect(page.getByText("New API key")).toBeVisible();
        await page.waitForTimeout(500);
        const keyField = await page.getByRole("textbox").first().boundingBox();
        await page.mouse.click(keyField.x + 40, keyField.y + keyField.height / 2);
        await page.waitForTimeout(300);
        await page.keyboard.type("synthetic-new-key-not-real", { delay: 20 });
        await page.getByRole("button", { name: "Save key" }).click({ force: true });
        await expect(page.getByText("Key replaced. RunningCoach now uses the new key.")).toBeVisible();
        await expect(page.getByRole("tab", { name: "Settings", selected: true })).toBeVisible();
        // The new session's calendar takes day clicks: one opens the editor to add time off.
        await page.getByRole("tab", { name: "Calendar" }).click({ force: true });
        await expect(page.getByText("Synthetic workout").first()).toBeVisible();
        const free = new Date().getUTCDate() === 15 ? "16" : "15";
        const day = await page.getByText(free, { exact: true }).first().boundingBox();
        await page.mouse.click(day.x + 30, day.y + 35);
        await expect(page.getByText("ADD TO CALENDAR")).toBeVisible();
        await page.getByRole("button", { name: "Cancel", exact: true }).click({ force: true });
        await page.getByRole("tab", { name: "Settings" }).click({ force: true });
        await page.evaluate(async () => {
            await new Promise((resolve, reject) => {
                const request = indexedDB.open("runningcoach.preferences.i900002", 1);
                request.onupgradeneeded = () => request.result.createObjectStore("records");
                request.onerror = () => reject(request.error);
                request.onsuccess = () => {
                    const db = request.result;
                    const tx = db.transaction("records", "readwrite");
                    tx.objectStore("records").put({ version: 2, revision: "synthetic", payload: "synthetic", pending: null }, "preferences");
                    tx.oncomplete = () => { db.close(); resolve(); };
                    tx.onerror = () => reject(tx.error);
                };
            });
        });
    }
    await page.getByRole("button", { name: "Log out" }).click({ force: true });
    await expect(page.getByText(/Keep athletes, plans/)).toBeVisible();
    // On a narrow screen the panel's own button is below the fold of Compose's canvas.
    await page.mouse.move(viewport.width / 2, viewport.height / 2);
    await page.mouse.wheel(0, 300);
    await page.waitForTimeout(500);
    await page.getByRole("button", { name: "Log out" }).last().click({ force: true });
    await expect(page.getByText("Connect intervals.icu")).toBeVisible();
    if (viewport.width === 1280) {
        expect(await page.evaluate(async () => (await indexedDB.databases()).map((db) => db.name))).toContain("runningcoach.preferences.i900002");
        await page.getByRole("textbox").first().click({ force: true });
        await page.waitForTimeout(300);
        await page.keyboard.type("synthetic-key-not-real", { delay: 50 });
        await page.getByRole("button", { name: "Connect", exact: true }).click({ force: true });
        await expect(page.getByText("Synthetic run").first()).toBeVisible();
        await expect(page.getByText("This plan has no complete shared details, so default-based planned figures may differ.")).toBeVisible();
        await page.getByRole("tab", { name: "Settings" }).click({ force: true });
        await page.getByRole("button", { name: "Log out" }).click({ force: true });
        await page.getByText("Remove all local data").click({ force: true });
        await expect(page.getByText(/unfinished-write recovery records and display settings/)).toBeVisible();
        await page.getByRole("button", { name: "Log out" }).last().click({ force: true });
        await expect(page.getByText("Connect intervals.icu")).toBeVisible();
        expect(await page.evaluate(async () => (await indexedDB.databases()).map((db) => db.name))).not.toContain("runningcoach.preferences.i900002");
        // Everything is removed, display settings included: after connecting again they are back to their defaults.
        expect(await page.evaluate(() => [localStorage.getItem("runningcoach.display.units"), localStorage.getItem("runningcoach.display.theme")]))
            .toEqual([null, null]);
        await page.getByRole("textbox").first().click({ force: true });
        await page.waitForTimeout(300);
        await page.keyboard.type("synthetic-key-not-real", { delay: 50 });
        await page.getByRole("textbox", { name: /^Your athlete id\b/ }).click({ force: true });
        await page.waitForTimeout(300);
        await page.keyboard.type("i900002", { delay: 50 });
        await page.waitForTimeout(300);
        await page.getByRole("button", { name: "Connect", exact: true }).click({ force: true });
        await expect(page.getByText("Synthetic run").first()).toBeVisible();
        await page.getByRole("tab", { name: "Settings" }).click({ force: true });
        await expect(page.getByRole("tab", { name: "Kilometres", selected: true })).toBeVisible();
        await expect(page.getByRole("tab", { name: "Match system", selected: true })).toBeVisible();
        await page.getByRole("button", { name: "Log out" }).click({ force: true });
        await expect(page.getByText(/Keep athletes, plans/)).toBeVisible();
        await page.waitForTimeout(300);
        await page.getByRole("button", { name: "Log out" }).last().click({ force: true });
        await expect(page.getByText("Connect intervals.icu")).toBeVisible();
    }
    const privacy = await page.request.get(new URL("privacy.html", PRODUCTION_URL).href);
    expect(privacy.ok()).toBeTruthy();
    expect(await privacy.text()).toContain("privacy policy");
    const privacyLink = page.getByRole("button", { name: "Privacy" });
    if (phone) {
        // On a phone the sign-in page pins nothing: its links end the form's scroll, under Connect.
        await page.mouse.move(viewport.width / 2, viewport.height / 2);
        for (let i = 0; i < 20 && !(await inViewport(page, privacyLink)); i++) {
            await page.mouse.wheel(0, 300);
            await page.waitForTimeout(150);
        }
    }
    const popup = page.waitForEvent("popup");
    await privacyLink.click({ force: true });
    const privacyPage = await popup;
    await expect(privacyPage).toHaveURL(new URL("privacy.html", PRODUCTION_URL).href);
    await expect(privacyPage.getByRole("heading", { name: /privacy policy/i })).toBeVisible();
    expect(await privacyPage.evaluate(() => window.opener)).toBeNull();
    expect(calls.filter(({ method }) => method !== "GET" && method !== "OPTIONS")).toEqual([]);
});
}
