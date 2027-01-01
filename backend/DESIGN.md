# Backend design (AWS)

Status: v0.6. Approved by the owner on 2026-12-26, then revised after a security and a privacy review, and again on
2026-12-27 when the owner moved the data to PostgreSQL (Aurora). This is the public version: operational and
security-review notes are kept outside the repo. Covers ET-20 (results upload) and ET-21 (sign-in; the offline queue
itself is in the app). The app-facing contract is `docs/backend-api.md` (v0.2); section 4 explains the choices behind
it.

**Deployed to `dev` on 2026-12-27**, on API Gateway's default address. Nobody can sign in yet: that needs the owner's
Google Web client id. So far:
- Built and joined on PostgreSQL: every route in the contract, and the daily sweep.
- In place for `dev`: the secrets, the database and its tables, and the service. The outside checks pass, and the sweep
  has run once against the empty database.
- Built, and never used on a real restore: the restore tool.
- Live for `dev`: `https://api.trainer-dev.elasticninja.com`, with its certificate and DNS. The default address still
  works too.

## 1. Summary

A small HTTPS API: an API Gateway HTTP API in front of one Go Lambda function, with its data in PostgreSQL (Aurora).
Terraform creates everything except the database. AWS KMS holds the signing keys and Secrets Manager holds the database
passwords, so this public repo has no secrets in it.

```
Android app --HTTPS--> API Gateway (HTTP API) --> Lambda "api" (Go) --> RDS Data API --> PostgreSQL (Aurora)
                                                   |-> KMS (sign and MAC)
                                                   '-> Google public keys (JWKS)
EventBridge, daily -----------------------------> Lambda "sweep" (Go) --> RDS Data API --> PostgreSQL (Aurora)
```

The database can pause when idle, and a request then wakes it. So the first request after a quiet spell can be slow or
get a 503 with `Retry-After`, and the app tries again.

## 2. Decisions

| Area | Choice | Why, and what was rejected |
|---|---|---|
| Language | Go, latest stable | Google publishes an ID-token library for Go. One static binary starts quickly and has few dependencies to patch. Python would also work, but needs more third-party packages for JWTs and strict validation. |
| Compute | Lambda, `provided.al2023`, arm64 | Nothing runs when nobody uses it. Containers or a VM would cost more and need patching. |
| Front door | API Gateway HTTP API | Cheaper and simpler than a REST API. |
| Database | PostgreSQL (Aurora), through the RDS Data API | The owner's choice (section 13). It makes deleting an account one transaction, and constraints check the data. DynamoDB, the first choice, would also have worked: every lookup is by user. The price of the change is a wait while the database resumes, and passwords to look after. |
| Sign-in | Google ID token, then our own tokens | As in the contract. Cognito was rejected: it adds a second user store, and we want to hold as little as possible. |
| Keys | KMS: one P-256 signing key, one HMAC key | The keys never leave KMS or enter Terraform state. |
| Infrastructure | Terraform, including the DNS records | State is remote, encrypted and locked, and never in git. |
| Address | `api.trainer.elasticninja.com`, `api.trainer-dev.elasticninja.com` | See section 10. |
| Region | `eu-west-1` (Ireland) | Keeps the data in the EU. |

## 3. Tokens

### Google sign-in
1. `POST /v1/auth/nonce` returns a nonce valid for 10 minutes: random bytes, an expiry and an HMAC. Nothing is stored.
2. The app passes the nonce to Credential Manager, then sends the ID token to `POST /v1/auth/google`.
3. The backend checks the signature, `aud` and `exp` with `google.golang.org/api/idtoken`. That library does NOT check
   the issuer and also accepts ES256 tokens signed with Google's IAP keys, so our code must also require:
   `iss` is `accounts.google.com` or `https://accounts.google.com`; `alg` is RS256; `sub` is present; the nonce has
   our HMAC and has not expired.
4. Only after all of those pass is the nonce recorded as used. The insert does nothing if it is already there, and the
   sign-in is then refused, so an ID token works once.
5. The user is found or created by a keyed hash of `sub` (see MACs), in one statement on a unique column, so two
   sign-ins cannot create two users.

Google's token also carries the email, name and picture by default. Only `sub` and the fields needed for checking are
used; the rest is dropped at once, and `sub` itself is never stored. A test with a made-up email, name and `sub` shows
that none of them reaches the database or logs, only the keyed hash of `sub`.

A sign-in never attaches to a deleted account: it waits for a deletion in progress, then creates a new user. The deleted
account's own tokens get a 401, with the code `account_gone` while its deletion record is kept.

If the reply is lost, the app asks for a new nonce and signs in again.

### Access token
A JWT signed with ES256 by KMS, valid for 15 minutes. Claims: `iss`, `aud`, `sub` (our user id), `fam` (token family),
`gen`, `iat`, `exp`, plus `kid` in the header. It is verified in memory with the public key: only ES256 is accepted,
`kid` must be known, and `iss`, `aud` and `exp` are checked with a small clock allowance. KMS returns DER signatures,
which are converted to the form JWTs use. The keys, `iss` and `aud` differ per environment. Every request also reads
the family record, so logout and account deletion take effect at once.

### Refresh token
Format: `v1.<key id>.<userId>.<familyId>.<generation>.<MAC>`. The MAC comes from the KMS HMAC key. The database stores
only the current generation, never the token or a hash of it, so a leaked database cannot be used to sign in.

**Rotation rule (the exact wording for the contract)**
1. A bad MAC, unknown family or expired family returns 401 and changes nothing.
2. The current generation: move to the next one and return the new pair.
3. The immediately previous generation, while the new pair is unused and no more than 48 hours after the family moved
   to it: return the same new refresh token again, with a freshly signed access token. This does not start the 48 hours
   again.
4. The immediately previous generation after the new pair was used or after those 48 hours, or anything older: revoke
   the family, return 401.
5. The new pair counts as used at the first API call with its access token, or when its refresh token is refreshed.

The app MUST save the new refresh token durably before it uses the new access token, and must run one refresh at a
time. A family ends after 60 days without a refresh, or 365 days after sign-in.

This replaces the 60-second window discussed earlier. A phone that loses a reply may have no network for hours, and
would then be signed out. "Until the new pair is used" closes sooner than 60 seconds in the normal case, and the limit
of 48 hours leaves time for a long outage. After a longer one, a phone that lost the reply has to sign in again.

**How it is applied**
- Moving to the next generation is one conditional `UPDATE`: the family exists, its generation is the expected one and
  it has not expired. If the condition fails, read again and apply the rule afresh.
- That `UPDATE` also stores the time, in `advanced_at`. A repeat of it changes nothing, so the 48 hours count from the
  move itself. They are compared in whole seconds with the function's clock, and exactly 48 hours is still in time. The
  length is `previousWindow` in `internal/session/session.go`.
- Families from before `advanced_at` count from the migration that added it. A build from before it doesn't write it,
  but its moves set the expiry 60 days ahead, so the later of `advanced_at` and 60 days before the expiry is used. In
  the last 60 days of a family's year the expiry is nearer than that, and only `advanced_at` counts. So deploy the code
  within 48 hours of that migration, and after a rollback go forward again just as soon.
- Marking a pair as used is conditional on the same generation, and is safe to repeat.
- No update creates a missing user or family, so nothing is recreated after an account is deleted.
- Logout with a valid MAC revokes the family at any generation and returns 204. A bad token also returns 204 and
  changes nothing. If the server can't confirm the logout, it returns 503 and the app tries again.

### Website session
The website's sign-in, from contract section 5b. The code is in `internal/httpapi/web.go` and
`internal/pgstore/websessions.go`.

- The session id is 32 random bytes in base64url. The database stores only its SHA-256; a plain hash is enough for a
  random value of that length. The id is in the cookie and nowhere else, and is never logged.
- Every request checks both limits in its SQL: 2 hours since the last recorded use and 12 hours since sign-in. The
  sweep only tidies up.
- A use is recorded only when the one recorded is at least 5 minutes old, so most requests write nothing for it. The
  2 hours count from the recorded use. So a session can end up to 5 minutes early, between 1 h 55 min and 2 h after its
  last request, and never late.
- Sign-in checks the Google token and spends its nonce as for the app, and then creates the session in one statement. It
  never creates an account. The same statement ends the session of the browser's old cookie, whichever account it was
  of, sets the account's last-used date, and removes all but the 5 newest sessions (`MaxWebSessions`).
- **Five at most, also at once:** the statement locks the user's row, and does nothing if that row has changed since the
  statement began, because it might then not see another sign-in's session. The code then sends it again, at most 8
  times, and after that replies 503. Every sign-in changes the row, so they take turns.
- The routes exist only if `WEB_ORIGIN` is set; otherwise they answer 404. `POST` and `DELETE` check `Origin`, then
  `Content-Type`, before anything else. Two session cookies in one request are refused with a 401.
- API Gateway tidies up cookie names in its event, so it also copies the `Cookie` header as sent into `X-Sent-Cookie`,
  overwriting a caller's own, and `cmd/api` reads cookies only from there.
- Web routes read only the cookie and the other routes only the bearer token. A deleted account gets a plain 401.
- Reads count towards the same limit per user as the app's requests. Signing out doesn't, and it also works without a
  live session, like the app's logout. Only signing in counts as using the account.

### MACs
HMAC-SHA-256 through KMS, with the full 32-byte tag in base64url. A MAC is checked by computing it again with
`GenerateMac` and comparing in constant time; `VerifyMac` is not used, and the function has no right to call it. The
input starts with its purpose, so a nonce can never pass as a refresh token:
- `et-nonce-v1|<random>|<expiry>`
- `et-refresh-v1|<key id>|<userId>|<familyId>|<generation>`
- `et-web-cursor-v1|<key id>|<userId>|<activity>|<since>|<position>`, for the website's pages (section 4)
- `et-google-sub-v1|<sub>`, whose tag makes the `googleKey` stored in place of the Google account id

No field may contain the separator. Length, number of parts and generation are bounded before KMS is called.

### Key rotation
The key id is in every token. `cmd/api` takes one key of each kind today, so accepting two is still to be added. To
rotate: add the new key, sign with it, accept both, then retire the old key once its tokens have expired (15 minutes for
access tokens, up to 365 days for refresh tokens). If a signing or token key is suspected of misuse, retire it at once;
everyone signs in again.

The key behind `googleKey` is the exception. It is the same HMAC key today, but has its own setting, because replacing
it would cut every user off from their account. `googleKey` is `1.` plus the tag, where `1` is the version of the key.
Moving to a new version needs a relinking step first, which gives every account its new `googleKey`. That step isn't
built. So that key is never deleted.

## 4. Choices behind the contract

1. `resultId` is the idempotency key, unique per user. The owner has approved uploading it.
2. The refresh rule is the one in section 3, not a 60-second window.
3. New `POST /v1/auth/nonce`. Google recommends a server-checked nonce to stop replay.
4. Limits are per user and overall; IP addresses are not stored.
5. Whole-request and per-result errors are separate. Malformed JSON, an unknown field, or too many results return 400
   for the whole request, and a body over 256 KB returns 413. A bad value in one result puts only that result in
   `rejected`, so one bad record cannot block the queue.
6. The first upload of a `resultId` wins. A later one with different content is reported as `duplicate`.
7. An account holds at most 5,000 results and can store at most 500 in any 24 hours. At the first limit, what fits is
   stored and the rest is rejected one by one, so the app knows which results are safe; an account that is already full
   gets a 403. The second limit passes with time, so it is a 429 for the whole batch, with `Retry-After`. Only the
   results that fit in the account count towards it. Repeats count
   towards neither, so sending a batch again never turns an accepted result into a refused one. The limits are
   approximate when several uploads arrive at once. The numbers are `MaxStoredResults` and `MaxDailyResults` in
   `internal/pgstore/results.go`.
8. An account keeps its 20 newest sign-ins (`MaxFamilies` in `internal/pgstore/families.go`), counting ended ones. A new
   sign-in removes the oldest beyond that, and a removed one has to sign in again.
9. `activity` says which kind of activity a result is of. It is optional, so an app that doesn't send it keeps working,
   and it has a fixed list of values, so it can't hold free text.
10. Days done (contract section 5a) merge by time: for each day the newest change wins, and "not done" wins a tie. A day
    that is no longer done keeps its row, or an older "done" arriving late would bring it back. So a programme whose
    days are all "not done" is still a stored programme: it counts towards the 50, and the website's view lists it with
    no days. Only a clear takes it out of the count.
11. `applied` counts the changes that are now their day's stored change, so sending a request again gives the same
    answer. The rest are `ignored`. One bad change refuses the whole request: `in_future` if the only fault is a time more
    than 24 hours ahead, and otherwise `invalid_request` or the JSON codes of uploads.
12. An account keeps the clear times of at most 50 programmes without days. The clear just made is always kept, even if
    it is older than the rest. Past the limit, the oldest clear time of another programme without days goes instead, and
    of equal times the one with the lowest id. The limits are `MaxProgrammes` and `MaxEmptyClears` in
    `internal/pgstore/progress.go`, and both are exact when requests arrive at once.
13. `GET /v1/results` is left out of version 1. When it is added, it should page by the time the server received a
    result, not `startedAtEpochMs`; otherwise a late upload is missed.
14. `GET /v1/web/results` pages by `startedAtEpochMs` and then `resultId`, as the contract says, starting after the last
    row shown rather than at a row number. So an upload between two pages moves nothing, though a result that started
    later than the page reached is seen only on a fresh read. The index `results_started` has that order.
    - The cursor holds the last row's start and id, which the page already showed, and a MAC. The MAC also covers the
      account, `activity` and `since`, so a cursor changed, or used with others, is a 400 `invalid_cursor`. `limit` may
      change between pages. Cursors have no expiry of their own; they are of no use without a session.
    - The Data API refuses a reply over 1 MiB. The statement adds up an upper estimate of each row's size and stops
      before 900,000 bytes, always returning at least one row. The largest result allowed is about 20 KB, so a page then
      holds about 40 of those. The reply to the browser is smaller than the database's, and far below Lambda's 6 MB.
    - The query is read strictly: an unknown, repeated or badly written parameter is a 400 `invalid_request`.
15. `GET /v1/web/progress` returns the merged days in one reply, without pages: an account has at most 100 programmes.
16. A website read whose `Sec-Fetch-Site` header is there and isn't `same-origin` is a 403 `bad_origin`, like a sign-in
    or sign-out with a wrong `Origin`. The site's own pages always send `same-origin`; old browsers send no such header.

## 5. Data

The tables are in the schema `trainer`. The full definition is the files in
`internal/pgstore/schema/sql/`, applied in order.

| Table | Key | Holds | Removed |
|---|---|---|---|
| `users` | `id`; `google_key` is unique | `created_at`, `last_seen_on` (a date) | On deletion, or after 24 months unused, at most 50 a day |
| `families` | `user_id`, `id` | `generation`, `used`, `revoked`, `created_at`, `expires_at`, `advanced_at` | Once expired, or once 20 are newer |
| `results` | `user_id`, `id` (the `resultId`) | The upload fields, with `exercises` as `jsonb`, and `received_at` | With the user |
| `progress_programmes` | `user_id`, `id` (the programme's) | `cleared_at_epoch_ms`, the newest clear; -1 is never | With the user, or, if without days, by a clear of another programme past the limit in section 4 |
| `progress_days` | `user_id`, `programme_id`, `day` | `done`, `changed_at_epoch_ms`: the day's newest change | With the programme, or by a clear |
| `rate_counters` | `user_id` | `minute`, `count`: one row per user, reused each minute | Once over an hour old |
| `nonces` | `hash` (SHA-256 of the nonce's random part) | `expires_at`, an hour after the nonce itself expires | Once expired |
| `deletion_records` | `user_id` | `deleted_at`, `expires_at` (14 days later) | Once expired |
| `web_sessions` | `hash` (SHA-256 of the session id) | `user_id`, `created_at`, `last_used_at` | At sign-out, once ended, or once 5 are newer |
| `inactive_deletions` | `day` | `count`: how many accounts the sweep deleted that day, and nothing about them | After two days |

`families`, `results`, `progress_programmes`, `rate_counters` and `web_sessions` have a foreign key to `users` with
`ON DELETE CASCADE`, and `progress_days` has one to `progress_programmes`. `deletion_records` has none, because it
outlives the user. `schema_migrations` records which schema files were applied.

- **Ended sessions:** logout or revocation marks the family as revoked, and it is refused from then on. The row stays
  until it would have expired, at most 60 days after its last use, so that a delayed request can't start it again. It
  goes sooner if 20 newer sign-ins push it out; a request to start a family that 20 are newer than is refused.
- **Expiry:** the daily sweep removes expired rows. Until then the code treats them as missing.
- **Races:** every store operation is one SQL statement with its conditions inside it, so there is no gap between a
  check and a write. Creating a family, storing results and counting a request first lock the user's row. They wait for
  a deletion in progress and then find no user, so they can't recreate data.
- **Days done take turns:** the functions have no right to open a transaction, and one statement can't count rows that
  another is still writing. So each change or clear also rewrites the user's row, with the same values, on condition that
  its version (`xmin`) is the one the statement began with. If another write of the account got in first, nothing is
  written and the statement is sent again, up to 10 times, and then the reply is a 503. Uploads don't wait for this.
- **Reading days done:** `GetProgress` returns the merged view in one statement. With every limit full it is about
  210 KB, and a Data API reply may be 1 MiB.
- **Lost replies:** if the database is resuming or a call fails, the outcome is unknown and the API replies 503. It is
  never reported as a success or as a refused token. Repeating the request is safe, though a sign-in may then need a new
  nonce.
- **Upload:** remove repeats within the batch, then insert up to 50 results in one statement that never overwrites. If
  some already exist, normally nothing is written; report those as duplicates and retry the rest. An automatic retry
  of the same call recognises its own rows. The same statement counts the account's rows for the two limits in section 4.
- **Validation:** the contract's limits, plus: field names are case-sensitive, repeated fields are refused, and counts
  have an upper bound. Fractions and numbers above 2^53 are refused. Names are checked at every level: request, result
  and exercise. Go's standard JSON decoder is lenient about names, so this needs explicit tests. The 256 KB limit is
  measured after base64 decoding, and a rejection reason never repeats what the client sent.

## 6. Privacy

- Stored about a person: a random user id, a keyed hash of the Google account id, the date the account was made and the
  day it was last used, a record of each sign-in (random id, state, when it was made, last refreshed and expires), the
  same for the website (a hash, when it was made and last used), a request count for the last active minute, the
  uploaded results, and the days done: per programme each day's newest change and the newest clear time, both by the
  phone's clock. No name, email, IP address or device identifier.
- **Logs** hold the request id, route, status, duration and error code. A 503 may add `cause`: fixed text, or an
  operation name with the service's error code and request id. If the last-seen date can't be written, a warning holds
  the request id and a cause. A failed start logs a fixed reason or the names of missing settings, never values. The
  daily sweep logs one line: how many accounts and rows it found and deleted, how many accounts it could not delete or
  did not get to, how long it took, and a fixed reason or an error code with a request id. With the origin check in
  `log` or `enforce`, a request without CloudFront's header gives one warning, `origin check failed`, with the request
  id and `refused` (true or false), and never the header or the address. Our code logs nothing else.
  Database errors keep only a code and request id, never SQL, values or the database's message. API Gateway access logs
  are off by default. If the owner turns them on, they hold only a fixed list: request id, route, status, response
  size, latency and error code, with no IP address or user agent. Terraform creates every log group, kept for 14 days.
  Tracing is off, and no user id is used in metrics. A test checks that tokens and request bodies never reach the logs,
  including after a crash.
- **Deletion:** `DELETE /v1/me` is one transaction. It deletes the user, and with it their results, days done, families,
  website sessions and counter, and writes a deletion record: the random user id and the dates. It either all happens or
  none of it does. The record is kept for 14 days, for restores and for `account_gone`. Used nonces are not linked to a
  user.
- **Backups:** they are kept for 7 days, so deleted data remains recoverable for up to 7 days. The privacy notice must
  say so.
- **Restoring:** a restored copy only knows about deletions made before the restore point. So:
  1. Stop the functions, and restore the backup to a separate copy, never over the live database.
  2. Before the copy is used, delete from it every account in the live deletion records, including those removed for
     inactivity, and copy those records in. Delete every token family and website session too, so that no ended session
     comes back; everyone signs in again.
  3. Load the cleaned data into a new database, point the functions at it and check it. On the same day, delete the
     restored copy and the old database: later deletions don't reach them, so keeping them would break the 7-day limit
     above.

  The exact steps are in `infra/README.md`. The tool for step 2 is `cmd/redelete`. An account deleted again in the copy
  gets a new 14-day record, so after a restore a record can last almost 28 days from the original deletion.
- **Daily sweep:** deletes accounts last used more than 24 months ago, in the same way and with the same record, and
  removes expired rows. At most 50 accounts are deleted in a UTC day, by all runs together, those unused longest first.
  The database keeps the day's count, in the same statement as each deletion. Accounts that people delete themselves are
  neither limited nor counted. If more are due, the run deletes what the day allows and ends as failed, so that a person
  looks; the log line says how many were due and how many were not tried. The rest go with later daily runs. Lambda does
  not repeat a failed run. Accounts are deleted one at a time. One that can't be does not stop the run: the next one
  takes its place, up to 200 tried in a run, and the run ends as failed. If the time runs out, the rest wait for a later
  run. Each day's run starts one place further on among the first 50. The sweep deletes nothing if its clock and the
  database's differ by more than an hour.
- Programme, session and exercise ids come from the imported plan. The app limits their characters, but a plan's author
  could still put a revealing word in one. The import guide should warn about this.

## 7. Security

- Each function has its own least-privilege role. Both may call the RDS Data API and read the app login's secret. The
  API may also sign with the signing key and compute MACs with the HMAC key. The sweep has no access to keys.
- **Database access** is through the RDS Data API: HTTPS calls allowed by IAM, plus a database login kept in Secrets
  Manager. There are two logins:
  - The owner login changes the schema. Only a person uses it, by running `cmd/dbsetup`; the functions can't read it.
  - The app login, used by the functions, can only read and write rows in our tables, with no more rights on each than
    the code needs. `dbsetup verify` checks that its rights are exactly those.
- Terraform generates the passwords and writes them straight to Secrets Manager, so they are never in its state or
  plans.
- Every value reaches the database as a parameter. No SQL is built from input.
- Requests are limited overall, more tightly on the five sign-in calls (`POST` to `nonce`, `google`, `refresh` and
  `logout` under `/v1/auth/`, and to `/v1/web/session`, each with its own limit), and per user. A request is counted for the user once its
  session is known to be good and its token pair is marked as used, and before anything else is read. So a signed-out
  session's requests get a 401 and are not counted, and a new pair counts as used even when its request is over the
  limit. The number of functions running at once is limited too. Every 429 from our code carries `Retry-After`; API
  Gateway's own may not.
- HTTPS only, TLS 1.2 or later.
- **CloudFront** (`infra/modules/edge`, built and off by default) can stand in front of the API, with an AWS WAF limit
  per address on all requests together, 600 in 5 minutes. A refused call gets CloudFront's own 403. We turn on no
  CloudFront or WAF request logs, and no WAF samples. AWS WAF counts addresses briefly for the limit, and CloudFront
  and WAF keep totals for AWS's own reports. CloudFront adds a secret header, and `internal/originlock` can refuse
  requests without it, before any other work.
- Alarms go to the owner by email. The address is not in git.
- Deploys run from a trusted machine with the owner's own credentials. No cloud keys go in GitHub.

### What never goes in this repo
The repo is public, and everything ever pushed stays readable in its history.
- Keys, tokens, passwords, client secrets, or files that hold them.
- Terraform state, saved plans and real `*.tfvars` or `*.tfbackend` files.
- AWS account ids, ARNs that contain them, bucket names, Cloudflare zone ids, private addresses and alarm emails.
- Known weaknesses, accepted risks, security-review findings, or how the owner's accounts and other projects are set up.
- Real user data, or logs from a real environment.

Run `backend/scripts/check-no-secrets.py` before every commit. It cannot catch everything, so read the diff too.
Fixtures use values that are obviously made up.

## 8. Layout

```
backend/
  DESIGN.md
  go.mod
  cmd/api/  cmd/sweep/                 the two functions
  cmd/dbsetup/                         applies and checks the schema; run by a person
  cmd/redelete/                        cleans a restored copy; run by a person
  cmd/local/                           local server; never ships
  cmd/smoke/                           checks a deployed API from outside
  internal/httpapi/  app/              routes, and the joining of the parts
  internal/auth/  session/  results/   tokens and sign-in, refresh and logout, uploads
  internal/originlock/                 refuses requests that did not come through CloudFront
  internal/deletion/                   the daily sweep, and repeating deletions after a restore
  internal/pgstore/                    the PostgreSQL store, its schema and the Data API driver
  infra/modules/db_secrets/            the two database logins
  infra/modules/service/               the rest of what Terraform creates
  infra/modules/domain/                certificate, custom domain and DNS
  infra/modules/edge/                  CloudFront, AWS WAF and the website's bucket
  infra/envs/dev-secrets/  dev/        separate state for each; prod comes later
  scripts/                             Lambda build, plan checker, cluster check, secrets check
```

Environment-specific values go in gitignored `*.tfvars` and `*.tfbackend` files, with `.example` versions in git. The
`.gitignore` entries land before any Terraform does. Provider lock files are committed.

## 9. Testing

- **Google tokens:** test RSA keys and a fake key server behind the library's HTTP client. Cases: valid, wrong `aud`,
  wrong `iss`, expired, bad signature, unknown key, ES256, missing `sub`, and a bad, expired or reused nonce.
- **Refresh rule:** a table test for each numbered rule, plus two refreshes at once.
- **Storage:** against a real PostgreSQL server on the same machine, signed in as the app login. Cases include repeat
  and overlapping uploads, writes and sign-ins during a deletion, lost replies, every constraint, and the app login's
  rights. The Data API driver is tested with a fake client; only `dbsetup` and the sweep have run
  against Aurora so far.
- **Contract:** a synthetic export, made by an app test from an example plan, is used as a fixture on both sides, so
  the field lists cannot drift apart.
- **Local runs:** `cmd/local` serves plain HTTP with keys made in memory at start-up and a fake Google issuer. It needs
  a PostgreSQL server on the same machine. The app uses `-Pbackend.url`; from the emulator that is
  `http://10.0.2.2:<port>`.
- **After each deploy:** `cmd/smoke` checks health and refused calls. It does not reach the
  database, so one real sign-in, upload and deletion on the owner's phone comes before any release.
- Every suite runs under `memcap` with a timeout.

## 10. Deploying

`terraform plan` is saved and shown to the owner, and only that saved plan is applied, after the owner's yes. Stop if a
plan replaces or destroys a key or a secret; both have `prevent_destroy`. The one exception is a planned password
change, which replaces that secret's version. Afterwards, a second plan must show no changes. To roll back code, deploy
the previous commit's build.

Order for a new environment: apply the secrets; create the database and its two logins; run `dbsetup migrate`, then
`dbsetup verify`, with the owner login; apply the service; run the smoke test. A schema file is never edited once it has
been applied: add a new one.

Order for a release that adds a schema file: run `dbsetup migrate` and `dbsetup verify` first, then deploy the code. So
every schema file must leave the build before it working, for the time in between and for a rollback. To roll back,
deploy the earlier build and leave the schema as it is; the earlier build's `dbsetup` refuses a newer schema, so keep
using the newer one. `migrate` gives up if it waits more than 3 seconds for a lock, and changes nothing; run it again.

A new field in the contract is used by the app only once the code that takes it is deployed. From then on, going back to
a build that doesn't know the field is no longer an option: once the app sends `activity`, don't roll back past the
build that added it. The earlier build also doesn't use the day's count of inactive accounts, so on the day of a
rollback, or of a restore, stop the sweep until the next UTC day (`sweep_reserved_concurrency = 0`).

### Domain and DNS
- The Cloudflare provider (`~> 4.52`) reads the `elasticninja.com` zone through a data source and manages only our own
  records: the certificate validation record and the API's CNAME, and the same two for the website with CloudFront.
- The provider's token comes from the environment and is never in a file or in state. It is checked before every plan.
- The ACM certificate is in `eu-west-1`, one per hostname, validated by DNS. Its validation record stays for good, or
  renewal fails.
- Records are DNS-only, not proxied: Cloudflare answers the name lookup and sees no request. The app talks to API
  Gateway, or to CloudFront once that is in front.
- Order: deploy and test on the default `execute-api` address; add the certificate; add the custom domain and CNAME;
  test over HTTPS; then turn off the default address.
- With CloudFront in front, the default address stays on, because CloudFront uses it; the API then refuses requests that
  did not come through CloudFront. The order is in `infra/README.md`, "Putting CloudFront in front".

Every Cloudflare write needs the owner's yes, like any deploy.

### Environments
Start with `dev` only. Create `prod` from the same module before anyone but the owner uses the app.

## 11. Cost per environment, per month

Rough figures from published US prices; Ireland may differ slightly. Excludes tax and the domain.

| Item | Estimate |
|---|---|
| Two KMS keys | $2.00 |
| API Gateway, about 100,000 requests | $0.10 |
| Alarms | $0 to $1 |
| Database, RDS Data API, Secrets Manager | Not known yet |
| Lambda, logs, KMS requests | Not re-estimated: functions now also wait for the database |

There is no total until the unknown rows have real figures from `dev`. 100,000 requests is roughly 1,000 people
uploading once a day.

## 12. Work, in order

Task state is on the Spec Server; the status at the top says what is built.

1. Skeleton: Go module, health route, strict JSON, error format, log rules, `cmd/local`, ignore rules.
2. Store: PostgreSQL schema, users, conditional writes, `dbsetup`, tests against a local server.
3. Auth: nonce, Google verification, access tokens.
4. Refresh and logout, with the rotation rule.
5. Results upload.
6. Account deletion, the sweep and the restore tool.
7. Terraform: secrets and service modules, and `dev`. Plan only.
8. First `dev` deploy, with its database, and smoke test (needs the owner's yes).
9. Certificate, custom domain and DNS for `dev` (needs the owner's yes).
10. End-to-end test with the app on the owner's phone.

## 13. Owner decisions

Made on 2026-12-26 unless a date is given.

| # | Question | Decision |
|---|---|---|
| 1 | Region | `eu-west-1` |
| 2 | API address | `api.trainer.elasticninja.com`; `api.trainer-dev.elasticninja.com` for `dev` |
| 3 | Inactive accounts | Delete after 24 months, at most 50 a day |
| 4 | Environments | `dev` first, `prod` later |
| 5 | DNS records | Terraform |
| 6 | Google account id | Stored only as a keyed hash |
| 7 | Database | PostgreSQL (Aurora) instead of DynamoDB (2026-12-27) |
| 8 | Previous refresh token | Works for at most 48 hours after the new one was made (2026-12-27) |
| 9 | Kind of result | A new upload field, `activity` (2026-12-27) |
| 10 | More than 50 inactive accounts due | Delete at most 50 in a UTC day, all runs together, those unused longest first, and still raise the alarm (2026-12-27) |

Every AWS resource that Terraform names starts with `elastic-trainer-<env>-` and is tagged with the project and
environment. Stop if a plan touches anything else.

Only the owner can create the Google Cloud project, consent screen and OAuth clients.

## Sources

- [KMS pricing](https://aws.amazon.com/kms/pricing/)
- [HTTP APIs compared with REST APIs](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-vs-rest.html)
  and [throttling](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-throttling.html)
- [RDS Data API](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/data-api.html) and
  [its errors](https://docs.aws.amazon.com/rdsdataservice/latest/APIReference/API_ExecuteStatement.html), including the
  one for a database that is resuming
- [Auto-pause](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-serverless-v2-auto-pause.html)
- [Restoring to a point in time](https://docs.aws.amazon.com/AmazonRDS/latest/AuroraUserGuide/aurora-pitr.html), which
  makes a new copy
- [PostgreSQL row locks](https://www.postgresql.org/docs/16/explicit-locking.html)
- [Terraform write-only arguments](https://developer.hashicorp.com/terraform/language/resources/ephemeral/write-only)
- [Sign in with Google on Android](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation)
- `google.golang.org/api/idtoken` v0.319.0, `validate.go`, read directly
