import { expect, test } from "./guard";
import type { Page } from "@playwright/test";

async function openPlan(page: Page) {
  await page.goto("./");
  const main = page.locator("main#main");
  await expect(main).toHaveAttribute("aria-busy", "false");
  await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Plan" }).click();
  await expect(page.getByRole("heading", { name: "Preview", exact: true })).toBeVisible();
}

test("read-only plan preview keeps each plan type's draft and derives a real-shaped schedule", async ({ page }) => {
  await openPlan(page);
  for (const type of ["Base building", "Maintenance", "Post-race recovery", "Race"]) {
    await page.getByRole("radio", { name: type, exact: true }).check();
    await expect(page.getByRole("heading", { name: "Preview", exact: true })).toBeVisible();
  }
  await page.getByRole("radio", { name: "Base building", exact: true }).check();
  await page.getByLabel("Weeks", { exact: true }).fill("8");
  await page.getByLabel("Starting weekly volume").fill("28.5");
  await page.getByLabel("Target weekly volume").fill("45");
  await expect(page.getByRole("img", { name: /^Weekly volume/ })).toBeVisible();
  await expect(page.getByText(/weeks of history/)).toBeVisible();
  await expect(page.getByRole("button", { name: "Create only" })).toBeEnabled();
});

test("read-only plan form preserves invalid typed values and method-specific volume units", async ({ page }) => {
  await openPlan(page);
  await page.getByRole("radio", { name: "Base building", exact: true }).check();
  await page.getByLabel("Weeks", { exact: true }).fill("not-a-week");
  await page.getByLabel("Weeks", { exact: true }).blur();
  await expect(page.getByLabel("Weeks", { exact: true })).toHaveValue("not-a-week");
  await expect(page.getByText("Enter the weeks as a whole number.")).toHaveCount(0);

  await page.getByRole("radio", { name: /Norwegian Singles/ }).check();
  const builder = page.getByRole("region", { name: "Plan builder" });
  await expect(builder.getByText("min", { exact: true }).first()).toBeVisible();
  await expect(page.getByRole("heading", { name: "Preview", exact: true })).toBeVisible();
});

test("read-only preview exposes the same schedule chart at narrow and desktop widths", async ({ page }) => {
  await openPlan(page);
  await page.getByRole("radio", { name: "Base building", exact: true }).check();
  await expect(page.getByRole("img", { name: /^Weekly volume/ })).toBeVisible();
  await page.setViewportSize({ width: 390, height: 844 });
  await expect(page.getByRole("img", { name: /^Weekly volume/ })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Preview", exact: true })).toBeVisible();
});
