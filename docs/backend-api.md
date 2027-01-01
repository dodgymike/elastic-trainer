# Backend API contract (v0.3.1)

The contract between the Android app (`android/`) and the backend
(`backend/`). Agreed 2026-12-26 between the Android session and the backend session; the backend's
own design is `backend/DESIGN.md`. Changes need both sides to agree, and anything that changes what
leaves the phone needs a DECISIONS.md entry. v0.3 (2026-12-28, ET-74) adds the website's cookie session and read
API (section 5b) and the app's days-done upload (section 5a), for D45 and D46. v0.3.1 (2026-12-28) settles the
review points: paging, the programme limit, per-day noticed times, web sessions and the headers.

Hosting (backend design): AWS eu-west-1, Go on Lambda behind API Gateway, PostgreSQL (Aurora), KMS for token
signing, Terraform. Base URLs: `https://api.trainer.elasticninja.com` (live) and
`https://api.trainer-dev.elasticninja.com` (testing); the dev one exists, the live one does not yet. The website is
`https://trainer.elasticninja.com`, with `/v1/*` routed to the API (section 5b).

## 1. Rules for the repo

- One public repo: `android/` (the app), `backend/` (the service), shared `docs/` and `scripts/`.
- Only the Android session merges into `feat/mvp`; the backend session hands over a branch, its SHA
  and "N of N" tests.
- Never in git: secrets, OAuth client secrets, signing keys, AWS credentials, Terraform state, real
  user data, or health and programme wording.

## 2. Signing in with Google

No passwords. The app uses Android Credential Manager ("Sign in with Google"); the backend checks the
Google ID token and then issues its own tokens.

1. `POST /v1/auth/nonce` (no auth) → `{ "nonce", "expiresIn" }`. Valid 10 minutes, single use. `expiresIn` and `accessTokenExpiresIn` are in seconds.
2. The app asks Credential Manager for a Google ID token with `serverClientId` = the backend's **Web**
   OAuth client ID and `setNonce(nonce)`.
3. `POST /v1/auth/google { "idToken" }` → `{ "accessToken", "accessTokenExpiresIn", "refreshToken", "userId" }`.
   If this reply is lost, the app gets a new nonce and signs in again.
   Per-address limit: a 403 with no JSON `error` code (empty, `{}`, `{"message":..}`, `{"error":null}`, or HTML) on
   any call is the CDN's per-address limit (section 6); on any call the app and site show "Too many requests from this
   network", and a refused sign-in saves nothing. This relies on that limit being the only 403 without a code, so any
   other CDN block rule would show the same message.
4. The backend verifies the ID token with Google's official library: signature (Google's JWKS),
   `iss`, `aud` = the Web client ID, `exp`, and the nonce. It finds or creates the user by Google `sub`.
5. Every API call sends `Authorization: Bearer <accessToken>` (short-lived, about 15 minutes).

### Refreshing: `POST /v1/auth/refresh { "refreshToken" }`

Replies with the same four fields as sign-in: `accessToken`, `accessTokenExpiresIn`, `refreshToken`, `userId`.

Refresh tokens are opaque and never stored; the server keeps only the family's current generation. They rotate in generations within a family.

- a. A bad MAC, an unknown family or an expired family: 401, nothing changes.
- b. The current generation: move to the next generation and return the new pair.
- c. The immediately previous generation, while the new pair is still unused and no more than 48 hours after the
  family moved to it: return the same new refresh token again, with a freshly signed access token. This does not
  start the 48 hours again.
- d. The immediately previous generation after the new pair was used or after those 48 hours, or anything older:
  revoke the family, 401. A generation ahead of the record, or one at the generation cap, also revokes it.
- e. The new pair counts as used at the first API call with its access token, or when its refresh
  token is refreshed.
- A family ends after 60 days without a refresh, or 365 days after sign-in.
- An account keeps its 20 newest sign-ins. A new one ends the oldest beyond that, which then gets a 401 and has to
  sign in again.

The app MUST save the new refresh token durably before it uses the new access token, and run only
one refresh at a time. On 401 from a normal call it refreshes once and retries; a 401 from refresh
means "signed out".

### Other account endpoints

- `POST /v1/auth/logout { "refreshToken" }` → revokes the family. 204, or 503 with `Retry-After` when the server
  could not confirm it. The app clears its tokens at once either way; on a 503 or no network it retries the logout
  in the background a few times, keeping the refresh token only for that. If it never gets through, the family
  ends by itself after 60 days without a refresh. A malformed body or wrong content type gets a 400.
- `DELETE /v1/me` → deletes the account, all its results and its days done, revokes all tokens and ends its web
  sessions. 204. Account deletion is only in the app; the website cannot delete an account.

## 3. What the backend stores about a person

- A backend user id, a keyed hash of the Google account id (`sub`), and created and last-seen times.
- A record of each sign-in: a random id, dates and state, kept after logout until it would have expired, at most
  60 days after its last use and at most 365 days after sign-in (removed by a daily sweep, normally within a day after
  that).
- A request count for the last active minute, to limit abuse.
- After a deletion, the random user id and dates for 14 days, or up to 28 days if a backup is restored (each
  removed by the daily sweep within a day after that). Restoring a backup re-deletes those accounts' results and
  days done.
- Each uploaded result's allow-listed fields, plus when the server received it.
- Days done (section 5a): per programme, each day's newest change (day, done, changed-at) and the newest clear
  time. Kept until the account is deleted.
- A record of each website session: a hash of the opaque session id, the account id, and created and last-used
  times. Removed at expiry (2 hours idle, 12 hours at most) by the daily sweep, normally within a day after that.
- Nothing else: no name, email, photo, locale, device identifier or stored IP address. Google's ID token
  also carries the email, name and picture; the backend and the app drop them at once (D28).
- Logs never contain tokens or request bodies.
- Accounts unused for 24 months are deleted (results and days done with them), at most 50 a day, those unused longest first. When many are due at once,
  some are deleted later, by days or weeks. Expired records are normally removed within a day. Deleted data can remain
  in backups for up to 7 days.

## 4. Uploading results: `POST /v1/results`

Nothing is uploaded unless the user turns on "Upload my results" in Settings (off by default; signing in
alone uploads nothing). Only `ResultExport.UPLOAD_FIELDS` (which includes `resultId`, approved 2026-12-26, D28)
and `EXERCISE_UPLOAD_FIELDS` leave the phone.

```json
{
  "results": [
    {
      "resultId": "client-generated once per result; the idempotency key",
      "sessionId": "exerciseId for a single timer run, or the day's group id for a whole-day run",
      "programmeId": "p28",
      "startedAtEpochMs": 1767000000000,
      "finishedAtEpochMs": 1767001800000,
      "activeSeconds": 1650,
      "completed": true,
      "activity": "training",
      "exercises": [
        { "exerciseId": "e1", "setsCompleted": 3, "repsCompleted": 30, "workSeconds": 240, "skipped": false }
      ]
    }
  ]
}
```

- The server accepts `activity`; the app has sent it since ET-71 (18aed5f).
- One result per single-exercise timer run, and one per "Run whole day" run (one exercise entry per
  timed item, `skipped: true` for skipped ones). Ticks without a timer, pain scores, notes, test
  scores, weights and achievements are never uploaded.
- Idempotent on (user, `resultId`). The first upload wins; a later one with the same `resultId` is
  reported as `duplicate` even if its content differs. `sessionId` is not unique.
- Response 200: `{ "accepted": [resultId…], "duplicate": [resultId…], "rejected": [{ "resultId", "reason" }] }`.
  The app removes accepted and duplicate results from its outbox and keeps rejected ones. If a client
  reuses a `resultId` in one request, the id can appear in more than one list; accepted or duplicate takes
  precedence over rejected. If the `resultId` itself is missing or invalid, the entry is rejected with
  `resultId: ""`.
- Whole request 400 (`error`: `malformed_json`, `unknown_field`, `repeated_field`, `too_many_results`,
  `invalid_request`): malformed JSON, an unknown or repeated field, or more than 50 results. The body must be
  an object with `results`. 413: a body over 256 KB. A bad value inside one result rejects only that result.
  Field names are case-sensitive.
- Values: ids ≤ 64 chars `[A-Za-z0-9._:-]`; plain whole numbers (no `1.0` or `1e3`), non-negative;
  `setsCompleted` ≤ 1,000; `repsCompleted` ≤ 100,000; `workSeconds` and `activeSeconds` ≤ 86,400;
  started ≤ finished, finished at most 24 h ahead of the server; ≤ 100 exercises per result.
- `activity` is exactly `training` or `post_run`. It is the only optional field: a result without it is `training`.
  Any other value, `null` included, rejects that result with `invalid_activity`. It is not checked against
  `programmeId`.
- Rejection reasons: `invalid_result`, `invalid_result_id`, `invalid_session_id`, `invalid_programme_id`,
  `invalid_started_at`, `invalid_finished_at`, `invalid_active_seconds`, `invalid_completed`,
  `invalid_activity`, `invalid_exercises`, `too_many_exercises`, `invalid_exercise`, `finished_before_started`,
  `in_future`, `storage_full`.
- An account holds at most 5,000 results. When a batch goes past that, the new results that fit are accepted in
  the order sent, and each of the others is rejected with `storage_full`. If the account is already full and
  nothing in the batch is accepted or a duplicate, the whole request is a 403 (`error`: `storage_full`).
- An account can store at most 500 results in any 24 hours. A batch that would go past that is a 429
  (`error`: `rate_limited`) with `Retry-After` in seconds, at most 86,400, and nothing in it is stored. Only the new
  results that fit in the account count towards this. An account that is already full gets `storage_full` instead.
- Results that are already stored count towards neither limit, and are reported as before. Both limits are
  approximate when several uploads arrive at once.
- The app keeps `storage_full` results on the phone, apart from other held ones, and sends nothing more for that
  account until the user next opens the app or signs in (D36). A 403 with another code is treated as any other 4xx;
  a 403 with no code is the CDN's per-address limit, treated as a 429 without `Retry-After` (section 6).
- There is no `GET /v1/results` for the app. The website reads results with `GET /v1/web/results` (section 5b).

## 5. The app's outbox

- Results join the outbox only while signed in with uploads switched on, tagged with that `userId`.
  Results finished otherwise are not queued.
- Upload sends only the signed-in user's own entries. Signing out keeps the entries tagged to that
  user for 30 days, never uploading them under another account, then wipes them. Deleting the account, or
  the server reporting it gone, purges that user's entries at once.
- A WorkManager job uploads when the network is available, batches of at most 50, exponential
  backoff; it stops on 4xx other than 401 and 429. A 403 with no JSON `error` code (section 6) backs off like a 429
  without `Retry-After`. On 429 it waits for `Retry-After`, or a backoff if
  that header is missing (capped at 24 h). On `storage_full` (section 4) it stops for that account until the
  user next opens the app or signs in.

## 5a. Days done from the app (D46)

Changes are sent only while "Upload my results" is on and the account has agreed to upload days done (D46); clears
are the exception (below). Bearer auth, as for uploads. Days done go after results in the same upload job. The app
keeps the last set it sent per account and programme and, on each save, sends only the days that changed, each
stamped with the phone time it noticed the change.

### `POST /v1/progress/{programmeId}/changes`

```json
{ "changes": [ { "day": 3, "done": true, "changedAtEpochMs": 1767000000000 } ] }
```

- 1 to 400 changes. `day` is a whole number 0 to 999, unique within one request; `done` is a boolean.
- For each (account, programme, day) the server keeps the change with the newest `changedAtEpochMs`; on a tie,
  `done: false` wins. Changes stamped at or before the programme's clear time (below) are ignored.
- Reply 200 `{ "applied": N, "ignored": N }`. `applied` counts changes that are now the day's stored change, so an
  identical resend gets the same reply.
- Example: `docs/examples/progress-changes.json`.
- Each day is stamped with the time this phone first noticed it done or not done. The sign-in or agreement time is
  used only for days with no stored time, so an old phone cannot bring back days cleared on another phone.
  Exception (phone side, ET-96, ET-97): a pending change stamped at or before a waiting clear's floor is sent as that
  value + 1. After an accepted clear, changes at or before it are stamped after the newest of the clear, the answered
  stamps and the capped unanswered ones, 1 ms apart in queue order, so a day changed again never reuses a stamp it
  was sent with. When a re-stamp lowers a clear to S, changes the old floor had lifted come
  down to S + 1; later ones keep their stamps.
- Backfill: at the account's first agreement and at every agreed sign-in, the app sends `done: true` for each day
  already done and `done: false` for each day it saw become not done, each stamped as above (the agreement or
  sign-in time only when no time is stored). Backfill never sends a clear.

### `POST /v1/progress/{programmeId}/clear`

```json
{ "clearedAtEpochMs": 1767000000000 }
```

- Records the clear time (the newest wins), drops that programme's day rows changed at or before it, and ignores
  changes that arrive later but are stamped at or before it. 204. Clears are the exception to consent: "Delete all
  progress" while signed in sends one whatever the upload switch or agreement says, for every day-based programme and
  every programme sent before. It is queued and retried until it goes through, the account is gone, the user signs
  out (owner decision 2026-12-28) or the app gives up on it (below). Clears go before changes.
- The app stamps a Delete all clear max(phone now, floor) on the first try. The floor is the newest change or clear
  stamp this phone has sent for that programme, including sent with no answer (a lost reply may hide a stored change).
  Stamps the server answered 2xx are never capped; unanswered ones are capped at best known server time + 24 h - 1 s
  (the server refuses only stamps more than 24 h ahead; the 1 s leaves room for changes moved to S + 1 and stepped
  after it). An accepted clear's stamp floors the next clear, and the earlier unanswered stamps it settles are capped
  the same way; its own stamp never is. A clear queued while a changes batch is in flight keeps that batch's stamp
  apart, and only that batch's answer or refusal removes it. Request bodies are unchanged.
- Best known server time: the app keeps one reference, a server `Date` and the phone time it was read. A plausible
  `Date` is used for that run, at most the reference + phone time since + 5 min; a `Date` more than 5 min below the expected
  time is used as is for the run but not saved. The reference is replaced only by a `Date` within 5 min of the expected time, or when there is
  none, it is over 24 h of phone time old, or the phone clock moved back. A wrong reference taken with no bound (none
  saved, over 24 h of phone time old, or the phone clock moved back) can make the caps too loose or too tight for up to 24 h. A high one fails toward `in_future` refusals and
  re-stamps, not lost data. A low one (e.g. a stale but plausible `Date` with none saved) clamps correct higher
  `Date`s down and tightens the caps for up to 24 h, so a Delete all may stay below a change the server already holds
  (a gap the kept floors, below, narrow).
- This phone keeps its floors through sign-out for up to 30 days: per account and server programme id, only
  timestamps and ids (the local programme id when the server id could not be read), in a file that is never backed up. It uses them again when the same account signs back in, so a
  later backfill or Delete all is stamped as if it had never signed out. They go at once when the online account is
  deleted, and are removed the next time the app runs 30 or more days after sign-out. A Delete all does not remove them: the server still holds those
  stamps. Some gaps remain. A backfill or Delete all can still be stamped below a change the server holds (one sent
  by another phone with a fast clock, or by this phone from before its floors were kept), if a clear was given up, if
  a programme had no server id at sign-out or sign-in, if the account was signed out over 30 days, or if floors were
  dropped by the 100-entry cap. The server
  keeps that newer change, so the day can stay done or not done on the server, and on the website, after Delete all.
  It stays until a later change or Delete all from a phone stamped after it, or until the online account is deleted.
  So Delete all normally removes the days but is not a promise.
- If the server refuses a clear with 400 (usually a phone clock over a day fast), the app re-stamps it using the server
  `Date` (never below that floor) and retries with backoff: at once
  for a new reason, otherwise held 1 h, doubling, up to 24 h. That programme's pending changes go after the clear; any
  stamped at or before the new time are moved to just above it. The app never gives up on the error code `in_future`.
  When the clear endpoint is built it must answer a clear stamped more than 24 h ahead with 400 and body
  `{"error":"in_future"}` (the same code results use as a rejection reason), with a test. Any other refusal is given
  up after at least 7 days since its first refusal and at least 8 holds (ET-95): the app drops that clear, sends the
  changes held behind it, and shows one line in Settings. The days stay on the server until the user deletes the online account. No other server change; the
  24 h-ahead rule stays.

### Rules for both

- Any `changedAtEpochMs` or `clearedAtEpochMs` more than 24 h ahead of server time: 400, and the whole request is
  refused; for a clear the body is `{"error":"in_future"}` (5a).
- `programmeId` uses the id rules of section 4 and goes through the same id swap as results (D28, `UploadIds`).
  At most 50 programmes per account: the 51st gets 403 `{"error":"too_many_programmes"}` and nothing is stored. The
  app then drops only that programme's pending changes and clears, keeps its last-sent record, logs a code and carries
  on with results and its other programmes.
- A clear is never refused with `too_many_programmes` and always gets 204. The server keeps its clear time so an older
  change arriving later stays ignored. The server keeps the clear times of at most 50 programmes without days. Past that, a
  clear is still 204 and its own time is kept; the oldest of the others is forgotten. Live on dev from backend
  ee7f161. Agreed with the backend session 2026-12-28 and 2027-01-01 (bus 4882, 4903).
- 400 `invalid_request` covers a repeated day, 0 or more than 400 changes, any bad value and a bad programme id.
  400 `in_future` applies only when nothing else is wrong. Malformed JSON and unknown or repeated fields keep the
  upload codes (section 4).
- A programme whose days are all `done: false` counts towards the 50. A clear that leaves it without days takes it out
  of that count. Both appear in `GET /v1/web/progress` with `daysDone: []`.
- The daily upload limit does not apply to days done; only the per-account minute limit does.
- Otherwise the same 401, `account_gone`, 429, 503 and `Retry-After` rules as uploads (sections 4 and 6).
  Agreed with the backend session 2027-01-01 (bus 4624, 4625).
- Included in `DELETE /v1/me`, the inactive-account sweep and the re-delete after a backup restore.

## 5b. The website (trainer.elasticninja.com)

A read-only view of the signed-in person's uploaded results and days done, in the app's look (D45).

### Hosting (not yet set up)

- Same origin: `https://trainer.elasticninja.com` is served by CloudFront, which routes `/v1/*` to the API. No CORS.
- Unsettled: hosting is not set up yet and needs the owner's approval of the plan and the price. Until then the site
  talks to the dev backend; there is no live site yet.
- Caching: `index.html` is `no-cache`; hashed assets are `immutable`.
- Deploy takes a `web/dist` built on the owner's machine (exercise and day names come from the local handover).
  `web/dist` is never committed.
- Response headers (set by a CloudFront function, not a response-headers policy; error pages served by CloudFront
  itself do not carry them): HSTS, `Referrer-Policy: no-referrer`,
  `X-Content-Type-Options: nosniff`, and this Content-Security-Policy:

```
default-src 'self'; script-src 'self' https://accounts.google.com/gsi/client;
style-src 'self' https://accounts.google.com/gsi/style; frame-src https://accounts.google.com/gsi/;
connect-src 'self' https://accounts.google.com/gsi/; img-src 'self' data:; font-src 'self';
object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'
```

### Signing in

1. `POST /v1/auth/nonce` (section 2).
2. In the browser, Google Identity Services `initialize({ client_id, nonce })` with the same Web client ID.
3. `POST /v1/web/session { "idToken" }` → 204 and
   `Set-Cookie: __Host-et_web=<opaque>; HttpOnly; Secure; SameSite=Strict; Path=/`. The ID token is verified as in
   section 2, step 4, except that no account is created. A session ends after 2 hours idle or 12 hours at most.
   No tokens are kept in browser JavaScript storage. A new sign-in in the same browser replaces and ends the old
   session. An account keeps its 5 newest web sessions. Signing in on the web counts as using the account for the
   24-month rule (section 3).
4. A Google account with no backend account gets 403 `{ "error": "no_account" }` and nothing is created: accounts are
   created only from the app, where uploads are agreed. After an account is deleted, the cookie gets a plain 401 and
   signing in again gets 403 `no_account`; web replies never use `account_gone`.

- `GET /v1/web/session` → 200 `{ "signedIn": true }`, or 401.
- `DELETE /v1/web/session` → 204 and clears the cookie, also when there is no live session. If the database can't be
  reached: 503, and the cookie stays.
- Two session cookies in one request: 401 `unauthorized`.
- A session ends between 1 h 55 min and 2 h after its last request (the 2-hour idle rule, checked in coarse steps).

### Cookie and CSRF rules

- The cookie is accepted only on `/v1/web/*`, never on bearer routes.
- State-changing cookie calls (today `POST` and `DELETE /v1/web/session`) need `Origin` exactly
  `https://trainer.elasticninja.com` and `Content-Type: application/json`; a wrong Content-Type gets 400
  `invalid_content_type`, as on the other routes. Reads are `GET`.
- Every `/v1/web/*` reply sends `Cache-Control: no-store`.
- The web reads (`GET /v1/web/session`, `/v1/web/results`, `/v1/web/progress`) answer 403 `bad_origin` when the
  browser sends `Sec-Fetch-Site` with any value other than `same-origin`. The site calls the API only with `fetch`
  from its own pages (no service worker on another origin, no API address opened as a page). Agreed with the backend
  session 2027-01-01 (bus 4631).

### `GET /v1/web/results`

Query: `activity=training|post_run`, `since=<epochMs>` (compared with `startedAtEpochMs`), `cursor=<opaque>`,
`limit=<1..500>` (default 100).

```json
{ "results": [ { "resultId": "…", "…": "the upload fields of section 4" } ], "nextCursor": "opaque or null" }
```

- Each result has exactly the upload fields of section 4 and nothing else (not the receive time).
- `since` is inclusive. Unknown, repeated or badly written query parameters: 400 `invalid_request`.
- Web reads share the account's 60 requests a minute with the app. The site reads pages one after another with
  `limit=500` (at most 11 requests for the 5,000 cap). On a 429 it stops and shows what it has, with Load more to
  resume after the wait (D59); it does not retry on its own. Agreed with the backend session 2027-01-01 (bus 4626).
- Ordered by `startedAtEpochMs`, newest first, `resultId` breaking ties. `nextCursor` is `null` on the last page.
- A page may hold fewer results than `limit` (the database reply has a size cap), so only `nextCursor: null` means the
  end. A cursor used with a different `activity` or `since` gets 400 `invalid_cursor`.
- Agreed: leaving out `activity` returns both kinds. A result uploaded without `activity` is returned with
  `"activity": "training"`.
- Agreed codes: `bad_origin` (a state-changing cookie call with a wrong `Origin`), `invalid_token` (a bad Google ID
  token on `POST /v1/web/session`) and `invalid_cursor`.
- Example: `docs/examples/web-results-page.json`.

### `GET /v1/web/progress`

```json
{ "programmes": [ { "programmeId": "p-demo", "daysDone": [0, 1, 3], "updatedAtEpochMs": 1767000000000 } ] }
```

- The merged view of section 5a: `daysDone` ascending; `updatedAtEpochMs` is the newest change or clear.
- Example: `docs/examples/web-progress.json`.

### Stats

- No stats endpoint in v1. The browser works out stats from the pages it reads (at most 5,000 results, the account
  limit). The user's time zone is never sent.

## 6. General

- HTTPS only (release builds refuse anything else); JSON, UTF-8, epoch milliseconds in UTC.
- Versioned paths (`/v1/...`); additive changes only within v1.
- Errors: `{ "error": "machine_code", "message": "text" }` with 400, 401, 403, 404, 405 (known path, wrong
  method; sends `Allow`), 409, 413, 429, 5xx. A wrong content type is a 400. API Gateway sends some errors
  itself (throttling, oversized requests) without this body or `Retry-After`, so the app decides by status
  code and treats the body as optional. A 204 has no body.
- Account gone: when the token belongs to an account that is being deleted or was deleted (a deletion
  record, kept 14 days), every signed-in call and refresh reply
  `401 { "error": "account_gone" }`, including `DELETE /v1/me`, where the app treats it as success (an
  earlier delete got through). Google sign-in never replies `account_gone`: one that meets a deletion either creates a new, empty account or
  gets an ordinary 401 and is tried again. An account that is simply not found gets an ordinary 401. The app purges
  that account's queued results only on status 401 with exactly this code, never on a 404 or a bare 401
  (API Gateway sends 404s of its own). Logout replies 204 (or 503, see section 2; 400 for a malformed body).
- Waking up: the first request after a quiet spell can take several seconds or get `503` with
  `Retry-After: 5`. The app treats a 503 as "try again later" (honouring `Retry-After` when present) on
  sign-in, refresh and upload; a 503 from refresh never signs anyone out.
- Rate limits: per user, plus an overall limit on `/v1/auth/*`, both 429. Uploads also have a daily limit (section 4).
- Per-address limit (CloudFront): 600 requests per network address per 5 minutes, counting every request, not only
  sign-in. A blocked call gets a 403 with no JSON `error` code. The one rule, in the app and the site: a 403 has no
  code when its body is not a JSON object or its `error` is missing, null, not a string or blank (`""`, spaces); any
  other string, such as `"Forbidden"`, is a code and keeps the 403's meaning.
  The app and the site treat it on any call as a 429 without `Retry-After` (uploads, days done and logout back off
  and retry; refresh never signs out) and show "Too many requests from this network. Wait a few minutes, then try
  again." Agreed with the backend session 2027-01-01 (bus 4905, ET-99).
- `GET /v1/health` (no auth) for monitoring.
- The app reads the base URL from the gradle property `-Pbackend.url=`; empty means uploads are off.
  Debug builds may use `http://10.0.2.2:<port>` on the emulator.

## 7. Set up by the owner (Google Cloud)

- An OAuth consent screen with the `openid` scope only. Sign in with Google still puts the email, name and
  picture in the ID token; both sides discard them.
- A **Web** OAuth client: its client ID is the backend's `aud` and the app's `serverClientId`. Its
  secret is not used.
- **Android** OAuth clients for `com.elasticninja.trainer`, one per signing key SHA-1 (each build
  machine's debug key, the release key later).
- On the same Web client, `https://trainer.elasticninja.com` as the only authorised JavaScript origin (no
  localhost; local development of the site uses a mock API).
- Client IDs are not secret; they go in a gitignored properties file or the build config.

## 7a. Posting to Strava (planned, not built; parked, D41)

Agreed with the backend session on 2026-12-27; nothing is built until the owner says go (a Strava subscription is
needed to create the Strava API application).
- Only while "Upload my results" is on, and only with a separate "Post to Strava" switch (off by default).
- Connect: `POST /v1/strava/connect` returns a Strava authorize URL (scope `activity:write` only) with a signed,
  single-use, 10-minute `state` bound to the user. Strava redirects to the backend, which checks `state` and sends a
  short-lived one-time code to the app's deep link. The app then calls `POST /v1/strava/complete {code}` with its own
  access token; the backend checks it is the same user before exchanging anything with Strava. A link is never
  completed from the browser alone.
- `GET /v1/strava/status` → `{connected}`. `DELETE /v1/strava` deauthorizes at Strava (short timeout) and deletes
  the backend's Strava data whether or not Strava answers; account deletion does the same. Activities already posted
  stay on Strava; the app says so first.
- `POST /v1/strava/posts {postId, kind: "training_day"|"post_run", resultIds (≤ 50, stored, the user's own),
  title: {key[, day]}, utcOffsetMinutes}`. One post per training day marked done and one per post-run routine. A
  result can be in only one post (409 `already_posted`). The backend renders a fixed, generic title from the key,
  posts sport type Workout with `elapsed_time` = the sum of the results' `activeSeconds` and the local start from the
  offset (used for that call only, not stored), and leaves visibility to the athlete's Strava default.
- Replies: `posted`, `duplicate`, `unknown`. Strava's create call has no idempotency key, so `unknown` (reply lost) is
  final: at worst a post is missed, never doubled. No server-side queue; the app's outbox retries 429 and 503.
  Errors: 409 `strava_not_connected`, 422 `unknown_result` / `invalid_title`, 503 when Strava is down.
- Stored: the Strava refresh token encrypted with the backend's KMS key and bound to the user id, connected-at, and
  per post its id, result ids, state and (only if needed) the Strava activity id. No Strava athlete id, name or photo;
  access tokens are not stored.

## 8. Later

- Strava upload through the backend, if chosen: the backend would hold the Strava client secret and
  each user's Strava tokens, and send only time, type and title.
