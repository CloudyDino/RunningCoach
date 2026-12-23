export const ACCOUNT_KEY = "rc.account";
export const REMEMBER_KEY = "rc.remember";
export const DISPLAY_KEY = "rc.display";

export interface KeyValueStore {
  get(key: string): string | null;
  set(key: string, value: string): void;
  remove(key: string): void;
}

export class WebStorage implements KeyValueStore {
  constructor(private readonly storage: Pick<Storage, "getItem" | "setItem" | "removeItem">) {}

  get(key: string): string | null {
    return this.storage.getItem(key);
  }

  set(key: string, value: string): void {
    this.storage.setItem(key, value);
  }

  remove(key: string): void {
    this.storage.removeItem(key);
  }
}

export class BrowserStorageError extends Error {
  constructor(detail = "Browser storage is unavailable") {
    super(`${detail}; allow site data for this page, or try another browser`);
    this.name = "BrowserStorageError";
  }
}

export function storageRead(storage: KeyValueStore, key: string): string | null {
  try {
    return storage.get(key);
  } catch {
    throw new BrowserStorageError();
  }
}

export function storageWrite(storage: KeyValueStore, key: string, value: string | null): void {
  try {
    if (value === null) storage.remove(key);
    else storage.set(key, value);
  } catch {
    throw new BrowserStorageError();
  }
}

export interface StorageReplacement {
  storage: KeyValueStore;
  key: string;
  value: string | null;
}

/**
 * Web Storage has no multi-key transaction. Snapshot every touched value, then restore completed
 * writes before reporting a failure so a failed account update never silently splits the areas.
 */
export function replaceStorageValues(replacements: StorageReplacement[]): void {
  const before = replacements.map(replacement => ({
    ...replacement,
    value: storageRead(replacement.storage, replacement.key),
  }));
  const attempted: StorageReplacement[] = [];

  try {
    for (const replacement of replacements) {
      attempted.push(replacement);
      storageWrite(replacement.storage, replacement.key, replacement.value);
    }
  } catch (failure) {
    let rollbackFailed = false;
    for (const replacement of attempted.reverse()) {
      const original = before.find(entry =>
        entry.storage === replacement.storage && entry.key === replacement.key)?.value ?? null;
      try {
        storageWrite(replacement.storage, replacement.key, original);
      } catch {
        rollbackFailed = true;
      }
    }
    if (rollbackFailed) {
      throw new BrowserStorageError("A browser storage update failed and could not be rolled back");
    }
    throw failure;
  }
}

export function isObject(value: unknown): value is Record<string, unknown> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

export function hasKeys(
  value: Record<string, unknown>,
  required: readonly string[],
  optional: readonly string[] = [],
): boolean {
  const keys = Object.keys(value);
  return required.every(key => keys.includes(key))
    && keys.every(key => required.includes(key) || optional.includes(key));
}

export function parseJson(value: string | null): unknown | undefined {
  if (value === null) return undefined;
  try {
    return JSON.parse(value);
  } catch {
    return undefined;
  }
}
