# RunningCoach web demo

An early, **read-only** browser test: a static page, served by GitHub Pages at
<https://cloudydino.github.io/RunningCoach/>, that reads your intervals.icu data straight from the browser. Its purpose
is to prove that intervals.icu's CORS headers let a page with no server call the API, so you can try RunningCoach's
data access before installing the desktop app. It is not a port of the app.

- Plain HTML, CSS and JavaScript, no build step and no third-party scripts. A Content Security Policy only lets the
  page connect to `https://intervals.icu`.
- It sends only GET requests. It reads your athlete name, your calendar from today to 14 days ahead (date, name, category), and your wellness from
  7 days back to 14 ahead (Fitness `ctl`, Fatigue `atl`, Form `ctl − atl`), in your browser's local dates.
- Each request shows its status. **CORS or network error** means the browser couldn't read intervals.icu's response;
  **HTTP 401/403** means CORS worked and intervals.icu turned the credentials down.
- [Privacy policy](privacy.html): there is no server; your key stays in your browser.

## Test it with an API key

1. On intervals.icu, open [Settings](https://intervals.icu/settings) and, under Developer Settings near the bottom,
   copy your API key (and, optionally, your athlete id, such as `i123456`).
2. Open <https://cloudydino.github.io/RunningCoach/>, leave the athlete id as `0` (yourself) or enter yours, paste
   the key, and press **Read my data**.
3. The key is sent only to intervals.icu, as HTTP Basic auth with the user name `API_KEY`, as the desktop app does. It
   is kept in the tab's session storage, or in local storage if you tick **Remember on this device**; **Forget key**
   removes it from both. Regenerate the key in intervals.icu if you think it leaked.

To run it locally instead: `python3 -m http.server -d web-demo 8000` and open <http://localhost:8000/>.

## Deploying

[`.github/workflows/pages.yml`](../.github/workflows/pages.yml) publishes this folder to GitHub Pages on every push
to `main` that touches `web-demo/`, or when run by hand.
