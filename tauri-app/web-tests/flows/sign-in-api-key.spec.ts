import type { Page } from "@playwright/test";
import { expect, test } from "./loopback-fixture";

const OWNER = "i900001";
const API_KEY = "synthetic-api-key-not-real";

test.skip(({ browserName }) => browserName !== "chromium", "The Wasm loopback composition runs on Chromium.");
test.describe.configure({ mode: "serial" });

async function connect(page: Page, appUrl: string, remember = false) {
  await page.goto(appUrl);
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  if (remember) await page.getByLabel("Remember me on this device").check();
  await page.getByLabel("API key").fill(API_KEY);
  await page.getByLabel("Your athlete id").fill(OWNER);
  await page.getByRole("button", { name: "Connect", exact: true }).click();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
}

async function settings(page: Page) {
  await page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Account" })).toBeVisible();
}

async function openLogout(page: Page) {
  await settings(page);
  await page.getByRole("button", { name: "Log out", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "Log out of intervals.icu?" });
  await expect(dialog).toBeVisible();
  return dialog;
}

test("API-key connect verifies the owner through the real browser transport", async ({ page, loopback }) => {
  const before = await loopback.profileRequests();
  await connect(page, loopback.appUrl);
  await settings(page);
  await expect(page.getByText("i900001 · API-key sign-in")).toBeVisible();
  await expect.poll(() => loopback.profileRequests()).toBeGreaterThan(before);
  expect(await loopback.requestCount(), "the real upstream received requests").toBeGreaterThan(0);
});

test("saved connection restores offline without a profile request", async ({ page, loopback }) => {
  await connect(page, loopback.appUrl);
  await loopback.fault("all");
  const before = await loopback.profileRequests();
  await page.reload();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  expect(
    await loopback.profileRequests(),
    "restore does not repeat owner-profile verification",
  ).toBe(before);
  await loopback.clearFaults();
});

test("replace key validates and publishes the replacement", async ({ page, loopback }) => {
  await connect(page, loopback.appUrl);
  await settings(page);
  const before = await loopback.profileRequests();
  await page.getByRole("button", { name: "Replace key" }).click();
  const dialog = page.getByRole("dialog", { name: "Replace key" });
  await dialog.getByLabel("New API key").fill(API_KEY);
  await dialog.getByRole("button", { name: "Save key" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Key replaced." })).toBeVisible();
  await expect.poll(() => loopback.profileRequests()).toBeGreaterThan(before);
});

test("logout keep removes access but retains reconnect identity and local display data", async ({ page, loopback }) => {
  await connect(page, loopback.appUrl);
  await page.evaluate(() => localStorage.setItem("rc.display", '{"schemaVersion":1,"units":"MILES"}'));
  const dialog = await openLogout(page);
  const before = await loopback.requestCount();
  await dialog.getByRole("button", { name: "Log out", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  await expect(page.getByLabel("Your athlete id")).toHaveValue(OWNER);
  expect(await loopback.requestCount(), "API-key logout is local only").toBe(before);
  expect(await page.evaluate(() => localStorage.getItem("rc.display"))).not.toBeNull();
  const account = await page.evaluate(() => sessionStorage.getItem("rc.account"));
  expect(account).not.toContain(API_KEY);
});

test("logout clear removes account, remembered state and display data", async ({ page, loopback }) => {
  await connect(page, loopback.appUrl, true);
  await page.evaluate(() => {
    localStorage.setItem("rc.display", '{"schemaVersion":1,"units":"MILES"}');
  });
  const dialog = await openLogout(page);
  await dialog.getByRole("radio", { name: /Remove all local data/ }).check();
  const before = await loopback.requestCount();
  await dialog.getByRole("button", { name: "Log out", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  await expect(page.getByLabel("Your athlete id")).toHaveValue("");
  await expect(page.getByLabel("Remember me on this device")).not.toBeChecked();
  expect(await loopback.requestCount(), "API-key clear is local only").toBe(before);
  expect(await page.evaluate(() => ({
    account: sessionStorage.getItem("rc.account"),
    remembered: localStorage.getItem("rc.remember"),
    display: localStorage.getItem("rc.display"),
    marker: localStorage.getItem("rc.owner-seen.i900001"),
  }))).toEqual({ account: null, remembered: null, display: null, marker: null });
});

test("logout clear is refused while a real owner-store intent is pending", async ({ page, loopback }) => {
  await connect(page, loopback.appUrl);
  await page.evaluate(async ownerId => {
    const testWindow = window as typeof window & {
      __runningCoachWasmTest: { seedPendingPlan(owner: string): Promise<void> };
    };
    await testWindow.__runningCoachWasmTest.seedPendingPlan(ownerId);
  }, OWNER);
  const dialog = await openLogout(page);
  await dialog.getByRole("radio", { name: /Remove all local data/ }).check();
  const before = await loopback.requestCount();
  await dialog.getByRole("button", { name: "Log out", exact: true }).click();
  await expect(dialog.getByRole("alert"))
    .toContainText("Local data has a pending write (plan)");
  await expect(dialog.getByRole("alert"))
    .toContainText("log out and keep local data");
  expect(await loopback.requestCount(), "refusal performs no upstream request").toBe(before);
  expect(await page.evaluate(() => sessionStorage.getItem("rc.account"))).toContain(OWNER);
  await dialog.getByRole("radio", { name: /Keep athletes, plans and settings/ }).check();
  await dialog.getByRole("button", { name: "Log out", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
});
