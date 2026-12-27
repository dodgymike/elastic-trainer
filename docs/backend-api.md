# Backend API contract (v0.2)

The contract between the Android app (`android/`) and the backend
(`backend/`). Agreed 2026-12-26 between the Android session and the backend session; the backend's
own design is `backend/DESIGN.md`. Changes need both sides to agree, and anything that changes what
leaves the phone needs a DECISIONS.md entry.

Hosting (backend design): AWS eu-west-1, Go on Lambda behind API Gateway, PostgreSQL (Aurora), KMS for token
signing, Terraform. Base URLs: `https://api.trainer.elasticninja.com` (live) and
`https://api.trainer-dev.elasticninja.com` (testing); neither exists yet.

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
- `DELETE /v1/me` → deletes the account and all its results, revokes all tokens. 204.

## 3. What the backend stores about a person

- A backend user id, a keyed hash of the Google account id (`sub`), and created and last-seen times.
- A record of each sign-in: a random id, dates and state, kept after logout until it would have expired, at most
  60 days after its last use and at most 365 days after sign-in (removed by a daily sweep, normally within a day after
  that).
- A request count for the last active minute, to limit abuse.
- After a deletion, the random user id and dates for 14 days, or up to 28 days if a backup is restored (each
  removed by the daily sweep within a day after that).
- Each uploaded result's allow-listed fields, plus when the server received it.
- Nothing else: no name, email, photo, locale, device identifier or stored IP address. Google's ID token
  also carries the email, name and picture; the backend and the app drop them at once (D28).
- Logs never contain tokens or request bodies.
- Accounts unused for 24 months are deleted, at most 50 a day, those unused longest first. When many are due at once,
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

- The server accepts `activity`; the app doesn't send it yet.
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
  account until the user next opens the app or signs in (D36). A 403 without that code is treated as any other 4xx.
- `GET /v1/results` is not in v1. When added it pages by server receive time.

## 5. The app's outbox

- Results join the outbox only while signed in with uploads switched on, tagged with that `userId`.
  Results finished otherwise are not queued.
- Upload sends only the signed-in user's own entries. Signing out keeps the entries tagged to that
  user for 30 days, never uploading them under another account, then wipes them. Deleting the account, or
  the server reporting it gone, purges that user's entries at once.
- A WorkManager job uploads when the network is available, batches of at most 50, exponential
  backoff; it stops on 4xx other than 401 and 429. On 429 it waits for `Retry-After`, or a backoff if
  that header is missing (capped at 24 h). On `storage_full` (section 4) it stops for that account until the
  user next opens the app or signs in.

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
- Rate limits: per user, plus an overall limit on `/v1/auth/*`, both 429. No per-IP limit in v1. Uploads also have
  a daily limit (section 4).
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
