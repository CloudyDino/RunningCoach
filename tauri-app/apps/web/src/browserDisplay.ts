import {
  DISPLAY_KEY,
  hasKeys,
  isObject,
  parseJson,
  storageRead,
  storageWrite,
  type KeyValueStore,
} from "./browserStorage";

export const DISPLAY_SCHEMA_VERSION = 1;

export type BrowserDisplayUnits = "MILES" | "KILOMETRES";
export type BrowserDisplayTheme = "SYSTEM" | "LIGHT" | "DARK";
export type BrowserDisplayForm = "FOLLOW_INTERVALS" | "PERCENT_OF_FITNESS" | "ABSOLUTE";

export interface SavedBrowserDisplay {
  units: BrowserDisplayUnits | null;
  theme: BrowserDisplayTheme;
  formDisplay: BrowserDisplayForm;
}

interface BrowserDisplayRecord extends SavedBrowserDisplay {
  schemaVersion: typeof DISPLAY_SCHEMA_VERSION;
}

const defaults = (): SavedBrowserDisplay => ({
  units: null,
  theme: "SYSTEM",
  formDisplay: "FOLLOW_INTERVALS",
});

function decodeDisplay(text: string | null): SavedBrowserDisplay {
  const value = parseJson(text);
  if (!isObject(value)
    || !hasKeys(value, ["schemaVersion", "units", "theme", "formDisplay"])
    || value.schemaVersion !== DISPLAY_SCHEMA_VERSION
    || !(value.units === null || value.units === "MILES" || value.units === "KILOMETRES")
    || !(value.theme === "SYSTEM" || value.theme === "LIGHT" || value.theme === "DARK")
    || !(value.formDisplay === "FOLLOW_INTERVALS"
      || value.formDisplay === "PERCENT_OF_FITNESS"
      || value.formDisplay === "ABSOLUTE")) return defaults();
  return { units: value.units, theme: value.theme, formDisplay: value.formDisplay };
}

export class BrowserDisplay {
  static readonly DISPLAY_KEY = DISPLAY_KEY;

  constructor(private readonly storage: KeyValueStore) {}

  load(): SavedBrowserDisplay {
    return decodeDisplay(storageRead(this.storage, DISPLAY_KEY));
  }

  units(): BrowserDisplayUnits | null {
    return this.load().units;
  }

  theme(): BrowserDisplayTheme {
    return this.load().theme;
  }

  formDisplay(): BrowserDisplayForm {
    return this.load().formDisplay;
  }

  save(value: SavedBrowserDisplay): void {
    const record: BrowserDisplayRecord = {
      schemaVersion: DISPLAY_SCHEMA_VERSION,
      ...value,
    };
    storageWrite(this.storage, DISPLAY_KEY, JSON.stringify(record));
  }

  saveUnits(units: BrowserDisplayUnits): void {
    this.save({ ...this.load(), units });
  }

  saveTheme(theme: BrowserDisplayTheme): void {
    this.save({ ...this.load(), theme });
  }

  saveFormDisplay(formDisplay: BrowserDisplayForm): void {
    this.save({ ...this.load(), formDisplay });
  }

  clear(): void {
    storageWrite(this.storage, DISPLAY_KEY, null);
  }
}
