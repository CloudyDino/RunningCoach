# RunningCoach web demo

An early, **read-only** browser test: a static page, served by GitHub Pages at
<https://cloudydino.github.io/RunningCoach/>, that reads your intervals.icu data straight from the browser. Its purpose
is to prove that intervals.icu's CORS headers let a page with no server call the API, so you can try RunningCoach's
data access before installing the desktop app. It is not a port of the app.

- Plain HTML, CSS and JavaScript, no build step and no third-party scripts. A Content Security Policy only lets the
  page connect to `https://intervals.icu`.
- It sends only GET requests, plus the OAuth code exchange and the Disconnect (token revoke) call in OAuth mode. It
  reads your athlete name, your calendar from today to 14 days ahead (date, name, category), and your wellness from
  7 days back to 14 ahead (Fitness `ctl`, Fatigue `atl`, Form `ctl − atl`), in your browser's local dates.
- Each request shows its status. **CORS or network error** means the browser couldn't read intervals.icu's response;
  **HTTP 401/403** means CORS worked and intervals.icu turned the credentials down.
- [Privacy policy](privacy.html): there is no server; keys and tokens stay in your browser.

## Test it with an API key

1. On intervals.icu, open [Settings](https://intervals.icu/settings) and, under Developer Settings near the bottom,
   copy your API key (and, optionally, your athlete id, such as `i123456`).
2. Open <https://cloudydino.github.io/RunningCoach/>, leave the athlete id as `0` (yourself) or enter yours, paste
   the key, and press **Read my data**.
3. The key is sent only to intervals.icu, as HTTP Basic auth with the user name `API_KEY`, as the desktop app does. It
   is kept in the tab's session storage, or in local storage if you tick **Remember on this device**; **Forget key**
   removes it from both. Regenerate the key in intervals.icu if you think it leaked.

To run it locally instead: `python3 -m http.server -d web-demo 8000` and open <http://localhost:8000/>.

## OAuth (prepared, disabled)

The **Sign in with intervals.icu** button uses OAuth with PKCE (S256) as a public client, so no client secret is
involved ([intervals.icu OAuth support](https://forum.intervals.icu/t/intervals-icu-oauth-support/2759)). It stays
disabled until [`config.js`](config.js) has a `clientId`. To enable it:

1. Apply at <https://intervals.icu/oauth/apply> with the privacy policy URL
   `https://cloudydino.github.io/RunningCoach/privacy.html`.
2. On the app's management page, flag it as a **public client** and register the exact redirect URI
   `https://cloudydino.github.io/RunningCoach/` (public clients get no localhost exception; also register
   `http://localhost:8000/` to test locally, and set `redirectUri` in `config.js` to match).
3. Once approved, put the client id in `config.js` (never a secret) and push to `main`.

It asks for `ACTIVITY:READ,WELLNESS:READ,CALENDAR:READ,SETTINGS:READ`, exchanges the code at
`https://intervals.icu/api/oauth/token`, keeps the token in session storage only, and calls the API with
`Authorization: Bearer`. **Disconnect** revokes the token with `DELETE /api/v1/disconnect-app`.

## Deploying

[`.github/workflows/pages.yml`](../.github/workflows/pages.yml) publishes this folder to GitHub Pages on every push
to `main` that touches `web-demo/`, or when run by hand.
