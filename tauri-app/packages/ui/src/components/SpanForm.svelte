<script lang="ts">
  import { onMount, untrack } from "svelte";
  import { useToday } from "../clock";
  import { displayDate, parseDay, shortDate, weekday, weekdays } from "../dates";
  import type { Day } from "../dates";
  import {
    openSpanEditorPolicy, validateSpanSave, type OpenSpanEditor, type SpanEditorDraft,
  } from "../services/spanEditor";
  import type { Availability, Services, Span, SpanKind } from "../services/types";
  import DateField from "./DateField.svelte";
  import Segmented from "./Segmented.svelte";
  let { services, first, last, span, spans = [], initialKind = "Holiday", report = false, calendar = false, close }: {
    services: Services; first?: Day; last?: Day; span?: Span; spans?: Span[];
    initialKind?: SpanKind; report?: boolean; calendar?: boolean; close: () => void;
  } = $props();
  const today = useToday();
  let start = $state<string>(untrack(() => span?.start ?? first ?? today()));
  let end = $state<string>(untrack(() => span?.end ?? last ?? first ?? today()));
  let kind = $state<SpanKind>(untrack(() => span?.kind ?? initialKind));
  let availability = $state<Availability>(untrack(() => span?.availability ?? "Unavailable"));
  let cap = $state<number | undefined>(untrack(() => span?.cap || undefined));
  let note = $state(untrack(() => span?.note ?? ""));
  let busy = $state(false);
  let error = $state("");
  let editor = $state<OpenSpanEditor>();
  // A new span follows the range dragged on the calendar while it's open; an edited span keeps its own dates.
  $effect(() => {
    if (span) return;
    if (first) start = first;
    if (last ?? first) end = last ?? first!;
  });
  const overlaps = $derived(spans.filter(s => s.id !== span?.id && start <= s.end && s.start <= end));
  const calendarKinds: readonly SpanKind[] = ["Illness", "Injury", "Holiday"];
  const availabilities: readonly Availability[] = ["Unavailable", "Limited", "Normal"];
  const kindLabels: Partial<Record<SpanKind, string>> = { Illness: "Sick", Injury: "Injured" };
  const dayMonth = (day: Day) => `${weekdays[weekday(day)]} ${shortDate(day)}`;

  onMount(() => {
    let active = true;
    busy = true;
    const category: "SICK" | "INJURED" | "HOLIDAY" =
      kind === "Illness" ? "SICK" : kind === "Injury" ? "INJURED" : "HOLIDAY";
    const from = parseDay(start);
    const to = report ? today() : parseDay(end);
    const target = span?.checkedRowRef
      ? { kind: "existing" as const, checkedRowRef: span.checkedRowRef }
      : from && to
        ? { kind: "new" as const, category, first: from, last: to }
        : null;
    if (span && !span.checkedRowRef) {
      error = "Review the time off entry again.";
      busy = false;
      return;
    }
    if (!target) {
      error = "Choose a date.";
      busy = false;
      return;
    }
    void services.openSpanEditor(target).then(value => {
      if (!active) return;
      editor = openSpanEditorPolicy(value);
    }).catch(e => {
      if (active) error = (e as Error).message;
    }).finally(() => {
      if (active) busy = false;
    });
    return () => { active = false; };
  });

  async function save(event: SubmitEvent) {
    event.preventDefault();
    const from = parseDay(start);
    const to = report ? today() : parseDay(end);
    if (!from || !to) { error = "Choose a date."; return; }
    if (to < from) { error = "The end date must be on or after the start date."; return; }
    busy = true;
    error = "";
    try {
      const category = kind === "Illness" ? "SICK" : kind === "Injury" ? "INJURED" : "HOLIDAY";
      const action = span ? "edit" : report ? "report" : "create";
      if (!editor) throw new Error("Review the time off entry again.");
      const draft: SpanEditorDraft = {
        category,
        first: from,
        last: to,
        availability: availability.toUpperCase() as "NORMAL" | "LIMITED" | "UNAVAILABLE",
        minutes: cap == null ? "" : String(cap),
        minutesTouched: cap !== (editor.original.capSec == null ? undefined : editor.original.capSec / 60),
        name: editor.original.name,
        note,
      };
      const result = await services.saveSpan(validateSpanSave(editor, draft, action));
      if (!["saved", "alreadyThere"].includes(result.kind)) {
        throw new Error("message" in result ? result.message : "reason" in result ? result.reason : "The span needs another review.");
      }
      close();
    } catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

<form class="stack" onsubmit={save}>
  {#if report}<p class="muted">Reporting one pauses quality sessions and adds return-to-run suggestions.</p>{/if}
  {#if calendar}
    <Segmented legend="Type" options={calendarKinds} labels={kindLabels} bind:value={kind} />
  {:else}
    <label class="field">Type
      <select bind:value={kind}>
        {#if !report}<option>Away</option><option>Holiday</option>{/if}
        <option>Injury</option><option>Illness</option>
      </select>
    </label>
  {/if}
  <fieldset class="stack dates">
    {#if calendar}<legend>Dates</legend>{/if}
    <DateField label={report ? "Start date" : "First day"} bind:value={start} max={report ? today() : undefined} />
    {#if !report}<DateField label="Last day" bind:value={end} />{/if}
  </fieldset>
  {#if calendar}
    <Segmented legend="Availability" options={availabilities} labels={{ Normal: "Available" }} bind:value={availability} />
  {:else}
    <label class="field">Availability
      <select bind:value={availability}>
        <option value="Normal">{report ? "Keep training available" : "Normal"}</option>
        {#if !report}<option>Limited</option>{/if}
        <option value="Unavailable">{report ? "Mark unavailable" : "Unavailable"}</option>
      </select>
    </label>
  {/if}
  {#if availability === "Limited"}
    <label class="field">Max minutes per day <span class="suffixed"><input type="number" min="1" bind:value={cap} placeholder="No cap" /><small>min</small></span></label>
  {/if}
  <label class="field">Note <input bind:value={note} placeholder={report ? "For example: sore left calf" : "Optional"} /></label>
  {#if overlaps.length && !report}
    <small class="warning">Overlaps: {overlaps.map(s => `${kindLabels[s.kind] ?? s.kind}${s.note ? ` · ${s.note}` : ""}, ${calendar ? `${dayMonth(s.start)} – ${dayMonth(s.end)}` : displayDate(s.start)}`).join("; ")}</small>
  {/if}
  {#if error}<p role="alert" class="error">{error}</p>{/if}
  <div class="row"><button class="primary" disabled={busy || !editor}>{report ? "Report" : "Save"}</button>
    <button type="button" class="ghost" onclick={close} disabled={busy}>Cancel</button></div>
</form>

<style>
  .dates legend { font-size: .86rem; font-weight: 600; margin-bottom: 4px; }
  .suffixed { position: relative; display: block; }
  .suffixed input { width: 100%; padding-right: 44px; }
  .suffixed small { position: absolute; right: 12px; top: 50%; transform: translateY(-50%); }
  .warning { color: var(--secondary); }
</style>
