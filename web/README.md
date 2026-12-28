# Elastic Trainer web

Site for viewing uploaded progress (Vite + TypeScript + Preact). This is the scaffold: theme, shell, hash routes.

- `src/components/` holds the trail map: `trailLayout.ts` (port of the app's `TrailLayout.kt`) and `TrailMap.tsx` (read-only SVG). Progress shows it with temporary synthetic demo data (12 of 28 days) until the reads are wired.
- Needs Node 18.20 or newer. Run: `npm ci`, then `npm run dev`.
- Keep the dev server on localhost (do not run `vite --host`): the held Node-18 toolchain has dev-server advisories.
- Config: copy `config.example.json` to `config.local.json` (gitignored) and set `googleWebClientId` and `apiBase`.
  `TRAINER_WEB_CLIENT_ID` / `TRAINER_WEB_API_BASE` override the file. Any `vite build` (any mode) fails while the client id is empty; an empty `TRAINER_WEB_CLIENT_ID` overrides the file.
- Checks: `npm run typecheck`, `npm test` (89 tests), `npm run build` (output in `dist/`, gitignored; needs the client id). The tests check every colour pair for contrast against `src/theme/tokens.css`,
  and build the site (dummy client id, temp folder) to assert `index.html` has no inline scripts, handlers or style
  attributes, so a strict Content-Security-Policy can be served.
