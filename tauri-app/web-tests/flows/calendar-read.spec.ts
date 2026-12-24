import AxeBuilder from "@axe-core/playwright";
import type { Page } from "@playwright/test";
import { expect, test } from "./guard";

async function open(page: Page, scenario?: string) {
  await page.goto(scenario ? `./?scenario=${scenario}` : "./");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
  await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Calendar" }).click();
  await expect(page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Calendar" }))
    .toHaveAttribute("aria-current", "page");
  await expect(page.locator("main#main")).toHaveAttribute("aria-busy", "false");
}

const day = (page: Page, value: string) => page.locator(`[data-day="${value}"]:visible`);

async function audit(page: Page, state: string) {
  const result = await new AxeBuilder({ page })
    .withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"])
    .analyze();
  expect(result.violations.map(item => ({ id: item.id, nodes: item.nodes.map(node => node.failureSummary) })), state).toEqual([]);
}

test("calendar read grid, folder picker, month navigation and workout drawer", async ({ page }, info) => {
  test.skip(!!info.project.use.isMobile, "Grid coverage uses the desktop layout.");
  await open(page);

  await expect(page.getByLabel("Plan")).toHaveValue("spring-half");
  await expect(page.getByLabel("Plan").getByRole("option", { name: /Spring Half.*Applied/ }))
    .toHaveText(/Spring Half.*Daniels.*Applied/);
  await expect(page.getByLabel("Month calendar")).toBeVisible();

  const workout = day(page, "2026-12-09").getByRole("button", { name: /2 × 15 min T/ });
  await workout.click();
  const drawer = page.getByRole("complementary", { name: "Workout details" });
  await expect(drawer.getByRole("heading", { name: "2 × 15 min T" })).toBeVisible();
  await expect(drawer.getByRole("img", { name: "Threshold workout profile" })).toBeVisible();
  await drawer.getByRole("button", { name: "Show workout text" }).click();
  await expect(drawer.getByText(/2x/)).toBeVisible();
  await expect(drawer.getByRole("button", { name: "Move to…" })).toBeDisabled();
  await expect(drawer.getByRole("button", { name: "Delete workout" })).toBeDisabled();
  await expect(drawer.getByText("Calendar changes are not available yet.")).toBeVisible();
  await audit(page, "calendar grid and drawer");

  await page.getByRole("button", { name: "Next month" }).click();
  await expect(page.getByRole("heading", { name: "January 2027" })).toBeVisible();
  await page.getByRole("button", { name: "Today", exact: true }).click();
  await expect(page.getByRole("heading", { name: "December 2026" })).toBeVisible();

  await page.getByLabel("Plan").selectOption("");
  await expect(page.getByLabel("Plan")).toHaveValue("");
  await expect(page.locator('[data-notice="PLAN_SETTINGS_UNKNOWN"]')).toHaveCount(0);
  await page.getByLabel("Plan").selectOption("spring-half");
  await expect(page.getByLabel("Plan")).toHaveValue("spring-half");
});

test("calendar read span drawer and unavailable edit actions", async ({ page }) => {
  await open(page);
  await expect(day(page, "2026-12-23").getByRole("button", { name: /Away.*Family visit/ })).toHaveClass(/hatched/);
  const span = day(page, "2026-12-12").getByRole("button", { name: /Family trip/ });
  await span.click();
  const drawer = page.getByRole("complementary", { name: "Span details" });
  await expect(drawer.getByRole("heading", { name: "Family trip" })).toBeVisible();
  await expect(drawer.getByText("Unavailable")).toBeVisible();
  await expect(drawer.getByRole("button", { name: "Edit" })).toBeDisabled();
  await expect(drawer.getByRole("button", { name: "Delete" })).toBeDisabled();
  await expect(drawer.getByText("Availability changes are not available yet.")).toBeVisible();
  await audit(page, "calendar span drawer");
});

test("calendar read loading, failure and notice states", async ({ page }) => {
  await open(page, "calendar-loading");
  await expect(page.getByText("Loading calendar…")).toBeVisible();

  await open(page, "calendar-notice");
  await expect(page.getByRole("status").filter({ hasText: "Plan settings are unavailable" })).toBeVisible();
  await expect(day(page, "2026-12-09").getByRole("button", { name: /2 × 15 min T/ })).toBeVisible();

  await open(page, "error");
  await expect(page.getByRole("alert").filter({ hasText: "Couldn't load data" })).toBeVisible();
  await expect(page.getByText("Couldn't load calendar data. Try again.")).toHaveCount(0);
  await page.getByRole("button", { name: "Try again" }).click();
  await expect(day(page, "2026-12-09").getByRole("button", { name: /2 × 15 min T/ })).toBeVisible();
});

test("phone agenda exposes responsive calendar reads, Today, keyboard and drawer", async ({ page }, info) => {
  test.skip(info.project.name !== "phone", "Phone agenda project only.");
  await open(page);
  await expect(page.getByLabel("Calendar agenda")).toBeVisible();
  await expect(page.getByLabel("Month calendar")).toBeHidden();
  await page.getByRole("button", { name: "Today", exact: true }).click();
  await expect(day(page, "2026-12-09")).toBeInViewport();

  const workout = day(page, "2026-12-09").getByRole("button", { name: /2 × 15 min T/ });
  await workout.focus();
  await page.keyboard.press("Enter");
  const drawer = page.getByRole("complementary", { name: "Workout details" });
  await expect(drawer).toBeVisible();
  await audit(page, "phone calendar agenda and drawer");
  await page.keyboard.press("Escape");
  await expect(drawer).toBeHidden();
});
