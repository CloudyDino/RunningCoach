import { describe, expect, it } from "vitest";
import {
  BrowserOAuthRedirect,
  EXPIRED_OAUTH_MESSAGE,
  INVALID_OAUTH_MESSAGE,
  OAUTH_CLIENT_ID,
  OAUTH_PENDING_KEY,
  OAUTH_PENDING_LIFETIME_MS,
  STALE_OAUTH_MESSAGE,
  type BrowserLocation,
} from "../../apps/web/src/browserOAuthRedirect";
import type { KeyValueStore } from "../../apps/web/src/browserStorage";

const pages = "https://cloudydino.github.io/RunningCoach/";

class FakeStorage implements KeyValueStore {
  readonly entries = new Map<string, string>();
  denyReads = false;
  denyWrites = false;

  get(key: string): string | null {
    if (this.denyReads) throw new Error("site data denied");
    return this.entries.get(key) ?? null;
  }

  set(key: string, value: string): void {
    if (this.denyWrites) throw new Error("site data denied");
    this.entries.set(key, value);
  }

  remove(key: string): void {
    if (this.denyWrites) throw new Error("site data denied");
    this.entries.delete(key);
  }
}

class FakeLocation implements BrowserLocation {
  readonly assigned: string[] = [];
  readonly replaced: string[] = [];

  constructor(private current: string) {}

  href(): string {
    return this.current;
  }

  replace(url: string): void {
    this.replaced.push(url);
    this.current = url;
  }

  assign(url: string): void {
    this.assigned.push(url);
    this.current = url;
  }
}

function fixture(href = pages) {
  const storage = new FakeStorage();
  let clock = Date.parse("2026-12-07T12:00:00Z");
  const secrets = [
    "synthetic-verifier",
    "synthetic-state",
    "synthetic-verifier-2",
    "synthetic-state-2",
  ];
  const location = new FakeLocation(href);
  const redirect = new BrowserOAuthRedirect(
    storage,
    location,
    () => clock,
    () => {
      const next = secrets.shift();
      if (!next) throw new Error("no synthetic secret");
      return next;
    },
  );
  return {
    storage,
    location,
    redirect,
    advance: (milliseconds: number) => { clock += milliseconds; },
  };
}

function consume(query: string, page = pages) {
  return fixture(`${page}?${query}`);
}

describe("browser OAuth redirect", () => {
  it("stores a versioned pending attempt and sends only the challenge and state", async () => {
    const { storage, location, redirect } = fixture(`${pages}index.html#/calendar`);
    await redirect.start();

    expect(location.assigned).toHaveLength(1);
    const authorize = new URL(location.assigned[0]);
    expect(authorize.origin + authorize.pathname).toBe("https://intervals.icu/oauth/authorize");
    expect(authorize.searchParams.get("client_id")).toBe(OAUTH_CLIENT_ID);
    expect(authorize.searchParams.get("redirect_uri")).toBe(pages);
    expect(authorize.searchParams.get("state")).toBe("synthetic-state");
    expect(authorize.href).not.toContain("synthetic-verifier");
    const pending = JSON.parse(storage.entries.get(OAUTH_PENDING_KEY)!);
    expect(pending).toMatchObject({
      schemaVersion: 1,
      state: "synthetic-state",
      verifier: "synthetic-verifier",
      redirectUri: pages,
    });
  });

  it("derives the registered page directory on bare and index addresses", () => {
    expect(fixture(`${pages}index.html?x=1#/a`).redirect.redirectUri()).toBe(pages);
    expect(fixture(pages).redirect.redirectUri()).toBe(pages);
    expect(fixture("http://localhost:8080").redirect.redirectUri()).toBe("http://localhost:8080/");
    expect(fixture("http://localhost:8080/index.html").redirect.redirectUri()).toBe("http://localhost:8080/");
  });

  it("scrubs provider fields first while preserving unrelated query and fragment", async () => {
    const { storage, location, redirect } = fixture();
    await redirect.start();
    location.assign(`${pages}?view=plan&code=synthetic-code&state=synthetic-state&iss=x#/calendar`);

    const result = redirect.consume();

    expect(result).toEqual({
      type: "authorized",
      code: "synthetic-code",
      verifier: "synthetic-verifier",
    });
    expect(location.replaced).toEqual([`${pages}?view=plan#/calendar`]);
    expect(storage.entries.has(OAUTH_PENDING_KEY)).toBe(false);
  });

  it("uses a pending attempt once and refuses replay", async () => {
    const { storage, location, redirect } = fixture();
    await redirect.start();
    location.assign(`${pages}?code=synthetic-code&state=synthetic-state`);
    expect(redirect.consume().type).toBe("authorized");

    const replay = new FakeLocation(`${pages}?code=synthetic-code&state=synthetic-state`);
    const refused = new BrowserOAuthRedirect(storage, replay, () => Date.now()).consume();
    expect(refused).toEqual({ type: "refused", message: STALE_OAUTH_MESSAGE });
    expect(replay.replaced).toEqual([pages]);
  });

  it("cancels a pending attempt before an API-key takeover", async () => {
    const { storage, redirect } = fixture();
    await redirect.start();

    redirect.cancel();

    expect(storage.entries.has(OAUTH_PENDING_KEY)).toBe(false);
  });

  it("honours cancellation while the PKCE challenge is being created", async () => {
    const storage = new FakeStorage();
    const location = new FakeLocation(pages);
    let releaseChallenge: (value: string) => void = () => {};
    const challenge = new Promise<string>(resolve => { releaseChallenge = resolve; });
    const redirect = new BrowserOAuthRedirect(
      storage,
      location,
      Date.now,
      () => "synthetic-secret",
      () => challenge,
    );
    const controller = new AbortController();
    const started = redirect.start(OAUTH_CLIENT_ID, controller.signal);
    controller.abort();
    releaseChallenge("synthetic-challenge");

    await expect(started).rejects.toMatchObject({ name: "AbortError" });
    expect(storage.entries.has(OAUTH_PENDING_KEY)).toBe(false);
    expect(location.assigned).toEqual([]);
  });

  it("refuses mismatched state and consumes the attempt", async () => {
    const started = fixture();
    await started.redirect.start();
    started.location.assign(`${pages}?code=code&state=forged`);

    expect(started.redirect.consume()).toEqual({
      type: "refused",
      message: "Sign-in state did not match. Try again.",
    });
    expect(started.storage.entries.has(OAUTH_PENDING_KEY)).toBe(false);
    started.location.assign(`${pages}?code=code&state=synthetic-state`);
    expect(started.redirect.consume()).toEqual({ type: "refused", message: STALE_OAUTH_MESSAGE });
  });

  it("explains provider denial and failure only with a valid state shape", async () => {
    for (const [query, message] of [
      ["error=access_denied&state=synthetic-state", "Sign-in was declined."],
      ["error=server_error&error_description=x+y&state=synthetic-state", "Sign-in failed at intervals.icu."],
    ]) {
      const started = fixture();
      await started.redirect.start();
      started.location.assign(`${pages}?${query}`);
      expect(started.redirect.consume()).toEqual({ type: "refused", message });
    }
  });

  it("refuses future or expired attempts at the ten-minute boundary", async () => {
    const expired = fixture();
    await expired.redirect.start();
    expired.advance(OAUTH_PENDING_LIFETIME_MS + 1);
    expired.location.assign(`${pages}?code=code&state=synthetic-state`);
    expect(expired.redirect.consume()).toEqual({ type: "refused", message: EXPIRED_OAUTH_MESSAGE });

    const future = fixture();
    await future.redirect.start();
    future.advance(-1);
    future.location.assign(`${pages}?code=code&state=synthetic-state`);
    expect(future.redirect.consume()).toEqual({ type: "refused", message: EXPIRED_OAUTH_MESSAGE });
  });

  it("refuses a callback for another page directory", async () => {
    const started = fixture();
    await started.redirect.start();
    const other = "https://cloudydino.github.io/another-page/";
    started.location.assign(`${other}?code=code&state=synthetic-state`);
    expect(started.redirect.consume()).toEqual({ type: "refused", message: STALE_OAUTH_MESSAGE });
  });

  it("refuses malformed and duplicate provider parameters", async () => {
    for (const query of [
      "code=%zz&state=synthetic-state",
      "code=a&code=b&state=synthetic-state",
      "code=a&state=synthetic-state&state=synthetic-state",
    ]) {
      const started = fixture();
      await started.redirect.start();
      started.location.assign(`${pages}?${query}`);
      expect(started.redirect.consume().type).toBe("refused");
    }
  });

  it("leaves ordinary addresses and their pending attempt unchanged", async () => {
    const { location, redirect, storage } = fixture();
    await redirect.start();
    location.assign(`${pages}?codex=1&view=plan#/x`);
    expect(redirect.consume()).toEqual({ type: "none" });
    expect(storage.entries.has(OAUTH_PENDING_KEY)).toBe(true);
    expect(location.replaced).toEqual([]);
  });

  it("fails visibly when session storage blocks start or callback cleanup", async () => {
    const blockedStart = fixture();
    blockedStart.storage.denyWrites = true;
    await expect(blockedStart.redirect.start()).rejects.toThrow("API key");
    expect(blockedStart.location.assigned).toEqual([]);

    const started = fixture();
    await started.redirect.start();
    started.storage.denyWrites = true;
    started.location.assign(`${pages}?code=code&state=synthetic-state`);
    expect(started.redirect.consume()).toEqual({
      type: "refused",
      message: expect.stringContaining("storage"),
    });

    const blockedRead = fixture();
    blockedRead.storage.entries.set(OAUTH_PENDING_KEY, "record");
    blockedRead.storage.denyReads = true;
    blockedRead.location.assign(`${pages}?code=code&state=synthetic-state`);
    expect(blockedRead.redirect.consume()).toEqual({
      type: "refused",
      message: expect.stringContaining("storage"),
    });
    expect(blockedRead.storage.entries.has(OAUTH_PENDING_KEY)).toBe(false);
  });

  it("reports malformed pending records as stale", () => {
    const result = consume("code=code&state=state");
    result.storage.entries.set(OAUTH_PENDING_KEY, JSON.stringify({
      schemaVersion: 99,
      state: "state",
      verifier: "verifier",
      redirectUri: pages,
      issuedAtMillis: Date.now(),
    }));
    expect(result.redirect.consume()).toEqual({ type: "refused", message: STALE_OAUTH_MESSAGE });
  });
});
