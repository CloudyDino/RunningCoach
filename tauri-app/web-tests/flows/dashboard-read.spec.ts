import { expect, test } from "./guard";

test("dashboard consumes workout, run, fitness and analysis rows", async ({ page }) => {
  await page.goto("./");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
  const dashboard = page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Dashboard" });
  await dashboard.click();

  await expect(page.getByRole("paragraph").filter({ hasText: "Today · Wed 9 Dec" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "2 × 15 min T" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Recent runs" })).toBeVisible();
  await expect(page.getByRole("columnheader", { name: "Elapsed" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Current paces" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Fitness" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Suggestions" })).toBeVisible();
  await expect(page.getByRole("list", { name: "Next seven days" }).getByText("Rest")).not.toHaveCount(0);
});

test("dashboard keeps calendar workouts while exposing no applied plan", async ({ page }) => {
  await page.goto("./?scenario=no-plan");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
  await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Dashboard" }).click();
  await expect(page.getByRole("heading", { name: "Easy 5 mi" })).toBeVisible();
  await expect(page.getByRole("list", { name: "Next seven days" }).getByText("Rest")).not.toHaveCount(0);
});
