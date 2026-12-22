import { execFileSync } from "node:child_process";
import { mkdir } from "node:fs/promises";
import { join } from "node:path";
import { chromium } from "@playwright/test";

const [oracle, output] = process.argv.slice(2);
if (!oracle || !output) throw new Error("Usage: node capture.mjs <Kotlin screenshots> <comparison output>");
await mkdir(output, { recursive: true });

const desktop = "http://127.0.0.1:4274/";
const web = "http://127.0.0.1:4273/RunningCoach/";
const browser = await chromium.launch();
try {
  for (const scheme of ["dark", "light"]) {
    const page = await browser.newPage({ viewport: { width: 1440, height: 960 }, colorScheme: scheme });
    const nav = page.getByRole("navigation", { name: "Main navigation" });
    async function capture(name, reference, height = 960, width = 1440) {
      await page.setViewportSize({ width, height });
      await page.evaluate(() => document.fonts.ready);
      const current = join(output, `${scheme}-${name}-svelte.png`);
      await page.screenshot({ path: current, animations: "disabled" });
      if (reference) execFileSync("magick", [join(oracle, `${scheme}-${reference}.png`), current,
        "+append", join(output, `${scheme}-${name}-comparison.png`)]);
    }

    await page.goto(`${desktop}?scenario=sign-in`);
    await page.getByRole("heading", { name: "Connect intervals.icu" }).waitFor();
    await capture("connect", "1440-connect");
    await page.goto(desktop);
    await page.getByRole("heading", { name: "Running distance by week" }).waitFor();
    await capture("dashboard", "1440-dashboard");
    await capture("compact-dashboard", "720-dashboard", 900, 720);
    await page.setViewportSize({ width: 1440, height: 960 });
    if (scheme === "dark") {
      await nav.getByRole("button", { name: "Calendar" }).click();
      await page.locator('[data-day="2026-12-09"]:visible').getByRole("button", { name: /2 × 15 min T/ }).click();
      await capture("calendar-drawer", "1440-calendar-drawer");
      await page.locator('[data-day="2026-12-10"]:visible').getByRole("button", { name: /Easy/ }).click();
      await page.getByRole("button", { name: "Move to…" }).click();
      await page.getByRole("dialog").getByLabel("Move to").fill("2026-12-11");
      await page.getByRole("button", { name: "Review move" }).click();
      await page.getByRole("heading", { name: /^(Move|Swap)$/ }).waitFor();
      await capture("calendar-move", "1440-calendar-move-preview", 1200);
      await page.keyboard.press("Escape");
    } else {
      await nav.getByRole("button", { name: "Calendar" }).click();
      await page.getByRole("heading", { name: "December 2026" }).waitFor();
      await capture("calendar", "1440-calendar");
    }
    await nav.getByRole("button", { name: "Plan", exact: true }).click();
    await page.getByRole("heading", { name: "Preview", exact: true }).waitFor();
    await capture("plan", "1440-generate-auto-preview");
    if (scheme === "dark") {
      await page.getByLabel("Race distance").selectOption("Half marathon");
      await page.getByLabel("Race date").fill("2027-03-21");
      await page.getByRole("heading", { name: "Weekly volume" }).waitFor();
      await capture("plan-projection");
      await page.getByRole("button", { name: "Base building" }).click();
      await page.getByRole("heading", { name: "Weekly volume" }).waitFor();
      await capture("plan-base", "1440-generate-base");
    }
    await nav.getByRole("button", { name: "Suggestions", exact: true }).click();
    await page.getByRole("heading", { name: "Away periods" }).waitFor();
    await capture("suggestions", "1440-suggestions-grouped", 1800);
    await nav.getByRole("button", { name: "Settings", exact: true }).click();
    await page.getByRole("heading", { name: "Account" }).waitFor();
    await capture("settings", "1440-settings");
    await page.close();
  }
  const phone = await browser.newPage({ viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true, colorScheme: "dark" });
  await phone.goto(web);
  await phone.getByRole("heading", { name: "Running distance by week" }).waitFor();
  await phone.screenshot({ path: join(output, "dark-phone-dashboard-svelte.png") });
  await phone.getByRole("button", { name: "Calendar", exact: true }).click();
  await phone.getByLabel("Calendar agenda").waitFor();
  await phone.getByRole("button", { name: "Today", exact: true }).click();
  await phone.screenshot({ path: join(output, "dark-phone-agenda-svelte.png") });
} finally {
  await browser.close();
}
