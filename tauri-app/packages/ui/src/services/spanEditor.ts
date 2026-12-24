import type { Day } from "../dates";
import type { SpanEditorTicket, SpanFields, SpanSaveOperation } from "./types";

export interface SpanEditorDraft {
  category: SpanFields["category"];
  first: Day;
  last: Day;
  availability: SpanFields["availability"];
  minutes: string;
  minutesTouched: boolean;
  name: string;
  note: string;
}

export interface OpenSpanEditor {
  ticket: SpanEditorTicket;
  original: SpanFields;
  draft: SpanEditorDraft;
}

export function openSpanEditorPolicy(ticket: SpanEditorTicket): OpenSpanEditor {
  if (ticket.refusal) throw new Error(ticket.refusal.reason);
  if (!ticket.fields) throw new Error("This editor is no longer valid; open it again.");
  const fields = ticket.fields;
  return {
    ticket,
    original: fields,
    draft: {
      category: fields.category,
      first: fields.first,
      last: fields.last,
      availability: fields.availability,
      minutes: fields.capSec == null ? "" : String(fields.capSec / 60),
      minutesTouched: false,
      name: fields.name,
      note: fields.note ?? "",
    },
  };
}

export function validateSpanSave(
  editor: OpenSpanEditor,
  draft: SpanEditorDraft,
  saveKind: "create" | "report" | "edit",
): SpanSaveOperation {
  const { ticket, original } = editor;
  if (!ticket.allowedActions.includes(saveKind)) {
    throw new Error("That action is not available for this entry.");
  }
  if (draft.last < draft.first) throw new Error("The last day is before the first day.");
  const inclusiveDays = Math.floor((Date.parse(`${draft.last}T00:00:00Z`) - Date.parse(`${draft.first}T00:00:00Z`)) / 86400000) + 1;
  if (inclusiveDays > 366) throw new Error("Keep it to 366 days or fewer.");
  let capSec = original.capSec;
  if (draft.availability === "LIMITED" && draft.minutesTouched) {
    const minutesText = draft.minutes.trim();
    const minutes = Number(minutesText);
    if (minutesText && (!Number.isInteger(minutes) || minutes < 1 || minutes > 600)) {
      throw new Error("Enter whole minutes from 1 to 600, or leave it blank.");
    }
    capSec = minutesText ? minutes * 60 : undefined;
  } else if (draft.availability !== "LIMITED") capSec = undefined;
  const enteredName = draft.name.trim();
  const originalDefaultName = categoryName(original.category);
  const name = draft.category !== original.category && enteredName === originalDefaultName
    ? categoryName(draft.category)
    : enteredName;
  const fields: SpanFields = {
    category: draft.category,
    first: draft.first,
    last: draft.last,
    availability: draft.availability,
    ...(capSec == null ? {} : { capSec }),
    name,
    note: draft.note.trim() || undefined,
  };
  if (!fields.name) throw new Error("Enter a name.");
  if (saveKind === "edit") {
    if (!ticket.checkedRowRef) throw new Error("Review the time off entry again.");
    return { kind: "edit", checkedRowRef: ticket.checkedRowRef, fields };
  }

  function categoryName(category: SpanFields["category"]): string {
    return category === "SICK" ? "Sick" : category === "INJURED" ? "Injured" : "Holiday";
  }
  if (!ticket.createReportIntentRef) throw new Error("Review the time off entry again.");
  return { kind: saveKind, intentRef: ticket.createReportIntentRef, fields };
}

export function validateSpanDelete(editor: OpenSpanEditor): string {
  if (!editor.ticket.allowedActions.includes("delete") || !editor.ticket.checkedRowRef) {
    throw new Error("That delete is not available for this entry.");
  }
  return editor.ticket.checkedRowRef;
}

export function validateSpanResolve(
  editor: OpenSpanEditor,
  resolvedOn: Day,
  today: Day,
): { checkedRowRef: string; resolvedOn: Day } {
  if (!editor.ticket.allowedActions.includes("resolve") || !editor.ticket.checkedRowRef) {
    throw new Error("That resolution is not available for this entry.");
  }
  if (resolvedOn < editor.original.first || resolvedOn < editor.draft.first) {
    throw new Error("The resolved date is before the start date.");
  }
  if (resolvedOn > today) {
    throw new Error("The resolved date is after the athlete's local today.");
  }
  return { checkedRowRef: editor.ticket.checkedRowRef, resolvedOn };
}
