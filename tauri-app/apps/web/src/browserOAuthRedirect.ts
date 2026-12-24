import {
  hasKeys,
  isObject,
  parseJson,
  storageRead,
  storageWrite,
  type KeyValueStore,
} from "./browserStorage";

export const OAUTH_PENDING_KEY = "rc.oauth-pending";
export const OAUTH_PENDING_SCHEMA_VERSION = 1;
const configuredOAuthClientId = import.meta.env.VITE_OAUTH_CLIENT_ID;
export const OAUTH_CLIENT_ID = configuredOAuthClientId === undefined
  ? "2225"
  : configuredOAuthClientId.trim();
export const OAUTH_SCOPES =
  "ACTIVITY:READ,WELLNESS:READ,CALENDAR:WRITE,LIBRARY:WRITE,SETTINGS:WRITE";
export const STALE_OAUTH_MESSAGE =
  "This sign-in response was already used or does not belong to this tab. Sign in again.";
export const EXPIRED_OAUTH_MESSAGE = "Sign-in took too long to complete. Sign in again.";
export const INVALID_OAUTH_MESSAGE = "Invalid sign-in response. Try again.";
export const OAUTH_PENDING_LIFETIME_MS = 10 * 60 * 1000;

const callbackParameters = new Set(["code", "state", "error", "error_description", "error_uri", "iss"]);
const callbackTriggers = new Set(["code", "state", "error"]);

export interface BrowserLocation {
  href(): string;
  replace(url: string): void;
  assign(url: string): void;
}

export const windowLocation: BrowserLocation = {
  href: () => window.location.href,
  replace: url => window.history.replaceState(window.history.state, "", url),
  assign: url => window.location.assign(url),
};

interface PendingOAuthAttempt {
  schemaVersion: typeof OAUTH_PENDING_SCHEMA_VERSION;
  state: string;
  verifier: string;
  redirectUri: string;
  issuedAtMillis: number;
}

export type OAuthRedirect =
  | { type: "none" }
  | { type: "authorized"; code: string; verifier: string }
  | { type: "refused"; message: string };

export class BrowserOAuthRedirect {
  constructor(
    private readonly session: KeyValueStore,
    private readonly location: BrowserLocation = windowLocation,
    private readonly now: () => number = Date.now,
    private readonly newSecret: () => string = secureOAuthSecret,
    private readonly challenge: (verifier: string) => Promise<string> = pkceS256Challenge,
  ) {}

  redirectUri(): string {
    const current = new URL(this.location.href());
    const slash = current.pathname.endsWith("/")
      ? current.pathname.length
      : current.pathname.lastIndexOf("/") + 1;
    current.pathname = current.pathname.slice(0, slash);
    current.search = "";
    current.hash = "";
    return current.href;
  }

  async start(clientId = OAUTH_CLIENT_ID, signal?: AbortSignal): Promise<void> {
    signal?.throwIfAborted();
    if (!clientId.trim()) {
      throw new Error("OAuth is not configured in this build. Use an API key.");
    }
    let verifier: string;
    let state: string;
    try {
      verifier = this.newSecret();
      state = this.newSecret();
    } catch {
      throw new Error("This browser cannot create a secure sign-in request. Use an API key instead.");
    }
    let challenge: string;
    try {
      challenge = await this.challenge(verifier);
    } catch {
      throw new Error("This browser cannot create a secure sign-in request. Use an API key instead.");
    }
    signal?.throwIfAborted();
    const redirect = this.redirectUri();
    const pending: PendingOAuthAttempt = {
      schemaVersion: OAUTH_PENDING_SCHEMA_VERSION,
      state,
      verifier,
      redirectUri: redirect,
      issuedAtMillis: this.now(),
    };
    try {
      storageWrite(this.session, OAUTH_PENDING_KEY, JSON.stringify(pending));
    } catch {
      throw new Error("This browser blocked the storage sign-in needs. Allow site data, or use an API key.");
    }
    try {
      signal?.throwIfAborted();
      this.location.assign(authorizeUrl(clientId, redirect, state, challenge));
    } catch (error) {
      try { storageWrite(this.session, OAUTH_PENDING_KEY, null); } catch { /* The storage error remains visible below. */ }
      throw new Error(error instanceof Error ? error.message : "Could not start OAuth sign-in.");
    }
  }

  cancel(): void {
    storageWrite(this.session, OAUTH_PENDING_KEY, null);
  }

  consume(): OAuthRedirect {
    const href = this.location.href();
    const url = new URL(href);
    const rawPairs = url.search.slice(1).split("&").filter(Boolean);
    const callback: string[] = [];
    const kept: string[] = [];
    let hasTrigger = false;
    for (const pair of rawPairs) {
      const name = decodeQueryName(pair.slice(0, pair.indexOf("=") >= 0 ? pair.indexOf("=") : pair.length));
      if (name && callbackParameters.has(name)) {
        callback.push(pair);
        if (callbackTriggers.has(name)) hasTrigger = true;
      } else {
        kept.push(pair);
      }
    }
    if (!hasTrigger) return { type: "none" };

    url.search = kept.length ? `?${kept.join("&")}` : "";
    this.location.replace(url.href);

    let pendingText: string | null;
    try {
      pendingText = storageRead(this.session, OAUTH_PENDING_KEY);
    } catch {
      try { storageWrite(this.session, OAUTH_PENDING_KEY, null); } catch { /* Report the original refusal below. */ }
      return {
        type: "refused",
        message: "This browser blocked the storage sign-in needs. Allow site data, or use an API key.",
      };
    }
    try {
      storageWrite(this.session, OAUTH_PENDING_KEY, null);
    } catch {
      return {
        type: "refused",
        message: "This browser blocked the storage sign-in needs. Allow site data, or use an API key.",
      };
    }
    const pending = decodePending(pendingText);
    if (!pending) return { type: "refused", message: STALE_OAUTH_MESSAGE };
    const age = this.now() - pending.issuedAtMillis;
    if (age < 0 || age > OAUTH_PENDING_LIFETIME_MS) {
      return { type: "refused", message: EXPIRED_OAUTH_MESSAGE };
    }
    if (pending.redirectUri !== this.redirectUri()) {
      return { type: "refused", message: STALE_OAUTH_MESSAGE };
    }

    const parameters = new Map<string, string[]>();
    for (const pair of callback) {
      const separator = pair.indexOf("=");
      const name = formDecode(separator < 0 ? pair : pair.slice(0, separator));
      const value = formDecode(separator < 0 ? "" : pair.slice(separator + 1));
      if (name === undefined || value === undefined) {
        return { type: "refused", message: INVALID_OAUTH_MESSAGE };
      }
      const values = parameters.get(name) ?? [];
      values.push(value);
      parameters.set(name, values);
    }
    const state = oneOrMissing(parameters.get("state"));
    const errors = parameters.get("error");
    if (errors !== undefined) {
      if (parameters.has("state") && state !== pending.state) {
        return { type: "refused", message: "Sign-in state did not match. Try again." };
      }
      const error = oneOrMissing(errors);
      if (!error?.trim()) return { type: "refused", message: INVALID_OAUTH_MESSAGE };
      return {
        type: "refused",
        message: error === "access_denied"
          ? "Sign-in was declined."
          : "Sign-in failed at intervals.icu.",
      };
    }
    if (state !== pending.state) {
      return { type: "refused", message: "Sign-in state did not match. Try again." };
    }
    const code = oneOrMissing(parameters.get("code"));
    if (!code?.trim()) {
      return {
        type: "refused",
        message: "The sign-in response did not contain a code. Try again.",
      };
    }
    return { type: "authorized", code, verifier: pending.verifier };
  }
}

function decodePending(text: string | null): PendingOAuthAttempt | undefined {
  const value = parseJson(text);
  if (!isObject(value)
    || !hasKeys(value, ["schemaVersion", "state", "verifier", "redirectUri", "issuedAtMillis"])
    || value.schemaVersion !== OAUTH_PENDING_SCHEMA_VERSION
    || typeof value.state !== "string"
    || !value.state
    || typeof value.verifier !== "string"
    || !value.verifier
    || typeof value.redirectUri !== "string"
    || !value.redirectUri
    || typeof value.issuedAtMillis !== "number"
    || !Number.isSafeInteger(value.issuedAtMillis)) return undefined;
  return {
    schemaVersion: OAUTH_PENDING_SCHEMA_VERSION,
    state: value.state,
    verifier: value.verifier,
    redirectUri: value.redirectUri,
    issuedAtMillis: value.issuedAtMillis,
  };
}

function oneOrMissing(values: string[] | undefined): string | undefined {
  return values?.length === 1 ? values[0] : undefined;
}

function decodeQueryName(value: string): string | undefined {
  return formDecode(value);
}

function formDecode(value: string): string | undefined {
  const bytes: number[] = [];
  for (let index = 0; index < value.length; index += 1) {
    const character = value[index];
    if (character === "+") {
      bytes.push(0x20);
    } else if (character === "%") {
      const encoded = value.slice(index + 1, index + 3);
      if (!/^[0-9a-fA-F]{2}$/.test(encoded)) return undefined;
      bytes.push(Number.parseInt(encoded, 16));
      index += 2;
    } else {
      const encoded = new TextEncoder().encode(character);
      bytes.push(...encoded);
    }
  }
  try {
    return new TextDecoder("utf-8", { fatal: true }).decode(new Uint8Array(bytes));
  } catch {
    return undefined;
  }
}

function authorizeUrl(clientId: string, redirect: string, state: string, challenge: string): string {
  const values = [
    ["client_id", clientId],
    ["redirect_uri", redirect],
    ["scope", OAUTH_SCOPES],
    ["state", state],
    ["code_challenge", challenge],
    ["code_challenge_method", "S256"],
  ] as const;
  return `https://intervals.icu/oauth/authorize?${values
    .map(([name, value]) => `${formEncode(name)}=${formEncode(value)}`)
    .join("&")}`;
}

function formEncode(value: string): string {
  return [...new TextEncoder().encode(value)]
    .map(byte => {
      const character = String.fromCharCode(byte);
      if (/[A-Za-z0-9.*_-]/.test(character)) return character;
      if (byte === 0x20) return "+";
      return `%${byte.toString(16).toUpperCase().padStart(2, "0")}`;
    })
    .join("");
}

function secureOAuthSecret(): string {
  const bytes = new Uint8Array(32);
  globalThis.crypto.getRandomValues(bytes);
  return base64Url(bytes);
}

async function pkceS256Challenge(verifier: string): Promise<string> {
  const digest = await globalThis.crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  return base64Url(new Uint8Array(digest));
}

function base64Url(bytes: Uint8Array): string {
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary).replaceAll("+", "-").replaceAll("/", "_").replace(/=+$/, "");
}
