<script lang="ts" module>
  export const INVALID_DATE_MESSAGE = "Enter a date such as Mon 14 Dec 2026, or pick it from the calendar.";
  export const UNAVAILABLE_DATE_MESSAGE = "This date can't be chosen here; the calendar shows the dates that can.";
</script>

<script lang="ts">
  import { useToday } from "../clock";
  import { addDays, displayDate, monthGrid, monthLabel, monthStart, parseDay, parseDisplayDate, stepMonth, weekdays } from "../dates";
  import type { Day } from "../dates";
  import { untrack } from "svelte";
  import Icon from "./Icon.svelte";

  let { label, value = $bindable(""), min, max, error, help, onblur, openPicker = false, refusal }: {
    label: string; value?: string; min?: Day; max?: Day; required?: boolean; error?: string; help?: string;
    onblur?: () => void; openPicker?: boolean; refusal?: (day: Day) => string;
  } = $props();

  const id = $props.id();
  const clock = useToday();
  const today = $derived(clock());
  const shown = (day: string) => { const parsed = parseDay(day); return parsed ? displayDate(parsed) : ""; };
  let committed = $state(value);
  let text = $state(shown(value));
  let typedError = $state<string>();
  let left = $state(false);
  let dialog = $state<HTMLDialogElement>();
  let month = $state(untrack(() => monthStart(parseDay(value) ?? today)));
  let chosen = $state<Day>();
  const selectable = (day: Day) => (!min || day >= min) && (!max || day <= max);
  const message = $derived((left ? typedError : undefined) ?? error);

  $effect.pre(() => {
    if (value !== committed) { committed = value; text = shown(value); typedError = undefined; }
  });

  function type(event: Event & { currentTarget: HTMLInputElement }) {
    text = event.currentTarget.value;
    typedError = undefined;
    if (!text.trim()) return;
    const day = parseDisplayDate(text);
    if (!day) { typedError = INVALID_DATE_MESSAGE; return; }
    if (day === committed) return;
    if (!selectable(day)) { typedError = refusal?.(day) ?? UNAVAILABLE_DATE_MESSAGE; return; }
    committed = day;
    value = day;
  }
  function settle() {
    left = true;
    if (!typedError) text = shown(committed);
  }
  function open() {
    chosen = parseDay(committed) ?? undefined;
    month = monthStart(chosen ?? (selectable(today) ? today : min ?? max ?? today));
    dialog?.showModal();
    queueMicrotask(() => dialog?.querySelector<HTMLButtonElement>("button[data-focus]")?.focus());
  }
  function pick() {
    if (chosen) { committed = chosen; value = chosen; text = displayDate(chosen); typedError = undefined; }
    dialog?.close();
  }
  function arrows(event: KeyboardEvent, day: Day) {
    const step = { ArrowLeft: -1, ArrowRight: 1, ArrowUp: -7, ArrowDown: 7 }[event.key];
    if (!step) return;
    event.preventDefault();
    const next = addDays(day, step);
    if (!next.startsWith(month.slice(0, 7))) month = monthStart(next);
    chosen = selectable(next) ? next : chosen;
    queueMicrotask(() => dialog?.querySelector<HTMLButtonElement>(`button[data-day="${next}"]`)?.focus());
  }
  $effect(() => { if (openPicker) untrack(open); });
</script>

<div class="field date-field">
  <label for={id}>{label}</label>
  <div class="date-input">
    <input {id} type="text" inputmode="text" autocomplete="off" spellcheck="false" placeholder="Choose a date" value={text}
      oninput={type} onblur={() => { settle(); onblur?.(); }} onkeydown={(e) => { if (e.key === "Enter") settle(); }}
      aria-invalid={message ? true : undefined} aria-describedby={message || help ? `${id}-note` : undefined} />
    <button type="button" class="pick" aria-label="Pick a date" title="Pick a date" onclick={open}><Icon name="Calendar" /></button>
  </div>
  {#if message}<small id={`${id}-note`} class="error">{message}</small>{:else if help}<small id={`${id}-note`}>{help}</small>{/if}
</div>

<dialog bind:this={dialog} class="picker" aria-labelledby={`${id}-picker`} onclose={() => chosen = undefined}>
  <div class="picker-head">
    <h2 id={`${id}-picker`} class="caption">Pick a date</h2>
    <p class="picker-chosen">{chosen ? displayDate(chosen) : "No date chosen"}</p>
  </div>
  <div class="row picker-month">
    <strong aria-live="polite">{monthLabel(month)}</strong>
    <span class="row">
      <button type="button" class="icon" aria-label="Previous month" onclick={() => month = stepMonth(month, -1)}><Icon name="Previous" /></button>
      <button type="button" class="icon" aria-label="Next month" onclick={() => month = stepMonth(month, 1)}><Icon name="Next" /></button>
    </span>
  </div>
  <div class="picker-grid" role="grid" aria-label={monthLabel(month)}>
    <div role="row" class="picker-row">{#each weekdays as name (name)}<span role="columnheader" class="caption">{name.slice(0, 2)}</span>{/each}</div>
    {#each Array.from({ length: monthGrid(month).length / 7 }, (_, i) => monthGrid(month).slice(i * 7, i * 7 + 7)) as week (week[0])}
      <div role="row" class="picker-row">
        {#each week as day (day)}
          {#if day.startsWith(month.slice(0, 7))}
            <button type="button" role="gridcell" data-day={day} aria-selected={chosen === day}
              data-focus={(chosen ? chosen === day : day === today) || undefined}
              tabindex={(chosen ? chosen === day : day === today) ? 0 : -1}
              class={{ chosen: chosen === day, today: day === today }} disabled={!selectable(day)}
              aria-label={displayDate(day)} onclick={() => chosen = day} onkeydown={(e) => arrows(e, day)}>{Number(day.slice(-2))}</button>
          {:else}<span role="gridcell"></span>{/if}
        {/each}
      </div>
    {/each}
  </div>
  <div class="row picker-actions">
    <button type="button" class="ghost" onclick={() => dialog?.close()}>Cancel</button>
    <button type="button" class="primary" disabled={!chosen} onclick={pick}>OK</button>
  </div>
</dialog>

<style>
  .date-field { display: grid; gap: 6px; }
  .date-input { position: relative; display: flex; }
  .date-input input { flex: 1; padding-right: 44px; }
  .pick { position: absolute; right: 2px; top: 50%; transform: translateY(-50%); border: 0; background: transparent; min-height: 36px; min-width: 36px; padding: 0; display: grid; place-items: center; color: var(--secondary); border-radius: 50%; }
  .picker { width: min(340px, calc(100vw - 24px)); padding: 18px; border: 1px solid var(--border); border-radius: 16px; background: var(--panel); color: var(--ink); }
  .picker::backdrop { background: #05050c88; }
  .picker-head { display: grid; gap: 4px; margin-bottom: 12px; }
  .picker-head h2 { margin: 0; }
  .picker-chosen { margin: 0; font-size: 1.35rem; font-weight: 650; }
  .picker-month { justify-content: space-between; margin-bottom: 6px; }
  .picker-grid { display: grid; gap: 2px; }
  .picker-row { display: grid; grid-template-columns: repeat(7, 1fr); gap: 2px; text-align: center; }
  .picker-row .caption { padding: 6px 0; }
  .picker-row button { min-height: 40px; min-width: 0; padding: 0; border: 0; border-radius: 50%; background: transparent; font-variant-numeric: tabular-nums; }
  .picker-row button.today { box-shadow: inset 0 0 0 1px var(--accent); }
  .picker-row button.chosen, .picker-row button.chosen:hover:enabled { background: var(--accent); color: var(--on-accent); font-weight: 650; }
  .picker-row button:disabled { opacity: .35; }
  .picker-actions { justify-content: flex-end; margin-top: 12px; }
</style>
