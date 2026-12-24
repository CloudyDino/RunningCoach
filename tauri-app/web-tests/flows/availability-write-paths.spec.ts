import type { Page } from "@playwright/test";
import { expect, test } from "./guard";

async function open(page: Page, tab: "Settings" | "Suggestions") {
  await page.goto("./");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
  const item = page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: tab });
  await item.click();
  await expect(item).toHaveAttribute("aria-current", "page");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
}

test("availability span create and report paths require ticket-backed fixture refs", async ({ page }) => {
  await open(page, "Settings");
  await page.getByRole("button", { name: "Add away period" }).click();
  const editor = page.getByRole("dialog", { name: "Add away period" });
  await editor.getByLabel("First day").fill("mon 21 dec 2026");
  await editor.getByLabel("Last day").fill("wed 23 dec 2026");
  await editor.getByLabel("Availability").selectOption("Limited");
  await editor.getByLabel("Max minutes per day").fill("45");
  await editor.getByLabel("Note").fill("Ticket-backed span");
  await editor.getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("button", {
    name: "Edit holiday: Ticket-backed span",
  })).toBeVisible();

  await open(page, "Suggestions");
  await page.getByRole("button", { name: "Report injury or illness" }).click();
  const report = page.getByRole("dialog", { name: "Report injury or illness" });
  await report.getByLabel("Note").fill("Synthetic recovery check");
  await report.getByRole("button", { name: "Report" }).click();
  await expect(page.getByRole("button", { name: "Mark resolved", exact: true })).toBeVisible();
});
