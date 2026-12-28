# Elastic Trainer web

Site for viewing uploaded progress (Vite + TypeScript + Preact). This is the scaffold: theme, shell, hash routes.

- `src/components/` holds the trail map: `trailLayout.ts` (port of the app's `TrailLayout.kt`) and `TrailMap.tsx` (read-only SVG). Progress shows it with temporary synthetic demo data (12 of 28 days) until the reads are wired.
- Needs Node 18.20 or newer. Run: `npm ci`, then `npm run dev`.
- Keep the dev server on localhost (do not run `vite --host`): the held Node-18 toolchain has dev-server advisories.
- Config: copy `config.example.json` to `config.local.json` (gitignored) and set `googleWebClientId` and `apiBase`.
  `TRAINER_WEB_CLIENT_ID` / `TRAINER_WEB_API_BASE` override the file. Any `vite build` (any mode) fails while the client id is empty; an empty `TRAINER_WEB_CLIENT_ID` overrides the file.
- Checks: `npm run typecheck`, `npm test` (vitest), `npm run build` (output in `dist/`, gitignored; needs the client id). The tests check every colour pair for contrast against `src/theme/tokens.css`,
  and build the site (dummy client id, temp folder) to assert `index.html` has no inline scripts, handlers or style
  attributes, so a strict Content-Security-Policy can be served.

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
- Fake Google sign-in: `--mode e2e` is the only thing that selects it. In that mode `vite.config.ts` ignores
  `config.local.json` and the env, and sets the client id to `e2e-dummy-client-id.invalid`, `apiBase` to `""` and
  `gisScriptUrl` to `/__e2e__/gsi/client`; every other mode gets `https://accounts.google.com/gsi/client`
  (a unit test checks this). The fake (`e2e/fake-gis/client.js`) is served only by the e2e server, never built into
  a `dist`. Being same-origin, it is allowed by the CSP's `script-src 'self'`, so the served CSP is identical to
  production's. Its button returns the credential `fake-<account>.<nonce>`; set
  `sessionStorage["fakeGis.account"] = "no-account"` for the 403 `no_account` case.
- `e2e/fixtures.ts`: every test fails on a `securitypolicyviolation`, a page error, a console error (a test can allow
  an expected one, such as Chrome's line for a 401) or any request leaving localhost.
- `e2e/shell.spec.ts` runs at 360 and 1280 px (projects `phone-360`, `desktop-1280`): headers, the three tab routes,
  axe (WCAG 2.1 A/AA, no violations) and a full-page screenshot per tab. Screenshots are written to
  `test-results/<test>/` and attached to the HTML report in `playwright-report/` (both gitignored, as is `dist-e2e/`).
  `e2e/harness.spec.ts` checks the mock API, the fake sign-in under the CSP and the static server. Its three `test.fail` guard checks show as a red cross in list output but count as passed.
