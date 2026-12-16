import { expect, test } from "@playwright/test";
import { PRODUCTION_URL, waitForCompose } from "./support.mjs";

test.use({ timezoneId: "UTC", viewport: { width: 1440, height: 1800 } });

test("a calendar workout can be moved and deleted with browser history", async ({ page }) => {
    const athlete = "i900001";
    let events = [
        { id: 8801, category: "WORKOUT", start_date_local: "2026-12-09T07:15:00", name: "Easy run", type: "Run" },
        { id: 8802, category: "WORKOUT", start_date_local: "2026-12-12T08:30:00", name: "Tempo", type: "Run" },
    ];
    const writes = [];
    let releaseWrite;
    let pauseFirstWrite = false;
    let writeEntered;
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${athlete}`, "");
        const method = request.method();
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, PUT, DELETE, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (method === "OPTIONS") return route.fulfill({ status: 204, headers });
        if (method === "PUT" && path.startsWith("/events/")) {
            const id = Number(path.split("/").pop());
            if (![8801, 8802].includes(id)) throw new Error(`Unexpected synthetic event write: ${path}`);
            const body = request.postDataJSON();
            writes.push({ method, path, body });
            if (pauseFirstWrite && writes.length === 1) {
                writeEntered();
                await new Promise((resolve) => { releaseWrite = resolve; });
            }
            events = events.map(event => event.id === id ? { ...event, ...body } : event);
            return route.fulfill({ status: 200, headers, json: events.find(event => event.id === id) });
        }
        if (method === "DELETE" && path === "/events/8801") {
            writes.push({ method, path });
            events = events.filter(event => event.id !== 8801);
            return route.fulfill({ status: 200, headers, body: "" });
        }
        let json;
        if (path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (path === "/training-plan") json = { athlete_id: athlete, training_plan_id: null, timezone: "UTC" };
        else if (path === "/events") json = events.filter(event =>
            event.start_date_local.slice(0, 10) >= url.searchParams.get("oldest") &&
            event.start_date_local.slice(0, 10) <= url.searchParams.get("newest"));
        else if (["/activities", "/wellness", "/folders", "/sport-settings"].includes(path)) json = [];
        else throw new Error(`Unexpected synthetic request: ${method} ${path}`);
        return route.fulfill({ status: 200, headers, json });
    });
    await page.clock.setFixedTime(new Date("2026-12-07T18:00:00Z"));
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    const chip = await page.getByRole("button", { name: /^Easy run,/ }).boundingBox();
    const target = await page.getByText("11", { exact: true }).boundingBox();
    expect(chip).not.toBeNull();
    expect(target).not.toBeNull();
    await page.mouse.move(chip.x + chip.width / 2, chip.y + chip.height / 2);
    await page.mouse.down();
    await page.mouse.move(target.x + 30, target.y + 35, { steps: 12 });
    await page.mouse.up();
    await page.getByRole("button", { name: "Continue" }).scrollIntoViewIfNeeded();
    await page.getByRole("button", { name: "Continue" }).click({ force: true });
    await expect(page.getByRole("button", { name: "Save" })).toBeEnabled();
    pauseFirstWrite = true;
    writeEntered = () => {};
    const entered = new Promise((resolve) => { writeEntered = resolve; });
    await page.getByRole("button", { name: "Save" }).click({ force: true });
    await entered;
    for (const name of ["Previous month", "Next month", "Today", "Refresh"]) {
        await expect(page.getByRole("button", { name, exact: true })).toBeDisabled();
    }
    await expect(page.getByRole("button", { name: /^Easy run,/ })).toBeDisabled();
    releaseWrite();
    pauseFirstWrite = false;
    await expect.poll(() => writes.length).toBe(1);
    expect(writes[0]).toEqual({
        method: "PUT",
        path: "/events/8801",
        body: { start_date_local: "2026-12-11T07:15:00" },
    });
    await expect(page.getByText("Moved and verified.")).toBeVisible();
    await expect.poll(async () => {
        const moved = await page.getByRole("button", { name: /^Easy run,/ }).boundingBox();
        const eleven = await page.getByText("11", { exact: true }).boundingBox();
        const twelve = await page.getByText("12", { exact: true }).boundingBox();
        return moved && eleven && twelve && moved.x + moved.width / 2 > eleven.x && moved.x + moved.width / 2 < twelve.x;
    }).toBe(true);
    const moved = await page.getByRole("button", { name: /^Easy run,/ }).boundingBox();
    const partner = await page.getByRole("button", { name: /^Tempo,/ }).boundingBox();
    await page.mouse.move(moved.x + moved.width / 2, moved.y + moved.height / 2);
    await page.mouse.down();
    await page.mouse.move(partner.x + partner.width / 2, partner.y + partner.height / 2, { steps: 12 });
    await page.mouse.up();
    await expect(page.getByText("Easy run: Fri 11 Dec → Sat 12 Dec")).toBeVisible();
    await expect(page.getByText("Tempo: Sat 12 Dec → Fri 11 Dec")).toBeVisible();
    await page.getByRole("button", { name: "Cancel", exact: true }).click({ force: true });
    expect(writes).toHaveLength(1);

    const easyRun = page.getByRole("button", { name: /^Easy run,/ });
    await expect(easyRun).toBeEnabled();
    await easyRun.click({ force: true });
    await expect(page.getByRole("button", { name: "Move to…" })).toBeVisible();
    const movedAfterCancel = await page.getByRole("button", { name: /^Easy run,/ }).boundingBox();
    const partnerAfterCancel = await page.getByRole("button", { name: /^Tempo,/ }).boundingBox();
    await page.mouse.move(movedAfterCancel.x + movedAfterCancel.width / 2, movedAfterCancel.y + movedAfterCancel.height / 2);
    await page.mouse.down();
    await page.mouse.move(
        partnerAfterCancel.x + partnerAfterCancel.width / 2,
        partnerAfterCancel.y + partnerAfterCancel.height / 2,
        { steps: 12 },
    );
    await page.mouse.up();
    await expect(page.getByText("Easy run: Fri 11 Dec → Sat 12 Dec")).toBeVisible();
    await expect(page.getByText("Tempo: Sat 12 Dec → Fri 11 Dec")).toBeVisible();
    await expect(page.getByText("Moved and verified.")).toHaveCount(0);
    await page.getByRole("button", { name: "Save", exact: true }).click({ force: true });
    await expect(page.getByText("Moved and verified.")).toBeVisible();
    await expect(page.getByRole("button", { name: "Save", exact: true })).toHaveCount(0);
    await expect.poll(() => writes.length).toBe(3);
    expect(writes.slice(1)).toEqual([
        { method: "PUT", path: "/events/8801", body: { start_date_local: "2026-12-12T07:15:00" } },
        { method: "PUT", path: "/events/8802", body: { start_date_local: "2026-12-11T08:30:00" } },
    ]);

    await page.waitForTimeout(800);
    const swapped = await page.getByRole("button", { name: /^Easy run,/ }).boundingBox();
    const swappedPartner = await page.getByRole("button", { name: /^Tempo,/ }).boundingBox();
    const eleven = await page.getByText("11", { exact: true }).boundingBox();
    const twelve = await page.getByText("12", { exact: true }).boundingBox();
    expect(swapped).not.toBeNull();
    expect(swappedPartner).not.toBeNull();
    expect(eleven).not.toBeNull();
    expect(twelve).not.toBeNull();
    expect(Math.abs(swapped.x - twelve.x)).toBeLessThan(100);
    expect(Math.abs(swappedPartner.x - eleven.x)).toBeLessThan(100);

    await page.getByRole("button", { name: "Delete workout" }).click({ force: true });
    await page.getByRole("button", { name: "Delete", exact: true }).click({ force: true });
    await expect.poll(() => writes.length).toBe(4);
    expect(writes[3]).toEqual({ method: "DELETE", path: "/events/8801" });
});

test("a lost loose move stays pending on Calendar until explicitly released", async ({ page }) => {
    const athlete = "i900001";
    const event = {
        id: 8801,
        category: "WORKOUT",
        start_date_local: "2026-12-09T07:15:00",
        name: "Uncertain run",
        type: "Run",
    };
    let writes = 0;
    await page.route("https://intervals.icu/**", async route => {
        const request = route.request();
        const url = new URL(request.url());
        const path = url.pathname.replace(`/api/v1/athlete/${athlete}`, "");
        const headers = {
            "access-control-allow-origin": "*",
            "access-control-allow-methods": "GET, PUT, DELETE, OPTIONS",
            "access-control-allow-headers": "authorization, content-type",
        };
        if (request.method() === "OPTIONS") return route.fulfill({ status: 204, headers });
        if (request.method() === "PUT" && path === "/events/8801") {
            writes++;
            return route.abort("failed");
        }
        let json;
        if (path === "") json = { id: athlete, name: "Synthetic Runner", measurement_preference: "meters" };
        else if (path === "/training-plan") json = { athlete_id: athlete, training_plan_id: null, timezone: "UTC" };
        else if (path === "/events") json = [event];
        else if (["/activities", "/wellness", "/folders", "/sport-settings"].includes(path)) json = [];
        else throw new Error(`Unexpected synthetic request: ${request.method()} ${path}`);
        return route.fulfill({ status: 200, headers, json });
    });
    await page.clock.setFixedTime(new Date("2026-12-07T18:00:00Z"));
    await page.addInitScript(() => {
        localStorage.setItem("runningcoach.signin.remember", "true");
        localStorage.setItem("runningcoach.signin.record", JSON.stringify({
            ownerId: "i900001",
            secret: { account: "intervals-api-key", value: "synthetic-key", ownerId: "i900001" },
        }));
    });
    await page.goto(PRODUCTION_URL);
    await waitForCompose(page);
    await page.getByRole("tab", { name: "Calendar", exact: true }).click({ force: true });
    const chip = await page.getByRole("button", { name: /^Uncertain run,/ }).boundingBox();
    const target = await page.getByText("11", { exact: true }).boundingBox();
    await page.mouse.move(chip.x + chip.width / 2, chip.y + chip.height / 2);
    await page.mouse.down();
    await page.mouse.move(target.x + 30, target.y + 35, { steps: 12 });
    await page.mouse.up();
    await page.getByRole("button", { name: "Continue" }).click({ force: true });
    await expect(page.getByRole("button", { name: "Save", exact: true })).toBeEnabled({ timeout: 30_000 });
    await page.getByRole("button", { name: "Save", exact: true }).click({ force: true });

    await expect(page.getByText(/An earlier change may still arrive/).first()).toBeVisible({ timeout: 30_000 });
    const release = page.getByRole("button", { name: "I've checked intervals.icu — release" });
    await expect(release).toBeEnabled();
    await release.click({ force: true });
    await expect(release).toHaveCount(0);
    expect(writes).toBe(1);
});
