import { getContext, setContext } from "svelte";
import type { Snippet } from "svelte";

/** What a screen adds to the shell's page heading, as Kotlin screens pass their title, detail and actions to the shell. */
export class PageHeader {
  title = $state<string>();
  detail = $state<string>();
  /** Replaces the athlete name beside the title, as Kotlin's "for Alex Rivera" on New plan. */
  context = $state<string>();
  /** Actions before Refresh, as Kotlin's Plan header puts its history note and Realign there. */
  tools = $state<Snippet>();
  leading = $state<Snippet>();
  actions = $state<Snippet>();
}

const KEY = Symbol("page-header");
export const providePageHeader = () => setContext(KEY, new PageHeader());

/** Sets the heading while the calling screen is mounted; [read] runs in an effect so it follows the screen's state. */
export function usePageHeader(read: () => Partial<Pick<PageHeader, "title" | "detail" | "context" | "leading" | "tools" | "actions">>) {
  const header = getContext<PageHeader | undefined>(KEY);
  if (!header) return;
  $effect(() => {
    const next = read();
    header.title = next.title;
    header.detail = next.detail;
    header.context = next.context;
    header.tools = next.tools;
    header.leading = next.leading;
    header.actions = next.actions;
  });
  $effect(() => () => {
    header.title = header.detail = header.context = undefined;
    header.leading = header.tools = header.actions = undefined;
  });
}

const MINUTE = 60_000;
/** "Updated just now", "Updated 5 min ago", "Updated 2 h ago", as Kotlin's updatedText. */
export function updatedText(at: number, now: number) {
  const minutes = Math.floor(Math.max(0, now - at) / MINUTE);
  return minutes < 1 ? "Updated just now" : minutes < 60 ? `Updated ${minutes} min ago` : `Updated ${Math.floor(minutes / 60)} h ago`;
}
