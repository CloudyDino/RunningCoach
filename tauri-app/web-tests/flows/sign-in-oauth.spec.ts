import type { Page } from "@playwright/test";
import { expect, test } from "./loopback-fixture";

const OWNER = "i900001";
const API_KEY = "synthetic-api-key-not-real";

test.skip(({ browserName }) => browserName !== "chromium", "The Wasm loopback composition runs on Chromium.");

async function routeProviderToFake(
  page: Page,
  upstreamUrl: string,
  afterApproval?: () => Promise<void>,
) {
  const upstream = new URL(upstreamUrl);
  await page.route("https://intervals.icu/**", async route => {
    const requestUrl = new URL(route.request().url());
    const response = await route.fetch({
      url: `${upstream.origin}${requestUrl.pathname}${requestUrl.search}`,
      maxRedirects: 0,
    });
    if (requestUrl.pathname === "/oauth/approve" && response.status() === 302) {
      await afterApproval?.();
    }
    const headers = response.headers();
    for (const name of Object.keys(headers)) {
      if (name.toLowerCase() === "content-security-policy") delete headers[name];
    }
    await route.fulfill({
      status: response.status(),
      headers,
      body: await response.body(),
    });
  });
}

async function signIn(page: Page, appUrl: string, upstreamUrl: string, remember = true) {
  let callbackUrl = "";
  await routeProviderToFake(page, upstreamUrl);
  page.on("request", request => {
    const url = request.url();
    if (url.startsWith(appUrl) && new URL(url).searchParams.has("code")) callbackUrl = url;
  });
  await page.goto(appUrl);
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  if (remember) await page.getByLabel("Remember me on this device").check();
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await expect(page.getByRole("heading", { name: "Approve synthetic access" })).toBeVisible();
  await page.getByRole("button", { name: "Approve" }).click();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  return callbackUrl;
}

async function settings(page: Page) {
  await page.getByRole("navigation", { name: "Main navigation" })
    .getByRole("button", { name: "Settings", exact: true }).click();
  await expect(page.getByRole("heading", { name: "Account" })).toBeVisible();
}

async function logout(page: Page) {
  await settings(page);
  await page.getByRole("button", { name: "Disconnect", exact: true }).click();
  const dialog = page.getByRole("dialog", { name: "Disconnect intervals.icu?" });
  await dialog.getByRole("button", { name: "Disconnect", exact: true }).click();
  await expect(dialog).not.toBeVisible();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
}

test("same-tab PKCE redirects exchange once, remember reload, revoke, and refuse a stale callback", async ({ page, loopback }) => {
  const callbackUrl = await signIn(page, loopback.appUrl, loopback.upstreamUrl);
  expect(callbackUrl).toContain("code=");
  await expect.poll(() => page.evaluate(() => sessionStorage.getItem("rc.oauth-pending"))).toBeNull();
  expect(await page.url()).not.toContain("code=");
  await settings(page);
  await expect(page.getByText("i900001 · OAuth sign-in")).toBeVisible();
  await expect.poll(() => page.evaluate(() => localStorage.getItem("rc.account"))).toContain(OWNER);
  const profileRequests = await loopback.profileRequests();
  await page.reload();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  expect(await loopback.profileRequests(), "remembered restore does not verify the owner").toBe(profileRequests);

  await logout(page);
  const afterLogout = await loopback.requestCount();
  await expect.poll(() => page.evaluate(() =>
    sessionStorage.getItem("rc.account")?.includes("synthetic-exchanged-token-not-real") ?? false,
  )).toBe(false);
  await page.goto(callbackUrl);
  await expect(page.getByRole("alert")).toContainText("already used or does not belong to this tab");
  expect(await page.url()).not.toContain("code=");
  expect(await loopback.requestCount(), "a stale callback cannot exchange").toBe(afterLogout);
});

test("an unremembered OAuth session survives reload only in its tab", async ({ page, context, loopback }) => {
  await signIn(page, loopback.appUrl, loopback.upstreamUrl, false);
  const profileRequests = await loopback.profileRequests();
  await page.reload();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  expect(await loopback.profileRequests()).toBe(profileRequests);
  expect(await page.evaluate(() => localStorage.getItem("rc.account"))).toBeNull();

  const other = await context.newPage();
  await other.goto(loopback.appUrl);
  await expect(other.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  await expect(other.getByLabel("Your athlete id")).toHaveValue("");
  await other.close();
});

test("API-key takeover removes a pending OAuth callback without replacing the session", async ({ page, loopback }) => {
  await routeProviderToFake(page, loopback.upstreamUrl);
  await page.goto(loopback.appUrl);
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await expect(page.getByRole("heading", { name: "Approve synthetic access" })).toBeVisible();
  const authorizeUrl = page.url();

  await page.goBack();
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  await page.getByLabel("API key").fill(API_KEY);
  await page.getByLabel("Your athlete id").fill(OWNER);
  await page.getByRole("button", { name: "Connect", exact: true }).click();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem("rc.oauth-pending"))).toBeNull();
  expect(await loopback.tokenRequests()).toBe(0);

  await page.goto(authorizeUrl);
  await page.getByRole("button", { name: "Approve" }).click();
  await expect(page.getByRole("button", { name: "Switch athlete: Synthetic Coach" })).toBeVisible();
  await settings(page);
  await expect(page.getByText("i900001 · API-key sign-in")).toBeVisible();
  expect(await loopback.tokenRequests()).toBe(0);
});

test("wrong and duplicate state are scrubbed and never exchanged", async ({ page, loopback }) => {
  await page.goto(loopback.appUrl);
  for (const query of [
    "view=plan&code=code&state=wrong",
    "view=plan&code=code&state=state&state=state",
  ]) {
    await page.evaluate(({ redirectUri, state }) => {
      sessionStorage.setItem("rc.oauth-pending", JSON.stringify({
        schemaVersion: 1,
        state,
        verifier: "synthetic-verifier",
        redirectUri,
        issuedAtMillis: Date.now(),
      }));
    }, { redirectUri: loopback.appUrl, state: "state" });
    const before = await loopback.requestCount();
    await page.goto(`${loopback.appUrl}?${query}#/settings`);
    await expect(page.getByRole("alert")).toContainText("state did not match");
    expect(new URL(page.url()).searchParams.get("view")).toBe("plan");
    expect(new URL(page.url()).searchParams.has("code")).toBe(false);
    expect(await loopback.requestCount()).toBe(before);
    expect(await page.evaluate(() => sessionStorage.getItem("rc.oauth-pending"))).toBeNull();
  }
});

test("insufficient scope revokes the delivered token without committing", async ({ page, loopback }) => {
  await routeProviderToFake(
    page,
    loopback.upstreamUrl,
    () => loopback.fault("oauth-scope"),
  );
  await page.goto(loopback.appUrl);
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await page.getByRole("button", { name: "Approve" }).click();
  await expect(page.getByRole("alert")).toContainText("Not all required permissions");
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem("rc.account"))).toBeNull();
});

test("account save failure revokes the token and reports the failed commit", async ({ page, loopback }) => {
  await page.addInitScript(() => {
    const original = Storage.prototype.setItem;
    Storage.prototype.setItem = function (key, value) {
      if (key === "rc.account" && value.includes('"ownerId":"i900001"') && value.includes('"secret"')) {
        throw new DOMException("Synthetic save failure", "QuotaExceededError");
      }
      return original.call(this, key, value);
    };
  });
  await routeProviderToFake(page, loopback.upstreamUrl);
  await page.goto(loopback.appUrl);
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await page.getByRole("button", { name: "Approve" }).click();
  await expect(page.getByRole("alert")).toContainText("account could not be saved");
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
  expect(await page.evaluate(() => sessionStorage.getItem("rc.account"))).not.toContain("synthetic-oauth-token-not-real");
});

test("revoke failure still removes the browser token and shows the Settings Apps warning", async ({ page, loopback }) => {
  await signIn(page, loopback.appUrl, loopback.upstreamUrl);
  await loopback.fault("revoke");
  await logout(page);
  await expect(page.getByRole("alert")).toContainText("Settings → Apps");
  const account = await page.evaluate(() => sessionStorage.getItem("rc.account"));
  expect(account).not.toContain("synthetic-oauth-token-not-real");
});

test("disabled browser storage has a visible startup failure", async ({ page, loopback }) => {
  await page.addInitScript(() => {
    Storage.prototype.getItem = () => { throw new DOMException("Synthetic blocked storage", "SecurityError"); };
  });
  await page.goto(loopback.appUrl);
  await expect(page.getByRole("alert")).toContainText("Could not read the saved account");
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toBeVisible();
});

test("a blocked CSPRNG refuses OAuth before navigation", async ({ page, loopback }) => {
  await page.addInitScript(() => {
    Object.defineProperty(globalThis.crypto, "getRandomValues", {
      configurable: true,
      value: () => { throw new DOMException("Synthetic entropy failure", "NotSupportedError"); },
    });
  });
  await page.goto(loopback.appUrl);
  await page.getByRole("button", { name: "Sign in with intervals.icu" }).click();
  await expect(page.getByRole("alert")).toContainText("secure sign-in request");
  expect(page.url()).toBe(loopback.appUrl);
  expect(await page.evaluate(() => sessionStorage.getItem("rc.oauth-pending"))).toBeNull();
});

test("a failed core load never mounts a fallback sign-in stub", async ({ page, loopback }) => {
  await page.route("**/wasm/runningcoach_wasm_core.js", route => route.abort());
  await page.goto(loopback.appUrl);
  await expect(page.getByRole("alert")).toContainText("Could not load RunningCoach");
  await expect(page.getByRole("heading", { name: "Connect intervals.icu" })).toHaveCount(0);
  await expect(page.getByRole("navigation")).toHaveCount(0);
});

test("real browser history and storage consume a callback in place", async ({ page, loopback }) => {
  await page.goto(loopback.appUrl);
  const historyLength = await page.evaluate(() => {
    const key = "runningcoach.test.oauth-window";
    sessionStorage.setItem(key, "synthetic");
    localStorage.setItem(key, "synthetic");
    if (sessionStorage.getItem(key) !== "synthetic" || localStorage.getItem(key) !== "synthetic") {
      throw new Error("browser storage did not round trip");
    }
    sessionStorage.removeItem(key);
    localStorage.removeItem(key);
    sessionStorage.setItem("rc.oauth-pending", JSON.stringify({
      schemaVersion: 1,
      state: "expected",
      verifier: "synthetic-verifier",
      redirectUri: location.href,
      issuedAtMillis: Date.now(),
    }));
    history.replaceState(history.state, "", `${location.pathname}?code=code&state=wrong#/settings`);
    return history.length;
  });
  await page.reload();
  await expect(page.getByRole("alert")).toContainText("state did not match");
  expect(await page.evaluate(() => history.length)).toBe(historyLength);
  expect(new URL(page.url()).search).toBe("");
  expect(new URL(page.url()).hash).toBe("#/settings");
});
