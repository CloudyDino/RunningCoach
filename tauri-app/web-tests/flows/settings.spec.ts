import type { Page } from "@playwright/test";
import { expect, test } from "./guard";

async function openSettings(page: Page) {
  await page.goto("./");
  const settings = page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: "Settings", exact: true });
  await settings.click();
  await expect(settings).toHaveAttribute("aria-current", "page");
  await expect(page.getByRole("heading", { name: "Account" })).toBeVisible();
}

test("display preferences update without using the ceiling write path", async ({ page }) => {
  await openSettings(page);

  await page.getByRole("button", { name: "Kilometres" }).click();
  await page.getByRole("button", { name: "Dark", exact: true }).click();
  await page.getByRole("button", { name: "Percent of fitness" }).click();

  await expect(page.getByRole("button", { name: "Kilometres" })).toHaveAttribute("aria-pressed", "true");
  await expect(page.locator(".app")).toHaveAttribute("data-theme", "Dark");
  await expect(page.getByRole("button", { name: "Percent of fitness" })).toHaveAttribute("aria-pressed", "true");
  await expect(page.getByLabel("Weekly ceiling (km)")).toHaveValue("75.6");
});

test("ceiling writes are explicitly disabled while account composition remains available", async ({ page }) => {
  await openSettings(page);

  const save = page.getByRole("button", { name: "Save ceiling" });
  await expect(save).toBeDisabled();
  await expect(save).toHaveAttribute("aria-describedby", "ceiling-write-reason");
  await expect(page.getByText("Volume ceiling writes are not available until plan write enablement completes."))
    .toBeVisible();
  await expect(page.getByRole("button", { name: "Replace key" })).toBeVisible();
  await expect(page.getByLabel("Athlete id", { exact: true })).toBeVisible();
  await expect(page.getByRole("button", { name: "Log out", exact: true })).toBeVisible();
});
