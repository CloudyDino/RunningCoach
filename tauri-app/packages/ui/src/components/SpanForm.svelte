<script lang="ts">
  import { untrack } from "svelte";
  import { displayDate, parseDay, today } from "../dates";
  import type { Day } from "../dates";
  import type { Availability, Services, Span, SpanKind } from "../services/types";
  import DateField from "./DateField.svelte";
  let { services, first = today, last = first, span, spans = [], initialKind = "Holiday", report = false, close }: {
    services: Services; first?: Day; last?: Day; span?: Span; spans?: Span[];
    initialKind?: SpanKind; report?: boolean; close: () => void;
  } = $props();
  let start = $state<string>(untrack(() => span?.start ?? first));
  let end = $state<string>(untrack(() => span?.end ?? last));
  let kind = $state<SpanKind>(untrack(() => span?.kind ?? initialKind));
  let availability = $state<Availability>(untrack(() => span?.availability ?? "Unavailable"));
  let cap = $state<number | undefined>(untrack(() => span?.cap || undefined));
  let note = $state(untrack(() => span?.note ?? ""));
  let busy = $state(false);
  let error = $state("");
  const overlaps = $derived(spans.filter(s => s.id !== span?.id && start <= s.end && s.start <= end));

  async function save(event: SubmitEvent) {
    event.preventDefault();
    const from = parseDay(start);
    const to = report ? today : parseDay(end);
    if (!from || !to) { error = "Choose a date."; return; }
    if (to < from) { error = "The end date must be on or after the start date."; return; }
    busy = true;
    error = "";
    try {
      await services.saveSpan({ start: from, end: to, kind, availability, cap: cap ?? 0, note: note.trim(),
        ongoing: report || span?.ongoing }, span?.id);
      close();
    } catch (e) { error = (e as Error).message; }
    finally { busy = false; }
  }
</script>

<form class="stack" onsubmit={save}>
  {#if report}<p class="muted">Reporting one pauses quality sessions and adds return-to-run suggestions.</p>{/if}
  <label class="field">Type
    <select bind:value={kind}>
      {#if !report}<option>Away</option><option>Holiday</option>{/if}
      <option>Injury</option><option>Illness</option>
    </select>
  </label>
  <div class="columns">
    <DateField label={report ? "Start date" : "First day"} bind:value={start} max={report ? today : undefined} />
    {#if !report}<DateField label="Last day" bind:value={end} />{/if}
  </div>
  <label class="field">Availability
    <select bind:value={availability}>
      <option value="Normal">{report ? "Keep training available" : "Normal"}</option>
      {#if !report}<option>Limited</option>{/if}
      <option value="Unavailable">{report ? "Mark unavailable" : "Unavailable"}</option>
    </select>
  </label>
  {#if availability === "Limited"}
    <label class="field">Max minutes per day <input type="number" min="1" bind:value={cap} placeholder="No cap" /></label>
  {/if}
  <label class="field">Note <input bind:value={note} placeholder={report ? "For example: sore left calf" : "Optional"} /></label>
  {#if overlaps.length && !report}
    <p class="notice warning">Overlaps: {overlaps.map(s => `${s.kind} · ${displayDate(s.start)}`).join(", ")}</p>
  {/if}
  {#if error}<p role="alert" class="error">{error}</p>{/if}
  <div class="row"><button class="primary" disabled={busy}>{report ? "Report" : "Save"}</button>
    <button type="button" class="ghost" onclick={close} disabled={busy}>Cancel</button></div>
</form>
