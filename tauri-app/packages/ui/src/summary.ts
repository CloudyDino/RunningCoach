import type { Group, Suggestion } from "./services/types";

export const countOf = (n: number, noun: string) => `${n} ${n === 1 ? noun : `${noun}s`}`;
const GROUPS: Group[] = ["Calendar workouts", "Volume", "Long run", "Quality"];

/** The Dashboard's suggestions summary, as Kotlin's suggestionSummary: a row per actionable kind, then the advisory ones. */
export function suggestionSummary(suggestions: Suggestion[], limit = 3) {
  const open = suggestions.filter(s => s.status === "Open");
  const rows = GROUPS.flatMap(group => {
    const items = open.filter(s => s.group === group);
    if (!items.length) return [];
    if (items.length === 1) return [{ title: items[0].title, detail: items[0].reason }];
    const kind = group === "Calendar workouts" ? "calendar workout" : group.toLowerCase();
    return [{ title: countOf(items.length, `${kind} change`), detail: items[0].title }];
  });
  const information = open.filter(s => s.group === "For information");
  if (information.length) rows.push({ title: "For information", detail: `${countOf(information.length, "suggestion")} RunningCoach won't write` });
  return rows.slice(0, limit);
}

export const actionableCount = (suggestions: Suggestion[]) =>
  suggestions.filter(s => s.status === "Open" && s.group !== "For information").length;
