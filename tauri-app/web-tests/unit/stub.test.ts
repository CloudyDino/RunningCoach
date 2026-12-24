import { describe, expect, it, vi } from "vitest";
import { addDays, displayDate, monthGrid, parseDay, parseDisplayDate } from "../../packages/ui/src/dates";
import { validateDraft } from "../../packages/ui/src/services/generator";
import { StubServices } from "../../packages/ui/src/services/stub";
import type { AppState } from "../../packages/ui/src/services/types";

function world(kind: ConstructorParameters<typeof StubServices>[0] = "default") {
  const service = new StubServices(kind, 0);
  let current!: AppState;
  service.subscribe(event => { if (event.type === "state") current = event.state; });
  return { service, get current() { return current; }, get today() { return current.today; } };
}
const dashboard = (state: AppState) => state.dashboard.value!;
async function readyPreview(w: ReturnType<typeof world>, name?: string) {
  const draft = w.current.generator.draft;
  await w.service.updateDraft({
    revision: w.current.generator.draftRevision,
    selectionEpoch: w.current.generator.selectionEpoch,
    draft: { ...draft, race: "2027-03-21", raceDistance: "Half marathon", ...(name ? { name } : {}) },
  });
  await vi.waitFor(() => expect(w.current.generator.preview.status).toBe("ready"));
  return w.current.generator.preview.value!;
}

describe("synthetic services", () => {
  it("uses the last long-run slot for the race and separates recent completed distance from unplanned runs", () => {
    const w = world();
    const { season, history: weeklyDistance } = dashboard(w.current);
    expect(season?.race?.date).toBe("2027-03-21");
    expect(w.current.athlete.workouts.filter(entry => entry.day === season?.race?.date).map(entry => entry.kind)).toEqual(["Race"]);
    expect(weeklyDistance.at(-1)).toMatchObject({ start: "2026-12-07", quality: 0, unplanned: 0 });
    expect(weeklyDistance.at(-2)?.quality).toBeGreaterThan(0);
    expect(weeklyDistance.at(-3)?.unplanned).toBeGreaterThan(0);
  });

  it("reproduces the Kotlin screenshot fixture's seeded history, wellness and fitness", () => {
    const { history: weeklyDistance, readiness, fitness, runs } = dashboard(world().current);
    expect(weeklyDistance.map(w => Math.round(w.easy + w.quality + w.unplanned))).toEqual([28, 25, 34, 20, 32, 16, 27, 32, 24, 30, 30, 27, 4]);
    expect(weeklyDistance.at(-2)?.quality).toBeCloseTo(6.2, 1);
    expect(readiness?.verdict).toBe("Ready");
    expect(readiness?.rows.map(r => r.value)).toEqual(["60 ms", "48 bpm", "7h 29m"]);
    const now = fitness.current!;
    expect([Math.round(now.fitness), Math.round(now.fatigue)]).toEqual([48, 55]);
    expect(runs.slice(0, 2).map(r => [r.day, r.miles.toFixed(1), r.heartRate])).toEqual([["2026-12-08", "3.9", 142], ["2026-12-06", "9.7", 150]]);
  });

  it("isolates workouts by athlete, rejects stale moves and restores deleted workouts", async () => {
    const w = world();
    const today = w.today;
    const before = w.current.athlete.workouts.find(x => x.day === today)!;
    const target = addDays(today, 1);
    await expect(w.service.checkMove(before.id, today)).rejects.toThrow("Choose a different date.");
    const review = await w.service.checkMove(before.id, target);
    expect(review.swap?.day).toBe(target);
    await w.service.moveWorkout(review, review.warnings.length ? "Fits my week" : undefined);
    expect(w.current.athlete.workouts.find(x => x.id === before.id)?.day).toBe(target);
    expect(w.current.athlete.workouts.find(x => x.id === review.swap?.id)?.day).toBe(today);
    await expect(w.service.moveWorkout(review, "Fits my week")).rejects.toThrow("calendar changed");
    await w.service.deleteWorkout(before.id);
    expect(w.current.athlete.workouts.some(x => x.id === before.id)).toBe(false);
    await w.service.selectAthlete("i100002");
    expect(w.current.athlete.workouts.find(x => x.id === before.id)?.day).toBe(today);
    await w.service.selectAthlete("i100001");
    expect(w.current.athlete.workouts.some(x => x.id === before.id)).toBe(false);
  });

  it("creates a folder without writing the calendar, or creates and applies one without replacing loose events", async () => {
    const w = world("no-plan");
    const preview = await readyPreview(w);
    const initial = w.current.athlete.workouts;
    expect(await w.service.createPlan(false)).toMatchObject({ applied: false });
    expect(w.current.athlete.appliedPlanId).toBeNull();
    expect(w.current.athlete.workouts).toEqual(initial);
    await expect(w.service.createPlan(true)).rejects.toThrow(`A folder named "${preview.name}" already exists; choose another plan name.`);
    await readyPreview(w, "Applied copy");
    expect((await w.service.reviewReplace()).replaced).toEqual([]);
    expect(await w.service.createPlan(true)).toMatchObject({ applied: true });
    const id = w.current.athlete.plans.find(p => p.name === "Applied copy")!.id;
    expect(w.current.athlete.appliedPlanId).toBe(id);
    expect(w.current.athlete.workouts).toContainEqual(initial[0]);
    expect(w.current.athlete.workouts.some(workout => workout.planId === id)).toBe(true);
  });

  it("accepts exactly the reviewed calendar change and rejects information-only writes", async () => {
    const w = world("no-plan");
    const review = await w.service.reviewSuggestion("move");
    await expect(w.service.decideSuggestion("move", true)).rejects.toThrow("Review the suggestion again");
    await w.service.decideSuggestion("move", true, review);
    expect(w.current.athlete.workouts).toContainEqual(review.changes[0].after);
    expect(w.current.athlete.suggestions.find(s => s.id === "move")?.status).toBe("Accepted");
    await expect(w.service.decideSuggestion("info", true)).rejects.toThrow("information only");
  });

  it("keeps locked writes blocked and recovers pending writes by exact id", async () => {
    const locked = world("locked");
    const id = locked.current.athlete.workouts[0].id;
    await expect(locked.service.deleteWorkout(id)).rejects.toThrow("earlier request");
    expect(locked.current.lock).not.toBeNull();
    const pending = world("pending");
    await expect(pending.service.deleteWorkout(id)).rejects.toThrow("pending write");
    await pending.service.recover({ pendingId: "calendar-pending", action: "check" });
    expect(pending.current.athlete.recovery).toHaveLength(3);
    await pending.service.recover({
      pendingId: "calendar-pending", action: "release", attestation: { confirmed: true },
    });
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

  it("persists display-only preferences and keeps ceiling writes explicitly unavailable", async () => {
    const w = world();
    await w.service.setPreferences({ units: "Kilometres", theme: "Dark", form: "Absolute" });
    expect(w.current.preferences).toMatchObject({
      units: "Kilometres", theme: "Dark", form: "Absolute", ceiling: 47,
    });
    expect(w.current.settings?.ceiling).toMatchObject({
      editable: false,
      reason: "Volume ceiling writes are not available until plan write enablement completes.",
    });
    await expect(w.service.setCeiling({ amount: 75_000, unit: "metres" }))
      .rejects.toMatchObject({ code: "UNAVAILABLE", member: "setCeiling" });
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
    const today = world().today;
    const draft = { ...world().current.generator.draft, race: "2027-03-21", startVolume: 30, peakVolume: 45, downEvery: 4, postRaceDate: "" };
    expect(validateDraft({ ...draft, days: [1, 2] }, "Miles", true, today).errors.runs).toBe("Choose at least 4 available days.");
    expect(validateDraft({ ...draft, race: "2027-12-20" }, "Miles", true, today).errors.race).toContain("maximum is 52 weeks");
    const request = validateDraft(draft, "Kilometres", true, today).request!;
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
    const today = w.today;
    const plan = w.current.athlete.plans.find(p => p.id === w.current.athlete.appliedPlanId)!;
    const past = w.current.athlete.workouts.filter(x => x.planId === plan.id && x.day <= today);
    const count = w.current.athlete.plans.length;
    await expect(w.service.previewRealign(plan.id, today)).rejects.toThrow("The race date must be after the start date.");
    const stale = await w.service.previewRealign(plan.id, plan.request.race);
    const proposal = await w.service.previewRealign(plan.id, plan.request.race);
    expect(await w.service.realign(proposal.token)).toBeGreaterThan(0);
    await expect(w.service.realign(stale.token)).rejects.toThrow("Review the realignment again.");
    expect(w.current.athlete.suggestions.find(s => s.action === "realign")?.status).toBe("Accepted");
    const after = w.current.athlete.plans.find(p => p.id === plan.id)!;
    expect(after.name).toBe(plan.name);
    expect(w.current.athlete.plans).toHaveLength(count);
    expect(w.current.athlete.workouts.filter(x => x.planId === plan.id && x.day <= today)).toEqual(past);
    const days = w.current.athlete.workouts.filter(x => x.planId === plan.id).map(x => x.day + x.title);
    expect(new Set(days).size).toBe(days.length);
  });

  it("keeps an edited span's own dates", async () => {
    const w = world();
    const span = w.current.athlete.spans.find(s => s.note === "Autumn trip")!;
    await expect(w.service.openSpanEditor({ kind: "existing", checkedRowRef: span.id }))
      .rejects.toThrow("Time off no longer exists.");
    const ticket = await w.service.openSpanEditor({ kind: "existing", checkedRowRef: span.checkedRowRef! });
    const operation = {
      kind: "edit",
      checkedRowRef: ticket.checkedRowRef!,
      fields: { ...ticket.fields!, note: "Autumn break" },
    } as const;
    await w.service.saveSpan(operation);
    await expect(w.service.saveSpan(operation)).rejects.toThrow("Review the time off entry again.");
    expect(w.current.athlete.spans.find(s => s.id === span.id)).toMatchObject({ start: "2026-11-06", end: "2026-11-08", note: "Autumn break" });
    expect(w.current.athlete.spans.find(s => s.id === span.id)).toMatchObject({ note: "Autumn break" });
  });

  it("uses each issued intent and checked row ref at most once", async () => {
    const w = world();
    const create = await w.service.openSpanEditor({
      kind: "new", category: "HOLIDAY", first: "2026-12-21", last: "2026-12-21",
    });
    const operation = {
      kind: "create" as const,
      intentRef: create.createReportIntentRef!,
      fields: create.fields!,
    };
    await w.service.saveSpan(operation);
    await expect(w.service.saveSpan(operation)).rejects.toThrow("Review the time off entry again.");
    await expect(w.service.saveSpan({ ...operation, intentRef: "raw-event-id" }))
      .rejects.toThrow("Review the time off entry again.");

    const span = w.current.athlete.spans.find(item => item.note === "Family trip")!;
    const removal = await w.service.openSpanEditor({
      kind: "existing", checkedRowRef: span.checkedRowRef!,
    });
    await expect(w.service.deleteSpan(span.id)).rejects.toThrow("Review the time off entry again.");
    await w.service.deleteSpan(removal.checkedRowRef!);
    await expect(w.service.deleteSpan(removal.checkedRowRef!)).rejects.toThrow("Review the time off entry again.");
  });
});

describe("holder state", () => {
  it("keeps the plan draft and Suggestions filter per athlete", async () => {
    const w = world();
    await w.service.updateDraft({
      revision: w.current.generator.draftRevision,
      selectionEpoch: w.current.generator.selectionEpoch,
      draft: { ...w.current.generator.draft, name: "Kept draft" },
    });
    await w.service.setFilter("Receipts");
    await w.service.selectAthlete("i100002");
    expect(w.current.generator.draft.name).not.toBe("Kept draft");
    await w.service.selectAthlete("i100001");
    expect(w.current.generator.draft.name).toBe("Kept draft");
    expect(w.current.suggestions.filter).toBe("Receipts");
  });

  it("reports calendar week totals in miles for the UI to convert", async () => {
    const w = world();
    const week = w.current.calendar.weeks.find(x => x.days.some(d => d.day === w.today))!;
    expect(week.planned).toBeGreaterThan(week.done);
    expect(week.done).toBeGreaterThan(0);
  });

  it("previews only valid drafts and reads the generator's own figures", async () => {
    const w = world();
    const preview = await readyPreview(w);
    expect(preview.checks.total).toBeGreaterThan(0);
    expect(w.current.generator.historyWeeks).toBe(26);
    await w.service.updateDraft({
      revision: w.current.generator.draftRevision,
      selectionEpoch: w.current.generator.selectionEpoch,
      draft: { ...w.current.generator.draft, days: [0] },
    });
    expect(w.current.generator.errors.runs).toBe("Choose at least 4 available days.");
    expect(w.current.generator.preview.status).toBe("waiting");
  });
});
