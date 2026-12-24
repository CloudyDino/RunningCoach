import type { Page } from "@playwright/test";
import { expect, test } from "./guard";

async function open(page: Page, tab: "Calendar" | "Suggestions") {
  await page.goto("./");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
  const item = page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: tab });
  await item.click();
  await expect(item).toHaveAttribute("aria-current", "page");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
}

test("availability span create and report paths require ticket-backed fixture refs", async ({ page }) => {
  await open(page, "Calendar");
  await page.locator('[data-day="2026-12-21"]:visible')
    .getByRole("button", { name: /^Mark time off/ }).click();
  const editor = page.getByRole("complementary", { name: "Time off" });
  await editor.getByLabel("Last day").fill("wed 23 dec 2026");
  await editor.getByRole("radio", { name: "Limited" }).check();
  await editor.getByLabel("Max minutes per day").fill("45");
  await editor.getByLabel("Note").fill("Ticket-backed span");
  await editor.getByRole("button", { name: "Save" }).click();
  await expect(page.locator('[data-day="2026-12-22"]:visible')
    .getByRole("button", { name: /Holiday · Ticket-backed span.*limited to 45 min/ })).toBeVisible();

  await open(page, "Suggestions");
  await page.getByRole("button", { name: "Report injury or illness" }).click();
  const report = page.getByRole("dialog", { name: "Report injury or illness" });
  await report.getByLabel("Note").fill("Synthetic recovery check");
  await report.getByRole("button", { name: "Report" }).click();
  await expect(page.getByRole("button", { name: "Mark resolved", exact: true })).toBeVisible();
});
