import { describe, expect, it } from "vitest";
import { BrowserCredentialStore, API_KEY_ACCOUNT, OAUTH_TOKEN_ACCOUNT } from "../../apps/web/src/browserCredentialStore";
import { BrowserDisplay } from "../../apps/web/src/browserDisplay";
import {
  ACCOUNT_KEY,
  DISPLAY_KEY,
  REMEMBER_KEY,
  BrowserStorageError,
  type KeyValueStore,
} from "../../apps/web/src/browserStorage";

class FakeStorage implements KeyValueStore {
  readonly entries = new Map<string, string>();
  denyReads = false;
  denyWrites = false;
  failWriteAt: number | undefined;
  private writes = 0;

  get mutations(): number {
    return this.writes;
  }

  get(key: string): string | null {
    if (this.denyReads) throw new Error("site data denied");
    return this.entries.get(key) ?? null;
  }

  set(key: string, value: string): void {
    this.beforeWrite();
    this.entries.set(key, value);
  }

  remove(key: string): void {
    this.beforeWrite();
    this.entries.delete(key);
  }

  seed(key: string, value: string): void {
    this.entries.set(key, value);
  }

  private beforeWrite(): void {
    this.writes += 1;
    if (this.denyWrites) throw new Error("site data denied");
    if (this.writes === this.failWriteAt) {
      this.failWriteAt = undefined;
      throw new Error("one write failed");
    }
  }
}

const account = {
  ownerId: "owner-1",
  coachedIds: ["athlete-2"],
  names: { "owner-1": "Coach profile", "athlete-2": "Runner profile" },
  oauth: false,
};

function connect(store: BrowserCredentialStore, value = "synthetic-key"): void {
  store.write(API_KEY_ACCOUNT, value);
  store.updateAccount(() => account);
}

describe("browser account persistence", () => {
  it("stays in session storage by default and writes a versioned rc record", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);

    connect(store);

    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-key");
    expect(store.remember).toBe(false);
    expect(store.locationLabel).toBe("this tab's session storage");
    expect(persistent.entries).toEqual(new Map());
    expect(JSON.parse(session.entries.get(ACCOUNT_KEY)!)).toMatchObject({
      schemaVersion: 1,
      ownerId: "owner-1",
      coachedIds: ["athlete-2"],
      names: account.names,
      oauth: false,
      secret: {
        account: API_KEY_ACCOUNT,
        value: "synthetic-key",
        ownerId: "owner-1",
      },
    });

    const reopened = new BrowserCredentialStore(new FakeStorage(), persistent);
    expect(reopened.read(API_KEY_ACCOUNT)).toBeNull();
    expect(reopened.loadAccount().ownerId).toBeNull();
  });

  it("binds a staged secret only when an owner commits and treats an owner mismatch as signed out", () => {
    const session = new FakeStorage();
    const store = new BrowserCredentialStore(session, new FakeStorage());

    store.updateAccount(() => account);
    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    store.write(API_KEY_ACCOUNT, "synthetic-key");
    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    store.updateAccount(current => current);
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-key");

    const changed = JSON.parse(session.entries.get(ACCOUNT_KEY)!);
    changed.secret.ownerId = "owner-other";
    session.seed(ACCOUNT_KEY, JSON.stringify(changed));
    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    expect(store.loadAccount().ownerId).toBe("owner-1");
    expect(store.read(OAUTH_TOKEN_ACCOUNT)).toBeNull();
  });

  it("uses an own-tab record or one remembered record, never a merge", () => {
    const persistent = new FakeStorage();
    const remembered = new BrowserCredentialStore(new FakeStorage(), persistent);
    remembered.setRemember(true);
    connect(remembered);

    const own = new FakeStorage();
    own.seed(ACCOUNT_KEY, JSON.stringify({
      schemaVersion: 1,
      ownerId: "other-owner",
      coachedIds: [],
      names: { "other-owner": "Other profile" },
      oauth: false,
    }));
    const store = new BrowserCredentialStore(own, persistent);

    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    expect(store.loadAccount()).toEqual({
      ownerId: "other-owner",
      coachedIds: [],
      names: { "other-owner": "Other profile" },
      oauth: false,
    });
  });

  it.each([
    ["corrupt", "{not json"],
    ["unknown schema", JSON.stringify({ ...account, schemaVersion: 2 })],
  ])("reads a %s own-tab record as signed out without borrowing remembered data", (_label, value) => {
    const persistent = new FakeStorage();
    const remembered = new BrowserCredentialStore(new FakeStorage(), persistent);
    remembered.setRemember(true);
    connect(remembered);

    const own = new FakeStorage();
    own.seed(ACCOUNT_KEY, value);
    const store = new BrowserCredentialStore(own, persistent);
    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    expect(store.loadAccount().ownerId).toBeNull();
  });

  it("never writes a pending secret to persistent storage and preserves the working secret", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store, "synthetic-current");

    store.write(API_KEY_ACCOUNT, "synthetic-next");

    expect(persistent.entries.get(ACCOUNT_KEY)).toContain("synthetic-current");
    expect(persistent.entries.get(ACCOUNT_KEY)).not.toContain("synthetic-next");
    expect(persistent.entries.get(ACCOUNT_KEY)).not.toContain('"pending"');
    expect(new BrowserCredentialStore(new FakeStorage(), persistent).read(API_KEY_ACCOUNT))
      .toBe("synthetic-current");
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-current");

    store.updateAccount(current => current);
    expect(persistent.entries.get(ACCOUNT_KEY)).toContain("synthetic-next");
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-next");
  });

  it("rolls both areas back when an account commit only writes one area", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store, "synthetic-current");
    store.write(API_KEY_ACCOUNT, "synthetic-next");
    const beforeSession = session.entries.get(ACCOUNT_KEY);
    const beforePersistent = persistent.entries.get(ACCOUNT_KEY);
    persistent.failWriteAt = persistent.mutations + 1;

    expect(() => store.updateAccount(current => current)).toThrow(BrowserStorageError);
    expect(session.entries.get(ACCOUNT_KEY)).toBe(beforeSession);
    expect(persistent.entries.get(ACCOUNT_KEY)).toBe(beforePersistent);
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-current");
  });

  it("keeps logout prefill in this tab and only anonymous coached names when remembered", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store);

    store.delete(API_KEY_ACCOUNT);

    expect(store.read(API_KEY_ACCOUNT)).toBeNull();
    expect(store.loadAccount().ownerId).toBe("owner-1");
    expect(persistent.entries.get(REMEMBER_KEY)).toBe("true");
    const remembered = persistent.entries.get(ACCOUNT_KEY)!;
    expect(remembered).toContain("Runner profile");
    expect(remembered).not.toContain("Coach profile");
    expect(remembered).not.toContain("owner-1");
    expect(remembered).not.toContain("synthetic-key");
    const reopened = new BrowserCredentialStore(new FakeStorage(), persistent);
    expect(reopened.read(API_KEY_ACCOUNT)).toBeNull();
    expect(reopened.loadAccount()).toEqual({
      ownerId: null,
      coachedIds: [],
      names: { "athlete-2": "Runner profile" },
      oauth: false,
    });
  });

  it("remember-off removes every persistent copy but leaves this tab signed in", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store);

    store.setRemember(false);

    expect(persistent.entries).toEqual(new Map());
    expect(store.remember).toBe(false);
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-key");
    expect(store.loadAccount().ownerId).toBe("owner-1");
  });

  it("rolls a partially completed remember-off back before reporting it", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store);
    const accountBefore = persistent.entries.get(ACCOUNT_KEY);
    persistent.failWriteAt = persistent.mutations + 2;

    expect(() => store.setRemember(false)).toThrow(BrowserStorageError);
    expect(persistent.entries.get(ACCOUNT_KEY)).toBe(accountBefore);
    expect(persistent.entries.get(REMEMBER_KEY)).toBe("true");
  });

  it("clears both account areas when account commit removes the owner", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    store.setRemember(true);
    connect(store);

    expect(store.updateAccount(() => account).ownerId).toBe("owner-1");
    expect(store.updateAccount(() => ({ ownerId: null, coachedIds: [], names: {}, oauth: false })))
      .toEqual({ ownerId: null, coachedIds: [], names: {}, oauth: false });
    expect(session.entries.has(ACCOUNT_KEY)).toBe(false);
    expect(persistent.entries.has(ACCOUNT_KEY)).toBe(false);
    expect(persistent.entries.get(REMEMBER_KEY)).toBe("true");
  });

  it("replaces corrupt state on a later successful sign-in and reports storage denial", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    session.seed(ACCOUNT_KEY, "{not json");
    const store = new BrowserCredentialStore(session, persistent);
    expect(store.read(API_KEY_ACCOUNT)).toBeNull();

    connect(store);
    expect(store.read(API_KEY_ACCOUNT)).toBe("synthetic-key");

    session.denyReads = true;
    expect(() => store.read(API_KEY_ACCOUNT)).toThrow(BrowserStorageError);
    expect(() => store.loadAccount()).toThrow("Browser storage is unavailable");
    session.denyReads = false;
    persistent.denyReads = true;
    expect(() => store.remember).toThrow(BrowserStorageError);
  });

  it("does not claim a write when storage denies it or reveal a secret in the error", () => {
    const session = new FakeStorage();
    const persistent = new FakeStorage();
    const store = new BrowserCredentialStore(session, persistent);
    session.denyWrites = true;

    expect(() => store.write(API_KEY_ACCOUNT, "synthetic-private-value")).toThrow(BrowserStorageError);
    try {
      store.write(API_KEY_ACCOUNT, "synthetic-private-value");
    } catch (failure) {
      expect((failure as Error).message).not.toContain("synthetic-private-value");
    }
    expect(session.entries.has(ACCOUNT_KEY)).toBe(false);
  });
});

describe("browser display persistence", () => {
  it("stores all display choices in one versioned object and clears it as one record", () => {
    const storage = new FakeStorage();
    const display = new BrowserDisplay(storage);
    expect(display.load()).toEqual({
      units: null,
      theme: "SYSTEM",
      formDisplay: "FOLLOW_INTERVALS",
    });

    display.saveUnits("KILOMETRES");
    display.saveTheme("DARK");
    display.saveFormDisplay("PERCENT_OF_FITNESS");

    expect(JSON.parse(storage.entries.get(DISPLAY_KEY)!)).toEqual({
      schemaVersion: 1,
      units: "KILOMETRES",
      theme: "DARK",
      formDisplay: "PERCENT_OF_FITNESS",
    });
    display.clear();
    expect(storage.entries.has(DISPLAY_KEY)).toBe(false);
  });

  it.each([
    ["corrupt", "{not json"],
    ["unknown version", JSON.stringify({
      schemaVersion: 2,
      units: "MILES",
      theme: "DARK",
      formDisplay: "ABSOLUTE",
    })],
    ["unknown choice", JSON.stringify({
      schemaVersion: 1,
      units: "FURLONGS",
      theme: "DARK",
      formDisplay: "ABSOLUTE",
    })],
  ])("treats a %s display record as defaults", (_label, value) => {
    const storage = new FakeStorage();
    storage.seed(DISPLAY_KEY, value);
    expect(new BrowserDisplay(storage).load()).toEqual({
      units: null,
      theme: "SYSTEM",
      formDisplay: "FOLLOW_INTERVALS",
    });
  });

  it("makes display-storage denial visible instead of silently using a fallback", () => {
    const storage = new FakeStorage();
    const display = new BrowserDisplay(storage);
    storage.denyReads = true;
    expect(() => display.load()).toThrow(BrowserStorageError);
    storage.denyReads = false;
    storage.denyWrites = true;
    expect(() => display.saveTheme("LIGHT")).toThrow(BrowserStorageError);
  });
});
