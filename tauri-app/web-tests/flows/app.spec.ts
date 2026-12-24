import AxeBuilder from "@axe-core/playwright";
import type { Page } from "@playwright/test";
import { DESKTOP_URL } from "../playwright.config";
import { expect, test } from "./guard";

async function open(page: Page, tab = "Dashboard", scenario?: string) {
  await page.goto(scenario ? `./?scenario=${scenario}` : "./");
  const main = page.locator("main#main");
  // The "loading" scenario never finishes its first read, so only wait for the shell there.
  const settled = () => scenario === "loading" ? expect(main).toBeVisible() : expect(main).toHaveAttribute("aria-busy", "false");
  await settled();
  const item = page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: tab });
  if (tab !== "Dashboard") await item.click();
  // Calendar retitles the page with its month once its read lands, so wait for the shell's own markers, not the heading.
  await expect(item).toHaveAttribute("aria-current", "page");
  await settled();
}

const dialog = (page: Page) => page.getByRole("dialog");
const calendarDay = (page: Page, date: string) => page.locator(`[data-day="${date}"]:visible`);

test("OAuth cancellation, API-key connect, remember choice and athlete switch", async ({ page }) => {
  await page.goto("./?scenario=sign-in");
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await page.getByRole("button", { name: "Cancel sign-in" }).click();
  await expect(page.getByRole("button", { name: "Sign in with intervals.icu" })).toBeEnabled();
  await page.getByRole("button", { name: "Connect", exact: true }).click();
  await expect(page.getByRole("alert")).toContainText("Enter your API key and athlete id");
  await page.getByLabel("API key").fill("synthetic-key");
  await page.getByLabel("Your athlete id").fill("i100001");
  await page.getByLabel("Remember me on this device").check();
  await page.getByRole("button", { name: "Connect", exact: true }).click();
  await page.getByRole("button", { name: "Switch athlete: Alex Rivera" }).click();
  await dialog(page).getByRole("button", { name: /Jordan Kim/ }).click();
  await expect(page.getByRole("button", { name: "Switch athlete: Jordan Kim" })).toBeVisible();
  await expect(page.getByRole("button", { name: "Keyboard shortcuts" })).toHaveCount(0);
});

test("OAuth sign-in and disconnect", async ({ page }) => {
  await page.goto("./?scenario=sign-in");
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await page.getByRole("button", { name: "Settings", exact: true }).click();
  await page.getByRole("button", { name: "Disconnect" }).click();
  await dialog(page).getByRole("button", { name: "Disconnect" }).click();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
});

test("dashboard charts, wellness and keyboard-readable Fitness", async ({ page }) => {
  await open(page);
  await expect(page.getByRole("img", { name: /^Week 2 of 16 · build\. Base, Build, Peak, Race/ })).toBeVisible();
  await expect(page.getByText("102 days")).toBeVisible();
  if (page.viewportSize()!.width >= 900) await expect(page.getByText("Updated just now")).toBeVisible();
  await expect(page.getByText("1 of 5 planned runs done, 30.0 mi to go.")).toBeVisible();
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  await page.getByText("Show 14-day trends").click();
  await expect(page.getByRole("img", { name: "HRV, last 14 days" })).toBeVisible();
  await page.getByText("Show Fitness chart as text").click();
  await expect(page.getByRole("columnheader", { name: "Fatigue" })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Next 7 days" })).toBeVisible();
});

test("builds a preview, creates a folder, reviews replacement and edits its goal", async ({ page }) => {
  await open(page, "Plan");
  await page.getByRole("button", { name: "Create only" }).click();
  await expect(page.getByRole("alert")).toContainText("Add a race date");
  await page.getByLabel("Plan name").fill("Winter block");
  await page.getByLabel("Race distance").selectOption("Half marathon");
  const race = page.getByLabel("Race date");
  await race.fill("someday");
  await expect(page.getByText("Enter a date such as Mon 14 Dec 2026, or pick it from the calendar.")).toHaveCount(0);
  await race.blur();
  await expect(page.getByText("Enter a date such as Mon 14 Dec 2026, or pick it from the calendar.")).toBeVisible();
  await race.fill("31 Feb 2027");
  await race.press("Enter");
  await expect(race).toHaveValue("Sun 28 Feb 2027");
  await page.getByRole("button", { name: "Pick a date" }).last().click();
  const picker = page.getByRole("dialog", { name: "Pick a date" });
  await picker.getByRole("button", { name: "Next month" }).click();
  await picker.getByRole("gridcell", { name: "Sun 21 Mar 2027" }).click();
  await picker.getByRole("button", { name: "OK" }).click();
  await expect(race).toHaveValue("Sun 21 Mar 2027");
  await page.getByRole("button", { name: "More runs per week" }).click();
  await page.getByRole("radio", { name: /Norwegian Singles/ }).check();
  await page.getByRole("button", { name: "Add a race result" }).click();
  await dialog(page).getByLabel("Finish time").fill("48:30");
  await dialog(page).getByRole("button", { name: "Add", exact: true }).click();
  await expect(page.getByText("10K · 48:30", { exact: true })).toBeVisible();
  await expect(page.getByRole("heading", { name: "Fitness projection" })).toBeVisible();
  await page.getByRole("button", { name: "Create only" }).click();
  await expect(page.getByRole("status").filter({ hasText: /Created the plan folder with \d+ workouts\./ })).toBeVisible();
  await page.getByRole("button", { name: "Create only" }).click();
  await expect(page.getByRole("alert")).toHaveText('A folder named "Winter block" already exists; choose another plan name.');
  await page.getByLabel("Plan name").fill("Winter block 2");
  await expect(page.getByText("Winter block 2", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Create and apply" }).click();
  await expect(dialog(page).getByText(/replaces .* workouts from Spring Half/)).toBeVisible();
  await dialog(page).getByRole("button", { name: "Apply to Alex's calendar" }).click();
  const receipt = page.getByRole("status").filter({ hasText: "Applied to Alex Rivera's calendar." });
  await expect(receipt).toContainText("Old workouts from Mon 14 Dec on removed");
  await page.getByRole("button", { name: "Realign", exact: true }).click();
  const realign = page.getByRole("region", { name: "Realign Winter block 2 from today" });
  await expect(realign.getByRole("img", { name: /Realigned weekly volume/ })).toBeVisible();
  await expect(realign.getByText(/Applying rewrites "Winter block 2" from Wed 9 Dec in Alex Rivera's intervals.icu/)).toBeVisible();
  await realign.getByRole("button", { name: "Apply", exact: true }).click();
  await expect(realign).toHaveCount(0);
  await expect(page.getByRole("status").filter({ hasText: "Applied to Alex Rivera's calendar." })).toBeVisible();
  await page.getByRole("button", { name: "View in Calendar" }).click();
  await expect(page.getByRole("heading", { name: "December 2026", level: 1 })).toBeVisible();
});

test("creates and applies a non-race plan from the preview", async ({ page }) => {
  await open(page, "Plan");
  await page.getByRole("radio", { name: "Base building" }).check();
  await page.getByLabel("Weeks", { exact: true }).fill("8");
  await expect(page.getByRole("img", { name: /^Weekly volume/ })).toBeVisible();
  await page.getByRole("button", { name: "Create and apply" }).click();
  await dialog(page).getByRole("button", { name: "Apply to Alex's calendar" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Applied to Alex Rivera's calendar." })).toBeVisible();
});

test("filters and reviews suggestions, accepts, rejects and reads receipts", async ({ page }) => {
  await open(page, "Suggestions");
  await page.getByRole("button", { name: /^Long run/ }).click();
  await page.getByRole("button", { name: "Review: Move the long run" }).click();
  await expect(dialog(page).getByRole("columnheader", { name: "Add" })).toBeVisible();
  await dialog(page).getByRole("button", { name: "Accept" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Changes applied." })).toBeVisible();
  await page.getByRole("button", { name: "Review: Shorten the long run" }).click();
  await dialog(page).getByRole("button", { name: "Reject" }).click();
  await page.getByRole("button", { name: /^Receipts/ }).click();
  await expect(page.getByText("Accepted · Changes applied.")).toBeVisible();
  await expect(page.getByText("Rejected · Suggestion rejected. No changes were made.")).toBeVisible();
});

test("accepts a calendar-only suggestion without an applied plan", async ({ page }) => {
  await open(page, "Suggestions", "no-plan");
  await page.getByRole("button", { name: "Review: Move the calendar workout" }).click();
  await dialog(page).getByRole("button", { name: "Accept" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Changes applied." })).toBeVisible();
  await page.getByRole("button", { name: "Calendar", exact: true }).click();
  await expect(calendarDay(page, "2026-12-10").getByRole("button", { name: /Easy 5 mi/ })).toBeVisible();
});

test("applies an Away revision, confirms threshold pace and reports and resolves injury", async ({ page }) => {
  await open(page, "Suggestions");
  await page.getByRole("button", { name: /^Away \d/ }).click();
  await page.getByRole("button", { name: "Review", exact: true }).first().click();
  await dialog(page).getByRole("button", { name: "Apply", exact: true }).click();
  await expect(page.getByRole("status").filter({ hasText: "Away revision applied." })).toBeVisible();
  await page.getByRole("button", { name: /^To review/ }).click();
  const realign = page.getByRole("region", { name: "Realign Spring Half from today" });
  await expect(realign.getByText("Rebuilds the plan from its next day to fit your current fitness, keeping its race and rebuilding its taper.")).toBeVisible();
  await realign.getByRole("button", { name: "Reject" }).click();
  await expect(realign).toHaveCount(0);
  await page.getByRole("button", { name: /^(Edit|Set) goal$/ }).click();
  await dialog(page).getByLabel("Goal time").fill("1:46:03");
  await dialog(page).getByRole("button", { name: "Save goal" }).click();
  await expect(page.getByText("1:46:03", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Change threshold" }).click();
  await dialog(page).getByLabel("New threshold pace").fill("7:05");
  await dialog(page).getByRole("button", { name: "Change threshold" }).click();
  await expect(page.getByText("7:05 /mi")).toBeVisible();
  await page.getByRole("button", { name: "Report injury or illness" }).click();
  await dialog(page).getByLabel("Note").fill("Sore left calf");
  await dialog(page).getByRole("button", { name: "Report", exact: true }).click();
  await expect(page.getByText(/Injury or illness since .*Sore left calf/)).toBeVisible();
  await page.getByRole("button", { name: "Mark resolved", exact: true }).click();
  await dialog(page).getByRole("button", { name: "Resolve" }).click();
  await expect(page.getByText("Injury or illness marked resolved.")).toBeVisible();
});

test("settings units, ceiling, theme and form, adds athlete and manages older time off", async ({ page }) => {
  await open(page, "Settings");
  await page.getByRole("button", { name: "Kilometres" }).click();
  await expect(page.getByRole("button", { name: "Kilometres" })).toHaveAttribute("aria-pressed", "true");
  await page.getByRole("button", { name: "Light", exact: true }).click();
  await expect(page.locator(".app")).toHaveAttribute("data-theme", "Light");
  await page.getByRole("button", { name: "Percent of fitness" }).click();
  await expect(page.getByRole("button", { name: "Percent of fitness" })).toHaveAttribute("aria-pressed", "true");
  await page.getByLabel("Weekly ceiling (km)").fill("65");
  await expect(page.getByRole("button", { name: "Save ceiling" })).toBeDisabled();
  await expect(page.getByText("Volume ceiling writes are not available until plan write enablement completes.")).toBeVisible();
  await page.getByLabel("Athlete id", { exact: true }).fill("i100009");
  await page.getByRole("button", { name: "Add athlete", exact: true }).click();
  await expect(page.getByRole("button", { name: "Remove Athlete i100009" })).toBeVisible();
  await page.getByText("Show older (1)").click();
  await page.getByRole("button", { name: "Edit away: Summer trip" }).click();
  await dialog(page).getByLabel("Note").fill("Summer trip updated");
  await dialog(page).getByRole("button", { name: "Save", exact: true }).click();
  await expect(page.getByText("Summer trip updated", { exact: true })).toBeVisible();
  await page.getByRole("button", { name: "Log out", exact: true }).click();
  await dialog(page).getByLabel(/Remove all local data/).check();
  await dialog(page).getByRole("button", { name: "Log out", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
});

test("loading, first-read error, empty results, pending writes and lock scenarios", async ({ page }) => {
  await open(page, "Dashboard", "loading");
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  await open(page, "Dashboard", "error");
  await expect(page.getByRole("alert")).toContainText("RunningCoach could not complete that request");
  await page.getByRole("button", { name: "Try again" }).click();
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  await open(page, "Dashboard", "empty");
  await expect(page.getByText("No runs in the last 12 weeks.").first()).toBeVisible();
  await open(page, "Calendar", "pending");
  await page.getByRole("button", { name: "Check again" }).click();
  await expect(page.getByRole("status").filter({ hasText: "The earlier request could still arrive after release." })).toBeVisible();
  await page.getByRole("button", { name: /I've checked intervals.icu/ }).click();
  await expect(page.getByRole("heading", { name: "Pending write" })).toHaveCount(0);
  for (const [tab, action] of [["Plan", "Create only"], ["Suggestions", "Change threshold"]]) {
    await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: tab }).click();
    await expect(page.getByRole("heading", { name: "Pending write" })).toBeVisible();
    await expect(page.getByRole("button", { name: action })).toBeDisabled();
    if (tab === "Plan") await page.getByRole("button", { name: "Check again" }).click();
    await page.getByRole("button", { name: /I've checked intervals.icu/ }).click();
    await expect(page.getByRole("heading", { name: "Pending write" })).toHaveCount(0);
    await expect(page.getByRole("button", { name: action })).toBeEnabled();
  }
  await open(page, "Calendar", "locked");
  const easy = calendarDay(page, "2026-12-10").getByRole("button", { name: /^Easy 4.0 mi/ });
  const details = page.getByRole("complementary", { name: "Workout details" });
  await easy.click();
  await expect(details.getByRole("button", { name: "Move to…" })).toBeDisabled();
  await expect(page.getByText("An earlier request may still be running.")).toBeVisible();
  await expect(page.getByRole("button", { name: /I've checked intervals.icu/ })).toHaveCount(0);
});

test("desktop frontend enables shortcuts and native modal focus", async ({ page }) => {
  await page.goto(DESKTOP_URL);
  await expect(page.getByRole("heading", { name: "Running distance by week" })).toBeVisible();
  const trigger = page.getByRole("button", { name: "Keyboard shortcuts" });
  await trigger.press("Enter");
  await expect(dialog(page).getByRole("heading", { name: "Keyboard shortcuts" })).toBeVisible();
  await page.keyboard.press("Escape");
  await expect(dialog(page)).toHaveCount(0);
  await expect(trigger).toBeFocused();
  const mac = await page.evaluate(() => /Mac/.test(navigator.platform));
  await page.keyboard.press(`${mac ? "Meta" : "Control"}+2`);
  await expect(page.getByRole("heading", { name: "December 2026" })).toBeVisible();
  await page.keyboard.press("ArrowRight");
  await expect(page.getByRole("heading", { name: "January 2027" })).toBeVisible();
});

test("axe checks sign-in and all five screens in the fixture bundle", async ({ page }) => {
  const audit = async (screen: string) => {
    const result = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
    expect(result.violations.map(v => ({ id: v.id, nodes: v.nodes.map(n => n.failureSummary) })), screen).toEqual([]);
  };
  await page.goto("./?scenario=sign-in");
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  await audit("Sign-in");
  await open(page);
  for (const [tab, heading] of [["Dashboard", "Running distance by week"], ["Calendar", "December 2026"],
    ["Plan", "Preview"], ["Suggestions", "Away periods"], ["Settings", "Account"]]) {
    if (tab !== "Dashboard") await page.getByRole("button", { name: tab, exact: true }).click();
    await expect(page.getByRole("heading", { name: heading, exact: true })).toBeVisible();
    await audit(tab);
  }
});

test("editing a time-off span keeps its own dates", async ({ page }) => {
  await open(page, "Settings");
  await page.getByText("Show older (1)").click();
  await page.getByRole("button", { name: "Edit away: Summer trip" }).click();
  await expect(dialog(page).getByLabel("First day")).toHaveValue("Thu 6 Aug 2026");
  await expect(dialog(page).getByLabel("Last day")).toHaveValue("Sat 8 Aug 2026");
  await dialog(page).getByLabel("Note").fill("Summer break");
  await dialog(page).getByRole("button", { name: "Save", exact: true }).click();
  await page.getByRole("button", { name: "Edit away: Summer break" }).click();
  await expect(dialog(page).getByLabel("First day")).toHaveValue("Thu 6 Aug 2026");
  await expect(dialog(page).getByLabel("Last day")).toHaveValue("Sat 8 Aug 2026");
});

test("calendar week totals follow the distance unit", async ({ page }) => {
  await open(page, "Calendar");
  const figure = page.locator(".week-figure:visible").nth(1);
  const read = async (unit: "mi" | "km") => (await figure.innerText()).replace(/\s+/g, " ")
    .match(new RegExp(`([\\d.]+) ${unit} / ([\\d.]+) ${unit}`))!.slice(1);
  const [doneMi, plannedMi] = await read("mi");
  await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Settings" }).click();
  await page.getByRole("button", { name: "Kilometres" }).click();
  await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: "Calendar" }).click();
  await expect(figure).toContainText("km");
  const [doneKm, plannedKm] = await read("km");
  expect(Number(doneKm)).toBeCloseTo(Number(doneMi) * 1.609344, 0);
  expect(Number(plannedKm)).toBeCloseTo(Number(plannedMi) * 1.609344, 0);
});

test("phone agenda scrolls when a swipe starts on a workout", async ({ page, context }, testInfo) => {
  test.skip(testInfo.project.name !== "phone", "CDP touch input runs in the phone project.");
  await page.setViewportSize({ width: 390, height: 844 });
  await open(page, "Calendar");
  const chip = calendarDay(page, "2026-12-09").getByRole("button", { name: /2 × 15 min T/ });
  await chip.scrollIntoViewIfNeeded();
  const before = (await chip.boundingBox())!;
  const touch = await context.newCDPSession(page);
  const x = Math.round(before.x + before.width / 2);
  const y = Math.round(before.y + before.height / 2);
  await touch.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [{ x, y }] });
  for (let distance = 30; distance <= 300; distance += 30) {
    await touch.send("Input.dispatchTouchEvent", {
      type: "touchMove", touchPoints: [{ x, y: y - distance }],
    });
    await page.waitForTimeout(16);
  }
  await touch.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
  await expect.poll(async () => (await chip.boundingBox())!.y).toBeLessThan(before.y - 100);
  await expect(page.getByRole("complementary", { name: "Workout details" })).toHaveCount(0);
});

test("plan draft, Suggestions filter and Calendar month survive a tab change", async ({ page }) => {
  const nav = (tab: string) => page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: tab }).click();
  await open(page, "Plan");
  await page.getByLabel("Plan name").fill("Kept draft");
  await nav("Calendar");
  await page.getByRole("button", { name: "Next month" }).click();
  await expect(page.getByRole("heading", { name: "January 2027" })).toBeVisible();
  await nav("Suggestions");
  await page.getByRole("button", { name: /^Receipts/ }).click();
  await nav("Plan");
  await expect(page.getByLabel("Plan name")).toHaveValue("Kept draft");
  await nav("Calendar");
  await expect(page.getByRole("heading", { name: "January 2027" })).toBeVisible();
  await nav("Suggestions");
  await expect(page.getByRole("button", { name: /^Receipts/ })).toHaveAttribute("aria-pressed", "true");
});

test("Realign opens only on request or for its suggestion, and focus moves on after a decision", async ({ page }) => {
  await open(page, "Plan");
  const realign = page.getByRole("region", { name: "Realign Spring Half from today" });
  await expect(realign).toHaveCount(0);
  await page.getByRole("button", { name: "Realign", exact: true }).click();
  await expect(realign.getByText(/Applying rewrites "Spring Half"/)).toBeVisible();
  await page.getByLabel("Plan name").fill("Unrelated edit");
  await expect(realign.getByText("Realigning…")).toHaveCount(0);
  await realign.getByRole("button", { name: "Reject" }).click();
  await expect(realign).toHaveCount(0);
  await open(page, "Suggestions", "no-plan");
  await expect(page.getByRole("region", { name: /^Realign/ })).toHaveCount(0);
  await open(page, "Suggestions");
  await page.getByRole("button", { name: /^Long run/ }).click();
  await page.getByRole("button", { name: "Review: Move the long run" }).click();
  await dialog(page).getByRole("button", { name: "Accept" }).click();
  await expect(page.getByRole("button", { name: "Review: Shorten the long run" })).toBeFocused();
  await page.getByRole("button", { name: "Review: Shorten the long run" }).click();
  await dialog(page).getByRole("button", { name: "Reject" }).click();
  await expect(page.getByRole("status").filter({ hasText: "Suggestion rejected. No changes were made." })).toBeFocused();
});

const axe = async (page: Page, what: string) => {
  const result = await new AxeBuilder({ page }).withTags(["wcag2a", "wcag2aa", "wcag21a", "wcag21aa"]).analyze();
  expect(result.violations.map(v => ({ id: v.id, nodes: v.nodes.map(n => `${n.target}: ${n.failureSummary}`) })), what).toEqual([]);
};

test("axe checks every screen in the light theme", async ({ page }) => {
  await page.emulateMedia({ colorScheme: "light" });
  await open(page);
  const background = await page.locator(".app").evaluate(e => getComputedStyle(e).backgroundColor);
  expect(background.match(/\d+/g)!.slice(0, 3).map(Number).every(c => c > 200), background).toBe(true);
  for (const [tab, heading] of [["Dashboard", "Running distance by week"], ["Calendar", "December 2026"],
    ["Plan", "Preview"], ["Suggestions", "Away periods"], ["Settings", "Account"]]) {
    if (tab !== "Dashboard") await page.getByRole("navigation", { name: "Main navigation" }).getByRole("button", { name: tab }).click();
    await expect(page.getByRole("heading", { name: heading, exact: true })).toBeVisible();
    await axe(page, `${tab} (light)`);
  }
});

for (const scheme of ["dark", "light"] as const) {
  test(`axe checks every dialog and drawer (${scheme})`, async ({ page }) => {
    await page.emulateMedia({ colorScheme: scheme });
    const close = () => page.keyboard.press("Escape");
    await open(page, "Calendar");
    const drawer = page.getByRole("complementary", { name: "Workout details" });
    await calendarDay(page, "2026-12-10").getByRole("button", { name: /^Easy/ }).click();
    await expect(drawer).toBeVisible();
    await axe(page, "workout drawer");
    await expect(drawer.getByRole("button", { name: "Move to…" })).toBeDisabled();
    await expect(drawer.getByRole("button", { name: "Delete workout" })).toBeDisabled();
    await drawer.getByRole("button", { name: "Close workout details" }).click();
    await calendarDay(page, "2026-12-23").getByRole("button", { name: /Family visit/ }).click();
    await expect(page.getByRole("complementary", { name: "Span details" })).toBeVisible();
    await axe(page, "span drawer");

    await open(page, "Plan");
    await page.getByRole("button", { name: "Add a race result" }).click();
    await expect(dialog(page)).toBeVisible();
    await axe(page, "race result");
    await close();
    await page.getByRole("radio", { name: "Base building" }).check();
    await expect(page.getByRole("img", { name: /^Weekly volume/ })).toBeVisible();
    await page.getByRole("button", { name: "Create and apply" }).click();
    await expect(dialog(page).getByRole("button", { name: "Apply to Alex's calendar" })).toBeVisible();
    await axe(page, "replace review");
    await close();

    await open(page, "Suggestions");
    await page.getByRole("button", { name: "Review: Move the long run" }).click();
    await expect(dialog(page).getByRole("button", { name: "Accept" })).toBeVisible();
    await axe(page, "suggestion review");
    await close();
    await page.getByRole("button", { name: "Report injury or illness" }).click();
    await expect(dialog(page).getByLabel("Note")).toBeVisible();
    await axe(page, "injury report");
    await close();
    await page.getByRole("button", { name: /^Away \d/ }).click();
    await page.getByRole("button", { name: "Review", exact: true }).first().click();
    await expect(dialog(page).getByRole("button", { name: "Apply", exact: true })).toBeVisible();
    await axe(page, "Away review");
    await close();
    await page.getByRole("button", { name: /^Switch athlete/ }).click();
    await expect(dialog(page).getByRole("button", { name: /Jordan Kim/ })).toBeVisible();
    await axe(page, "athlete switch");
  });
}
