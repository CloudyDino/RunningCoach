import {
  ACCOUNT_KEY,
  REMEMBER_KEY,
  hasKeys,
  isObject,
  parseJson,
  replaceStorageValues,
  storageRead,
  type KeyValueStore,
} from "./browserStorage";

export const ACCOUNT_SCHEMA_VERSION = 1;
export const API_KEY_ACCOUNT = "intervals-api-key";
export const OAUTH_TOKEN_ACCOUNT = "intervals-oauth-token";

export interface StoredSecret {
  account: string;
  value: string;
  ownerId: string | null;
}

export interface BrowserAccount {
  ownerId: string | null;
  coachedIds: readonly string[];
  names: Readonly<Record<string, string>>;
  oauth: boolean;
}

export interface BrowserAccountRecord extends BrowserAccount {
  schemaVersion: typeof ACCOUNT_SCHEMA_VERSION;
  secret?: StoredSecret;
  pending?: StoredSecret;
}

export interface BrowserCredentialPort {
  locationLabel(): string;
  remember(): boolean;
  setRemember(remember: boolean): void;
  readSecret(account: string): string | null;
  writeSecret(account: string, secret: string): void;
  deleteSecret(account: string): void;
  loadAccount(): BrowserAccount;
  saveAccount(account: BrowserAccount): BrowserAccount;
}

function blankAccount(): BrowserAccount {
  return { ownerId: null, coachedIds: [], names: {}, oauth: false };
}

function emptyRecord(): BrowserAccountRecord {
  return { schemaVersion: ACCOUNT_SCHEMA_VERSION, ...blankAccount() };
}

function readSecret(value: unknown): StoredSecret | undefined {
  if (!isObject(value)
    || !hasKeys(value, ["account", "value", "ownerId"])
    || typeof value.account !== "string"
    || typeof value.value !== "string"
    || !(value.ownerId === null || typeof value.ownerId === "string")
    || value.account.length === 0
    || value.value.length === 0) return undefined;
  return { account: value.account, value: value.value, ownerId: value.ownerId };
}

function decodeAccount(
  text: string | null,
  allowPending: boolean,
): BrowserAccountRecord | undefined {
  const value = parseJson(text);
  if (!isObject(value)
    || !hasKeys(
      value,
      ["schemaVersion", "ownerId", "coachedIds", "names", "oauth"],
      ["secret", "pending"],
    )
    || value.schemaVersion !== ACCOUNT_SCHEMA_VERSION
    || !(value.ownerId === null || (typeof value.ownerId === "string" && value.ownerId.trim().length > 0))
    || !Array.isArray(value.coachedIds)
    || !value.coachedIds.every(id => typeof id === "string" && id.trim().length > 0)
    || !isObject(value.names)
    || !Object.values(value.names).every(name => typeof name === "string")
    || typeof value.oauth !== "boolean") return undefined;

  const secret = value.secret === undefined ? undefined : readSecret(value.secret);
  if (value.secret !== undefined && secret === undefined) return undefined;
  const pending = value.pending === undefined ? undefined : readSecret(value.pending);
  if ((value.pending !== undefined && pending === undefined)
    || (!allowPending && pending !== undefined)
    || (pending !== undefined && pending.ownerId !== null)) return undefined;

  return {
    schemaVersion: ACCOUNT_SCHEMA_VERSION,
    ownerId: value.ownerId,
    coachedIds: [...value.coachedIds],
    names: Object.fromEntries(
      Object.entries(value.names).map(([id, name]) => [id, name as string]),
    ),
    oauth: value.oauth,
    ...(secret === undefined ? {} : { secret }),
    ...(pending === undefined ? {} : { pending }),
  };
}

function accountOf(record: BrowserAccountRecord): BrowserAccount {
  return {
    ownerId: record.ownerId,
    coachedIds: [...record.coachedIds],
    names: { ...record.names },
    oauth: record.oauth,
  };
}

function signedIn(record: BrowserAccountRecord): boolean {
  return record.ownerId !== null
    && record.secret !== undefined
    && record.secret.ownerId === record.ownerId;
}

function anonymous(record: BrowserAccountRecord): BrowserAccountRecord {
  const names = { ...record.names };
  if (record.ownerId !== null) delete names[record.ownerId];
  return {
    schemaVersion: ACCOUNT_SCHEMA_VERSION,
    ownerId: null,
    coachedIds: [],
    names,
    oauth: false,
  };
}

function forPersistent(record: BrowserAccountRecord): BrowserAccountRecord {
  const { pending: _pending, ...persisted } = record;
  return persisted;
}

export class BrowserCredentialStore {
  static readonly RECORD_KEY = ACCOUNT_KEY;
  static readonly REMEMBER_KEY = REMEMBER_KEY;

  constructor(
    private readonly session: KeyValueStore,
    private readonly persistent: KeyValueStore,
  ) {}

  wasmPort(): BrowserCredentialPort {
    return {
      locationLabel: () => this.locationLabel,
      remember: () => this.remember,
      setRemember: remember => this.setRemember(remember),
      readSecret: account => this.read(account),
      writeSecret: (account, secret) => this.write(account, secret),
      deleteSecret: account => this.delete(account),
      loadAccount: () => this.loadAccount(),
      saveAccount: account => this.updateAccount(() => account),
    };
  }

  get remember(): boolean {
    return storageRead(this.persistent, REMEMBER_KEY) === "true";
  }

  get locationLabel(): string {
    return this.remember ? "browser storage (remembered)" : "this tab's session storage";
  }

  read(account: string): string | null {
    const record = this.current();
    if (!signedIn(record ?? emptyRecord()) || record?.secret?.account !== account) return null;
    return record.secret.value;
  }

  write(account: string, secret: string): void {
    const record = this.current() ?? emptyRecord();
    this.save({
      ...record,
      pending: { account, value: secret, ownerId: null },
    });
  }

  delete(account: string): void {
    const record = this.current();
    if (record === undefined) {
      replaceStorageValues([
        { storage: this.persistent, key: ACCOUNT_KEY, value: null },
        { storage: this.session, key: ACCOUNT_KEY, value: null },
      ]);
      return;
    }

    const signedOut: BrowserAccountRecord = {
      ...record,
      ...(record.secret?.account === account ? { secret: undefined } : {}),
      ...(record.pending?.account === account ? { pending: undefined } : {}),
    };
    const persistent = this.remember ? JSON.stringify(anonymous(signedOut)) : null;
    replaceStorageValues([
      { storage: this.persistent, key: ACCOUNT_KEY, value: persistent },
      { storage: this.session, key: ACCOUNT_KEY, value: JSON.stringify(signedOut) },
    ]);
  }

  setRemember(remember: boolean): void {
    if (!remember) {
      replaceStorageValues([
        { storage: this.persistent, key: ACCOUNT_KEY, value: null },
        { storage: this.persistent, key: REMEMBER_KEY, value: null },
      ]);
      return;
    }

    const wasRemembered = this.remember;
    const ownText = storageRead(this.session, ACCOUNT_KEY);
    const own = decodeAccount(ownText, true);
    if (own === undefined) {
      replaceStorageValues([
        ...(wasRemembered ? [] : [{ storage: this.persistent, key: ACCOUNT_KEY, value: null }]),
        { storage: this.persistent, key: REMEMBER_KEY, value: "true" },
      ]);
      return;
    }

    const persisted = JSON.stringify(forPersistent(signedIn(own) ? own : anonymous(own)));
    replaceStorageValues([
      { storage: this.persistent, key: ACCOUNT_KEY, value: persisted },
      { storage: this.persistent, key: REMEMBER_KEY, value: "true" },
    ]);
  }

  loadAccount(): BrowserAccount {
    return accountOf(this.current() ?? emptyRecord());
  }

  updateAccount(transform: (account: BrowserAccount) => BrowserAccount): BrowserAccount {
    const record = this.current() ?? emptyRecord();
    const next = transform(accountOf(record));
    const ownerId = next.ownerId?.trim() ? next.ownerId : null;
    if (ownerId === null) {
      replaceStorageValues([
        { storage: this.persistent, key: ACCOUNT_KEY, value: null },
        { storage: this.session, key: ACCOUNT_KEY, value: null },
      ]);
      return blankAccount();
    }

    const secret = record.pending === undefined
      ? record.secret
      : { ...record.pending, ownerId };
    const saved: BrowserAccountRecord = {
      schemaVersion: ACCOUNT_SCHEMA_VERSION,
      ownerId,
      coachedIds: [...next.coachedIds],
      names: { ...next.names },
      oauth: next.oauth,
      ...(secret === undefined ? {} : { secret }),
    };
    this.save(saved);
    return accountOf(saved);
  }

  private current(): BrowserAccountRecord | undefined {
    const own = storageRead(this.session, ACCOUNT_KEY);
    if (own !== null) return decodeAccount(own, true);
    if (!this.remember) return undefined;
    return decodeAccount(storageRead(this.persistent, ACCOUNT_KEY), false);
  }

  private save(record: BrowserAccountRecord): void {
    replaceStorageValues([
      {
        storage: this.session,
        key: ACCOUNT_KEY,
        value: JSON.stringify(record),
      },
      {
        storage: this.persistent,
        key: ACCOUNT_KEY,
        value: this.remember ? JSON.stringify(forPersistent(record)) : null,
      },
    ]);
  }
}
