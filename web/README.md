# Elastic Trainer web

Site for viewing uploaded progress (Vite + TypeScript + Preact). This is the scaffold: theme, shell, hash routes.

- `src/components/` holds the trail map: `trailLayout.ts` (port of the app's `TrailLayout.kt`) and `TrailMap.tsx` (read-only SVG),
  plus `Card`, `StatTile` and `Tabs` (the section nav).
- `src/views/Progress.tsx` is pure (results, progress, names, `now`, time zone in). Without
  names it shows the most recently updated programme's days done as a count, with no map. A day run's `sessionId` is
  the app's per-item group id `day{index}.item{n}`, from which the site takes the day; after-run sessions get one line of their own.
- `src/App.tsx` wires the views: once signed in, the shell reads all results (no activity filter, up to the 5,000 cap)
  and days done, shows "Loading…", an error with Try again, or the view, and routes `#/exercise/<id>` to the detail view
  under the Stats tab. If a later results page fails, the pages already read are shown, Progress, Stats and the
  exercise page say just under their heading that totals may be too low (the exercise page: that its history may be
  missing some), with a link to History, and History's Load more resumes from the failed page ("Loading older
  sessions…" while it runs), then says what it loaded (or that the page had nothing new). The same note, without the
  link, shows when the read stopped early or the server sent invalid or repeated rows. A 401 on a read returns to
  sign-in ("You've been signed out. Sign in again to see your results.") and turns off Google auto-select; Sign out drops the data at once, whatever the server replies. If it fails,
  one status line says why (offline, waking up or other), that the results stay hidden, and to press Sign out again.
- Needs Node 18.20 or newer. Run: `npm ci`, then `npm run dev`.
- Keep the dev server on localhost (do not run `vite --host`): the held Node-18 toolchain has dev-server advisories.
- Config: copy `config.example.json` to `config.local.json` (gitignored) and set `googleWebClientId` and `apiBase`.
  `TRAINER_WEB_CLIENT_ID` / `TRAINER_WEB_API_BASE` override the file. Any `vite build` (any mode) fails while the client id is empty; an empty `TRAINER_WEB_CLIENT_ID` overrides the file.
- Checks: `npm run typecheck`, `npm test` (vitest), `npm run build` (output in `dist/`, gitignored; needs the client id). The tests check every colour pair for contrast against `src/theme/tokens.css`,
  and build the site (dummy client id, temp folder) to assert `index.html` has no inline scripts, handlers or style
  attributes, so a strict Content-Security-Policy can be served.
- Names: `npm run build` first runs `scripts/gen-names.mjs`, which writes `generated/names.json` (gitignored) from
  the local handover page via `../scripts/generate-handover-assets.sh`. The page is the first argument, else
  `HANDOVER_PAGE`, else `design/handover/index.html` in this checkout or the main checkout (from a worktree);
  `HANDOVER_PAGE=` (blank) means no page. It keeps short exercise and day names only (40 characters at most), plus
  the after-run names. With no page, or one that does not match its pin, it warns and uses "Day 3" / "Exercise 2"
  labels; `NAMES_STRICT=1` makes that fail the build instead. `--out <file>` or `NAMES_OUT` writes elsewhere.
  `src/names.ts` reads the file (works when it is missing). `NAMES_GENERATOR` is a test-only override, ignored
  outside vitest.
- `names.json` shape: `{ schema: 1, source: "handover" | "fallback", programme: { programmeId, days: [{ index, week,
  title, rest, exerciseIds }], items: [{ exerciseId, name }] }, afterRun: { programmeId, sessions: [{ sessionId,
  title }], items } }`. A day's `index` is `week * 7 + day`. The app's per-item group id is `day{index}.item{position}`,
  where `position` is the item's place in that day's `exerciseIds`. After-run items use the app's group id
  `postrun.item{position}`, where `position` is the item's place in that session of the post-run routine.
- After `vite build`, `postbuild` runs `scripts/check-dist.sh` on `dist/` with the denylist from `HANDOVER_DENYLIST`
  (blank skips), else `denylist.txt` next to the page, else `design/handover/denylist.txt` here or in the main
  checkout. A term in `dist/` fails the build and deletes `dist/` (counts only are printed). With no denylist, a
  build whose names came from the handover page (or with `NAMES_STRICT=1`) fails; a generic-label build prints one
  line and skips. Each week of the handover programme must have exactly 7 days.
- By hand: `npm run check-dist -- <denylist> [distdir]` (distdir defaults to `dist/`). Exit 0 clean, 1 terms found
  (prints counts only), 2 usage or scan error. `npm run names` runs just the names step.
- `npm run build` is the only supported build: a direct `vite build` skips the names step and the dist check.
  Deploy builds must set `NAMES_STRICT=1` so a missing page or denylist fails instead of shipping generic labels.

## End-to-end tests (`npm run e2e`)

`npm run e2e` runs `vite build --mode e2e` (into `dist-e2e/`, never `dist/`) and then Playwright (Chromium only,
`npx playwright install chromium` once if it is missing). Playwright starts `e2e/serve-dist.ts` itself.

- `e2e/serve-dist.ts`: a `node:http` server for `dist-e2e/` on `http://localhost:4792` (`E2E_PORT`), sending the
  production headers from `e2e/csp.ts` (the Content-Security-Policy of `docs/backend-api.md` 5b, Referrer-Policy,
  nosniff; no HSTS on plain http). It routes `/v1/*` to `e2e/mock-api.ts` and refuses paths outside `dist-e2e/`.
  Plain Node 18.19 or newer (`module.register` and `node --import` need it) runs the `.ts` files through `e2e/ts-hooks.mjs`, which strips types with the project's TypeScript.
- `e2e/mock-api.ts`: invented data shaped like `docs/examples/web-*.json`; `POST /v1/auth/nonce`,
  `GET/POST/DELETE /v1/web/session` (cookie, Origin and Content-Type checks), `GET /v1/web/results` (cursor, activity,
  since, limit) and `GET /v1/web/progress`, with the contract's status codes and `{ error, message }` bodies. The
  accepted Origin is the local server's own, standing in for `https://trainer.elasticninja.com`.
- Read scenarios: the fake sign-in's account picks how the mock answers that session's reads. Set it before signing in,
  e.g. `page.addInitScript(() => sessionStorage.setItem("fakeGis.account", "empty"))`. `known` (default): twelve
  results and days done. `empty`: no results, no days. `read-error`: reads get 500. `waking`: reads get 503 with
  `Retry-After: 1`. `load-more-fails`: 600 results; the first two requests for a later page (with a cursor) get 500,
  then they work. `slow`: as `known`, with each read answered after 1.5 s (`SLOW_MS`). `session-ends`: the first read
  gets 401 and ends the session. `no-account`: sign-in gets 403.
- Fake Google sign-in: `--mode e2e` is the only thing that selects it. In that mode `vite.config.ts` ignores
  `config.local.json` and the env, and sets the client id to `e2e-dummy-client-id.invalid`, `apiBase` to `""` and
  `gisScriptUrl` to `/__e2e__/gsi/client`; every other mode gets `https://accounts.google.com/gsi/client`
  (a unit test checks this). The fake (`e2e/fake-gis/client.js`) is served only by the e2e server, never built into
  a `dist`. Being same-origin, it is allowed by the CSP's `script-src 'self'`, so the served CSP is identical to
  production's. Its button returns the credential `fake-<account>.<nonce>`; set
  `sessionStorage["fakeGis.account"] = "no-account"` for the 403 `no_account` case.
- Never deploy `dist-e2e/` (it holds the e2e preview page and is not deny-list checked).
- `e2e/preview.html` (built only by `--mode e2e`, to `dist-e2e/e2e/preview.html`; a unit test checks `dist/` never has it)
  renders the Progress view with invented data from `e2e/progress-fixtures.ts`: `?fixture=empty`, `two-weeks`, `six-weeks`
  (an 8-week programme) or `no-names`, at a fixed `now` (Wed 23 Dec 2026, 12:00) in `Europe/London`.
- `e2e/progress.spec.ts` checks the preview page at both widths. `SCREENSHOTS=1 HANDOVER_PAGE= npm run e2e` also writes
  `docs/screenshots/web-02-progress-*.png`; build with `HANDOVER_PAGE=` so the shots show generic labels, never handover names.
- `e2e/fixtures.ts`: every test fails on a `securitypolicyviolation`, a page error, a console error (a test can allow
  an expected one, such as Chrome's line for a 401) or any request leaving localhost.
- `e2e/shell.spec.ts` runs at 360 and 1280 px (projects `phone-360`, `desktop-1280`): headers, the three tab routes,
  axe (WCAG 2.1 A/AA, no violations) and a full-page screenshot per tab. Screenshots are written to
  `test-results/<test>/` and attached to the HTML report in `playwright-report/` (both gitignored, as is `dist-e2e/`).
  `e2e/signin.spec.ts` rewrites the tracked `docs/screenshots/web-01-*.png` only when run with `UPDATE_SCREENSHOTS=1`.
  `e2e/harness.spec.ts` checks the mock API, the fake sign-in under the CSP and the static server. Its three `test.fail` guard checks show as a red cross in list output but count as passed.

## API client (`src/api/`)

- `createApiClient(fetch, baseUrl?)` in `client.ts`: `fetch` is injected, every call is same-origin with credentials, and every outcome is an `ApiResult` (never a thrown error). Calls: `nonce()` (`POST /v1/auth/nonce`, for sign-in), `signIn(idToken)`, `checkSession()`, `signOut()` (`/v1/web/session`), `listResults({ activity?, pageSize? })` (`GET /v1/web/results`), `readResults(options?, resume?)` and `progress()` (`GET /v1/web/progress`).
- `listResults` keeps the all-or-nothing rule: any failed or malformed page makes the whole read an error.
  `readResults` instead reports a failed or malformed page after the first as an error together with the whole
  pages read before it and a `resume` point; the bad page's data is never used. Passing `resume` back reads on from
  that page, and the caps (5,000 results, the page count) count across all the resumed calls. A failed first page
  of a call is still an error, and the caller keeps its resume point.
- Paging: page size 1..500 (default 500). Reading stops at 5,000 results received, on a repeated cursor, on an empty page that still has a cursor, or after `ceil(5000/size)+1` pages; the result then has `truncated: true`.
- `parse.ts` keeps only the section 4 fields. An invalid or repeated result is dropped and counted in `dropped`. A malformed page envelope, a page over 500 results or a body over 8 MiB is an error (`bad_response`), not partial data.
- Errors (`errors.ts`): `signed_out` (401), `no_account` (403), `too_many_attempts` (403 with no JSON error code, on any call: the CDN per-address limit), `waking_up` (503, `Retry-After` clamped to 1..120 s, default 5) and `generic` (any other status, plus `status: 0` for a network failure).
- `session.ts`: `sessionStateOf(result)` maps a session call to `signed_in`, `signed_out` (with an optional notice) or `unavailable`.
- No browser storage: `tests/no-storage.test.ts` greps `src/` and a built site for storage APIs.
- `e2e/api-client.spec.ts` (project `api-client`) bundles `client.ts` with esbuild and serves it same-origin, so it runs under the real CSP.
