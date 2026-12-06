"use strict";

// RunningCoach web demo: a read-only probe of whether a static page can call the intervals.icu API from the browser.
// API-key requests use HTTP Basic auth with the user name API_KEY, as the desktop app's IntervalsClient does.
//
// API reference: https://forum.intervals.icu/t/intervals-icu-api-integration-cookbook/80090
//     athlete id 0 means the athlete the API key belongs to; GET .../athlete/0/wellness?oldest&newest
(() => {
  const API = "https://intervals.icu/api/v1";

  const KEY_ENTRY = "runningcoach.demo.apiKey";

  const $ = (id) => document.getElementById(id);

  const CORS_FAILURE =
    "The browser got no readable response: the network failed, or intervals.icu's CORS headers didn't let this " +
    "page read it (the browser console names which). This is not a wrong key: intervals.icu's 401 " +
    "responses carry Access-Control-Allow-Origin, so a wrong key shows here as HTTP 401.";

  let busy = false;

  // ---- dates (the browser's local calendar day) ----

  function isoDate(d) {
    const pad = (n) => String(n).padStart(2, "0");
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  }

  function daysFromToday(n) {
    const d = new Date();
    d.setDate(d.getDate() + n);
    return isoDate(d);
  }

  // ---- storage ----

  function readJson(storage, name) {
    try {
      return JSON.parse(storage.getItem(name));
    } catch {
      return null;
    }
  }

  function savedKey() {
    const local = readJson(localStorage, KEY_ENTRY);
    if (local) return { ...local, remembered: true };
    const session = readJson(sessionStorage, KEY_ENTRY);
    return session ? { ...session, remembered: false } : null;
  }

  function saveKey(athleteId, apiKey, remember) {
    const value = JSON.stringify({ athleteId, apiKey });
    (remember ? localStorage : sessionStorage).setItem(KEY_ENTRY, value);
    (remember ? sessionStorage : localStorage).removeItem(KEY_ENTRY);
  }

  function forgetKey() {
    localStorage.removeItem(KEY_ENTRY);
    sessionStorage.removeItem(KEY_ENTRY);
  }


  // ---- results log ----

  function clearResults() {
    $("requests").replaceChildren();
    $("data").replaceChildren();
    $("results-empty").hidden = true;
  }

  function showNote(text) {
    clearResults();
    $("results-empty").textContent = text;
    $("results-empty").hidden = false;
  }

  function el(tag, attrs = {}, ...children) {
    const node = document.createElement(tag);
    for (const [name, value] of Object.entries(attrs)) node.setAttribute(name, value);
    for (const child of children) node.append(child);
    return node;
  }

  function logRequest(label) {
    const item = el("li", { class: "pending" }, el("span", { class: "status" }, "…"), el("span", { class: "what" }, label));
    item.append(el("span", { class: "verdict" }, "Waiting for intervals.icu"));
    $("requests").append(item);
    return item;
  }

  function settle(item, kind, status, verdict) {
    item.className = kind;
    item.querySelector(".status").textContent = status;
    item.querySelector(".verdict").textContent = verdict;
  }

  function httpVerdict(status) {
    const corsOk = " CORS worked: the browser let this page read intervals.icu's answer.";
    switch (status) {
      case 401:
        return "intervals.icu rejected the credentials: check the API key, or sign in again." + corsOk;
      case 403:
        return "Forbidden: these credentials can't read this athlete, or the sign-in didn't grant the scope." + corsOk;
      case 404:
        return "Not found: check the athlete id (i123456, or 0 for yourself)." + corsOk;
      case 429:
        return "Rate limited: wait a minute and try again." + corsOk;
      default:
        return `intervals.icu answered with an error.${corsOk}`;
    }
  }

  // Sends one request, records its outcome in the log, and returns the parsed JSON body, or null when it failed.
  async function send(label, url, init) {
    const item = logRequest(label);
    let response;
    try {
      response = await fetch(url, { credentials: "omit", cache: "no-store", referrerPolicy: "no-referrer", ...init });
    } catch (e) {
      if (!(e instanceof TypeError)) throw e;
      settle(item, "cors", "CORS or network error", CORS_FAILURE);
      return null;
    }
    if (!response.ok) {
      settle(item, "http", `HTTP ${response.status}`, httpVerdict(response.status));
      return null;
    }
    if (response.status === 204) {
      settle(item, "ok", "HTTP 204", "Done. CORS allowed it.");
      return {};
    }
    try {
      const body = await response.json();
      settle(item, "ok", `HTTP ${response.status}`, "CORS allowed this authenticated request and intervals.icu answered.");
      return body;
    } catch {
      settle(item, "http", `HTTP ${response.status}`, "intervals.icu answered, but not with readable JSON.");
      return null;
    }
  }

  function get(authorization, path, params = {}) {
    const url = new URL(API + path);
    for (const [name, value] of Object.entries(params)) url.searchParams.set(name, value);
    return send(`GET ${url.pathname}${url.search}`, url, {
      method: "GET",
      headers: { Authorization: authorization, Accept: "application/json" },
    });
  }

  // ---- the probe: three reads ----

  async function readAll(authorization, athleteId) {
    if (busy) return;
    busy = true;
    clearResults();
    try {
      const athlete = encodeURIComponent(athleteId);
      const today = daysFromToday(0);
      const [profile, events, wellness] = await Promise.all([
        get(authorization, `/athlete/${athlete}`),
        get(authorization, `/athlete/${athlete}/events`, { oldest: today, newest: daysFromToday(14) }),
        get(authorization, `/athlete/${athlete}/wellness`, { oldest: daysFromToday(-7), newest: daysFromToday(14) }),
      ]);
      // The profile also holds the athlete's API key, so only its name and id are ever shown.
      if (profile) {
        $("data").append(el("h3", {}, "Athlete"), el("p", {}, `${profile.name ?? "(no name)"} (${profile.id ?? athleteId})`));
      }
      if (Array.isArray(events)) renderEvents(events);
      if (Array.isArray(wellness)) renderWellness(wellness, today);
    } finally {
      busy = false;
    }
  }

  function table(headings, rows, numeric = []) {
    const head = el("tr", {}, ...headings.map((h, i) => el("th", numeric.includes(i) ? { class: "num" } : {}, h)));
    const body = rows.map(({ cells, attrs }) =>
      el("tr", attrs ?? {}, ...cells.map((c, i) => el("td", numeric.includes(i) ? { class: "num" } : {}, c))),
    );
    return el("table", {}, el("thead", {}, head), el("tbody", {}, ...body));
  }

  function renderEvents(events) {
    $("data").append(el("h3", {}, "Calendar, today to 14 days ahead"));
    if (events.length === 0) {
      $("data").append(el("p", { class: "hint" }, "No events in these two weeks."));
      return;
    }
    const rows = events
      .map((e) => ({ date: String(e.start_date_local ?? "").slice(0, 10), name: e.name ?? "", category: e.category ?? "" }))
      .sort((a, b) => a.date.localeCompare(b.date))
      .map((e) => ({ cells: [e.date, e.name || "(untitled)", e.category] }));
    $("data").append(table(["Date", "Name", "Category"], rows));
  }

  function renderWellness(records, today) {
    $("data").append(el("h3", {}, "Fitness, 7 days back to 14 ahead"));
    if (records.length === 0) {
      $("data").append(el("p", { class: "hint" }, "No wellness records in these dates."));
      return;
    }
    const shown = (n) => (typeof n === "number" ? String(Math.round(n)) : "–");
    const rows = [...records]
      .sort((a, b) => String(a.id).localeCompare(String(b.id)))
      .map((w) => {
        const form = typeof w.ctl === "number" && typeof w.atl === "number" ? w.ctl - w.atl : null;
        return { cells: [String(w.id), shown(w.ctl), shown(w.atl), shown(form)], attrs: w.id === today ? { class: "today" } : {} };
      });
    $("data").append(table(["Date", "Fitness (ctl)", "Fatigue (atl)", "Form (ctl − atl)"], rows, [1, 2, 3]));
  }

  // ---- API-key mode ----

  function setUpKeyForm() {
    const saved = savedKey();
    if (saved) {
      $("athlete-id").value = saved.athleteId;
      $("api-key").value = saved.apiKey;
      $("remember").checked = saved.remembered;
    }

    $("key-form").addEventListener("submit", (event) => {
      event.preventDefault();
      const athleteId = $("athlete-id").value.trim();
      const apiKey = $("api-key").value.trim();
      if (!/^(0|i?\d+)$/.test(athleteId)) {
        showNote("The athlete id is i followed by digits (for example i123456), or 0 for the key's own athlete.");
        return;
      }
      let authorization;
      try {
        authorization = "Basic " + btoa(`API_KEY:${apiKey}`);
      } catch {
        showNote("That API key has characters an intervals.icu key never has; paste it again.");
        return;
      }
      saveKey(athleteId, apiKey, $("remember").checked);
      readAll(authorization, athleteId);
    });

    $("remember").addEventListener("change", () => {
      const saved = savedKey();
      if (saved) saveKey(saved.athleteId, saved.apiKey, $("remember").checked);
    });

    $("forget-key").addEventListener("click", () => {
      forgetKey();
      $("api-key").value = "";
      $("remember").checked = false;
      showNote("Your API key was removed from this browser's session and local storage.");
    });
  }

  setUpKeyForm();
})();
