import { describe, expect, it } from "vitest";
import { addDays, displayDate, monthGrid, parseDay, parseDisplayDate, today } from "../../packages/ui/src/dates";
import { planRequest } from "../../packages/ui/src/planForm";
import { planDefaults } from "../../packages/ui/src/services/fixtures";
import { StubServices } from "../../packages/ui/src/services/stub";
import type { AppState } from "../../packages/ui/src/services/types";

function world(kind: ConstructorParameters<typeof StubServices>[0] = "default") {
  const service = new StubServices(kind, 0);
  let current: AppState;
  service.subscribe(event => { if (event.type === "state") current = event.state; });
  return { service, get current() { return current; } };
}

describe("synthetic services", () => {
  it("uses the last long-run slot for the race and separates recent completed distance from unplanned runs", () => {
    const w = world();
    const { race, weeklyDistance } = w.service.dashboard();
    expect(race).toMatchObject({ day: "2027-03-21", kind: "Race" });
    expect(w.current.athlete.workouts.filter(entry => entry.day === race?.day).map(entry => entry.kind)).toEqual(["Race"]);
    expect(weeklyDistance.at(-1)).toMatchObject({ start: "2026-12-07", quality: 0, unplanned: 0 });
    expect(weeklyDistance.at(-2)?.quality).toBeGreaterThan(0);
    expect(weeklyDistance.at(-3)?.unplanned).toBeGreaterThan(0);
  });

  it("reproduces the Kotlin screenshot fixture's seeded history, wellness and fitness", () => {
    const { weeklyDistance, readiness, fitness, runs } = new StubServices("default", 0).dashboard();
    expect(weeklyDistance.map(w => Math.round(w.easy + w.quality + w.unplanned))).toEqual([28, 25, 34, 20, 32, 16, 27, 32, 24, 30, 30, 27, 4]);
    expect(weeklyDistance.at(-2)?.quality).toBeCloseTo(6.2, 1);
    expect(readiness?.verdict).toBe("Ready");
    expect(readiness?.rows.map(r => r.value)).toEqual(["60 ms", "48 bpm", "7h 29m"]);
    const now = fitness.filter(p => !p.projected).at(-1)!;
    expect([Math.round(now.fitness), Math.round(now.fatigue)]).toEqual([48, 55]);
    expect(runs.slice(0, 2).map(r => [r.day, r.miles.toFixed(1), r.heartRate])).toEqual([["2026-12-08", "3.9", 142], ["2026-12-06", "9.7", 150]]);
  });

  it("isolates workouts by athlete, rejects stale moves and restores deleted workouts", async () => {
    const w = world();
    const before = w.current.athlete.workouts.find(x => x.day === today)!;
    const target = addDays(today, 1);
    const review = w.service.reviewMove(before.id, target);
    expect(review.swap?.day).toBe(target);
    await w.service.moveWorkout(review);
    expect(w.current.athlete.workouts.find(x => x.id === before.id)?.day).toBe(target);
    expect(w.current.athlete.workouts.find(x => x.id === review.swap?.id)?.day).toBe(today);
    await expect(w.service.moveWorkout(review)).rejects.toThrow("calendar changed");
    await w.service.deleteWorkout(before.id);
    expect(w.current.athlete.workouts.some(x => x.id === before.id)).toBe(false);
    await w.service.selectAthlete("i100002");
    expect(w.current.athlete.workouts.find(x => x.id === before.id)?.day).toBe(today);
    await w.service.selectAthlete("i100001");
    expect(w.current.athlete.workouts.some(x => x.id === before.id)).toBe(false);
  });

  it("creates a folder without writing the calendar, or creates and applies one without replacing loose events", async () => {
    const w = world("no-plan");
    const preview = await w.service.buildPlan(planDefaults);
    const initial = w.current.athlete.workouts;
    const folder = await w.service.createPlan(preview, false);
    expect(w.current.athlete.appliedPlanId).toBeNull();
    expect(w.current.athlete.workouts).toEqual(initial);
    const id = await w.service.createPlan({ ...preview, name: "Applied copy" }, true);
    expect(id).not.toBe(folder);
    await expect(w.service.createPlan(preview, true)).rejects.toThrow(`A folder named "${preview.name}" already exists; choose another plan name.`);
    expect(w.current.athlete.appliedPlanId).toBe(id);
    expect(w.current.athlete.workouts).toContainEqual(initial[0]);
    expect(w.current.athlete.workouts.some(workout => workout.planId === id)).toBe(true);
  });

  it("accepts exactly the reviewed calendar change and rejects information-only writes", async () => {
    const w = world("no-plan");
    const review = w.service.reviewSuggestion("move");
    await expect(w.service.decideSuggestion("move", true)).rejects.toThrow("Review the suggestion again");
    await w.service.decideSuggestion("move", true, review);
    expect(w.current.athlete.workouts).toContainEqual(review.changes[0].after);
    expect(w.current.athlete.suggestions.find(s => s.id === "move")?.status).toBe("Accepted");
    await expect(w.service.decideSuggestion("info", true)).rejects.toThrow("information only");
  });

  it("keeps locked and pending writes from mutating the calendar until released", async () => {
    const locked = world("locked");
    const id = locked.current.athlete.workouts[0].id;
    await expect(locked.service.deleteWorkout(id)).rejects.toThrow("earlier request");
    await locked.service.releaseLock();
    await locked.service.deleteWorkout(id);
    expect(locked.current.athlete.workouts.some(w => w.id === id)).toBe(false);
    const pending = world("pending");
    await expect(pending.service.deleteWorkout(id)).rejects.toThrow("pending write");
    await pending.service.recover("Calendar", "check");
    expect(pending.current.athlete.recovery).toHaveLength(3);
    await pending.service.recover("Calendar", "release");
    await pending.service.deleteWorkout(id);
    expect(pending.current.athlete.workouts.some(w => w.id === id)).toBe(false);
  });

  it("keeps sign-in credentials out of snapshots and clears local records only on request", async () => {
    const w = world("sign-in");
    await w.service.signIn("API key", true, "i100001", "fixture-key");
    expect(JSON.stringify(w.current)).not.toContain("fixture-key");
    await w.service.setPreferences({ units: "Kilometres" });
    await w.service.logOut(false);
    await w.service.signIn("OAuth", false);
    expect(w.current.preferences.units).toBe("Kilometres");
    await w.service.logOut(true);
    await w.service.signIn("OAuth", false);
    expect(w.current.preferences.units).toBe("Miles");
    expect(w.current.athlete.plans).toHaveLength(0);
  });
});

describe("calendar and plan input", () => {
  it("keeps UTC date math and rejects normalized invalid dates", () => {
    expect(parseDay("2026-02-29")).toBeNull();
    expect(parseDay("2028-02-29")).toBe("2028-02-29");
    expect(displayDate("2026-12-21")).toBe("Mon 21 Dec 2026");
    expect(monthGrid("2026-12-09")).toMatchObject({ 0: "2026-11-30", 34: "2027-01-03" });
  });
  it("validates the week pattern and converts display units once at the service boundary", () => {
    const draft = { ...planDefaults, startVolume: 30, peakVolume: 45, downEvery: 4, postRaceDate: "" };
    expect(planRequest({ ...draft, days: [1, 2] }, "Miles", true).errors.runs).toBe("Choose at least 5 available days.");
    expect(planRequest({ ...draft, race: "2027-12-20" }, "Miles", true).errors.race).toContain("maximum is 52 weeks");
    const request = planRequest(draft, "Kilometres", true).request!;
    expect(request.startVolume).toBeCloseTo(18.64, 2);
    expect(request.downWeeks).toEqual([4, 8, 12]);
  });

  it("reads typed dates as Kotlin's parseDisplayDate does", () => {
    expect(parseDisplayDate("2026-12-01")).toBe("2026-12-01");
    expect(parseDisplayDate(" tue 1 DEC 2026 ")).toBe("2026-12-01");
    expect(parseDisplayDate("Fri 1 Dec 2026")).toBe("2026-12-01");
    expect(parseDisplayDate("31 Feb 2026")).toBe("2026-02-28");
    expect(parseDisplayDate("29 feb 2028")).toBe("2028-02-29");
    expect(parseDisplayDate("2026-02-31")).toBeNull();
    expect(parseDisplayDate("32 Jan 2027")).toBeNull();
    expect(parseDisplayDate("1 December 2026")).toBeNull();
    expect(parseDisplayDate("1 Dec 26")).toBeNull();
  });

  it("realigns the applied plan in place from tomorrow", async () => {
    const w = world();
    const plan = w.current.athlete.plans.find(p => p.id === w.current.athlete.appliedPlanId)!;
    const past = w.current.athlete.workouts.filter(x => x.planId === plan.id && x.day <= today);
    const count = w.current.athlete.plans.length;
    await w.service.realign(plan.id);
    const after = w.current.athlete.plans.find(p => p.id === plan.id)!;
    expect(after.name).toBe(plan.name);
    expect(w.current.athlete.plans).toHaveLength(count);
    expect(w.current.athlete.workouts.filter(x => x.planId === plan.id && x.day <= today)).toEqual(past);
    const days = w.current.athlete.workouts.filter(x => x.planId === plan.id).map(x => x.day + x.title);
    expect(new Set(days).size).toBe(days.length);
  });
});
