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

test("calendar-backed rows keep checked refs through older edits and deletion", async ({ page }) => {
  await openSettings(page);

  await page.getByRole("button", { name: "Show older (1)" }).click();
  const edit = page.getByRole("button", { name: "Edit away: Summer trip" });
  await edit.click();
  const editor = page.getByRole("dialog", { name: "Edit time off" });
  await expect(editor.getByLabel("First day")).toHaveValue(/2026-08-06|Thu 6 Aug 2026/i);
  await expect(editor.getByLabel("Last day")).toHaveValue(/2026-08-08|Sat 8 Aug 2026/i);
  await editor.getByLabel("Note").fill("Summer break");
  await editor.getByRole("button", { name: "Save" }).click();
  await expect(page.getByRole("button", { name: "Hide older (1)" })).toHaveAttribute("aria-expanded", "true");

  await page.getByRole("button", { name: "Delete away: Summer break" }).click();
  const remove = page.getByRole("dialog", { name: "Delete time off?" });
  await remove.getByRole("button", { name: "Delete", exact: true }).click();
  await expect(page.getByRole("button", { name: "Edit away: Summer break" })).toHaveCount(0);
  await expect(page.getByText("Time off deleted.")).toBeVisible();
});

test("pending recovery is attached to its time-off row without a duplicate write control", async ({ page }) => {
  await page.goto("./?scenario=pending");
  const settings = page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: "Settings", exact: true });
  await settings.click();
  await expect(page.getByLabel("Time-off write recovery")).toContainText("Pending write");
  await expect(page.getByLabel("Time-off write recovery").getByRole("button", { name: "Check again" }))
    .toBeVisible();
  await expect(page.getByLabel("Time-off write recovery").getByRole("button", { name: /send again|save again/i }))
    .toHaveCount(0);
  await expect(page.getByRole("button", { name: "Add away period" })).toHaveCount(0);
});
