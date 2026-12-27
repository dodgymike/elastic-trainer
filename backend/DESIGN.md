# Backend design (AWS)

Status: v0.5. Approved by the owner on 2026-12-26, then revised after a security and a privacy review. This is the
public version: operational and security-review notes are kept outside the repo. Nothing here is built or deployed.
Covers ET-20 (results upload) and ET-21 (sign-in; the offline queue itself is in the app). The app-facing contract is
`docs/backend-api.md` (v0.2); section 4 explains the choices behind it.

## 1. Summary

A small HTTPS API: an API Gateway HTTP API in front of one Go Lambda function, with one DynamoDB table. Terraform
creates everything. AWS KMS holds the signing keys, so there are no secrets to store, deploy or leak from this public
repo. It should cost about $2-4 a month per environment at low traffic.

```
Android app --HTTPS--> API Gateway (HTTP API) --> Lambda "api" (Go) --> DynamoDB (one table)
                                                   |-> KMS (sign and MAC)
                                                   '-> Google public keys (JWKS)
EventBridge, daily -----------------------------> Lambda "sweep" (same code) --> DynamoDB
```

## 2. Decisions

| Area | Choice | Why, and what was rejected |
|---|---|---|
| Language | Go, latest stable | Google publishes an ID-token library for Go. One static binary starts quickly and has few dependencies to patch. Python would also work, but needs more third-party packages for JWTs and strict validation. |
| Compute | Lambda, `provided.al2023`, arm64 | Nothing runs when nobody uses it. Containers or a VM would cost more and need patching. |
| Front door | API Gateway HTTP API | Cheaper and simpler than a REST API. |
| Database | DynamoDB, on-demand, one table | Every lookup is by user, so SQL adds nothing. No server or connections to manage. |
| Sign-in | Google ID token, then our own tokens | As in the contract. Cognito was rejected: it adds a second user store, and we want to hold as little as possible. |
| Keys | KMS: one P-256 signing key, one HMAC key | Private keys never leave KMS or enter Terraform state. |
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
4. Only after all of those pass is the nonce recorded as used, with a conditional write, so an ID token works once.
5. The user is found or created by a keyed hash of `sub` (see MACs), in one transaction so that two sign-ins cannot
   create two users.

Google's token also carries the email, name and picture by default. Only `sub` and the fields needed for checking are
used; the rest is dropped at once, and `sub` itself is never stored. A test with a made-up email, name and `sub` shows
that none of them reaches the database or logs, only the keyed hash of `sub`.

Sign-in and refresh are refused while an account is being deleted, and a new sign-in never attaches to one.

If the reply is lost, the app asks for a new nonce and signs in again.

### Access token
A JWT signed with ES256 by KMS, valid for 15 minutes. Claims: `iss`, `aud`, `sub` (our user id), `fam` (token family),
`gen`, `iat`, `exp`, plus `kid` in the header. It is verified in memory with the public key: only ES256 is accepted,
`kid` must be known, and `iss`, `aud` and `exp` are checked with a small clock allowance. KMS returns DER signatures,
which are converted to the form JWTs use. The keys, `iss` and `aud` differ per environment. Every request also reads
the family record, so logout and account deletion take effect at once.

### Refresh token
Format: `v1.<key id>.<userId>.<familyId>.<generation>.<MAC>`. The MAC comes from the KMS HMAC key. The database stores
only the current generation, never the token or a hash of it, so a leaked table cannot be used to sign in.

**Rotation rule (the exact wording for the contract)**
1. A bad MAC, unknown family or expired family returns 401 and changes nothing.
2. The current generation: move to the next one and return the new pair.
3. The immediately previous generation, while the new pair is unused: return the same new refresh token again, with a
   freshly signed access token.
4. The immediately previous generation after the new pair was used, or anything older: revoke the family, return 401.
5. The new pair counts as used at the first API call with its access token, or when its refresh token is refreshed.

The app MUST save the new refresh token durably before it uses the new access token, and must run one refresh at a
time. A family ends after 60 days without a refresh, or 365 days after sign-in.

This replaces the 60-second window discussed earlier. A phone that loses a reply may have no network for hours, and
would then be signed out. "Until the new pair is used" survives any outage, and closes sooner than 60 seconds in the
normal case.

**How it is applied**
- Moving to the next generation is one conditional update: the family exists, its generation is the expected one and it
  has not expired. If the condition fails, read again and apply the rule afresh.
- Marking a pair as used is conditional on the same generation and on it not being marked already.
- Every update to a user or family requires the item to exist, so nothing is recreated after an account is deleted.
- Logout with a valid MAC revokes the family at any generation and returns 204. A bad token also returns 204 and
  changes nothing. If the server can't confirm the logout, it returns 503 and the app tries again.

### MACs
HMAC-SHA-256 through KMS (`GenerateMac`, `VerifyMac`), with the full 32-byte tag in base64url. The input starts with its
purpose, so a nonce can never pass as a refresh token:
- `et-nonce-v1|<random>|<expiry>`
- `et-refresh-v1|<key id>|<userId>|<familyId>|<generation>`
- `et-google-sub-v1|<sub>`, whose tag is stored in place of the Google account id

No field may contain the separator. Length, number of parts and generation are bounded before KMS is called.

### Key rotation
The key id is in every token. To rotate: add the new key, sign with it, accept both, then retire the old key once its
tokens have expired (15 minutes for access tokens, up to 365 days for refresh tokens). If a signing or
token key is suspected of misuse, retire it at once; everyone signs in again.

The key behind `googleKey` is the exception. It is the same HMAC key today, but has its own setting, because replacing
it would cut every user off from their account. That key is never deleted.

## 4. Choices behind the contract

1. `resultId` is the idempotency key, unique per user. The owner has approved uploading it.
2. The refresh rule is the one in section 3, not a 60-second window.
3. New `POST /v1/auth/nonce`. Google recommends a server-checked nonce to stop replay.
4. Limits are per user and overall; IP addresses are not stored.
5. Whole-request and per-result errors are separate. Malformed JSON, an unknown field, or too many results return 400
   for the whole request, and a body over 256 KB returns 413. A bad value in one result puts only that result in
   `rejected`, so one bad record cannot block the queue.
6. The first upload of a `resultId` wins. A later one with different content is reported as `duplicate`.
7. `GET /v1/results` is left out of version 1. When it is added, it should page by the time the server received a
   result, not `startedAtEpochMs`; otherwise a late upload is missed.

## 5. Data

One table, keys `pk` and `sk`, encrypted at rest, with TTL on `expiresAt`.

| Item | pk | sk | Attributes |
|---|---|---|---|
| Google account | `GOOGLE#<googleKey>` | `USER` | `userId` |
| User | `USER#<userId>` | `PROFILE` | `googleKey`, `createdAt`, `lastSeenAt` (to the day), `status` |
| Token family | `USER#<userId>` | `FAMILY#<familyId>` | `generation`, `used`, `createdAt`, `expiresAt` |
| Result | `USER#<userId>` | `RESULT#<resultId>` | the upload fields, `receivedAt` |
| Used nonce | `NONCE#<hash>` | `USED` | `expiresAt` |
| Deleted account | `DELETED#<userId>` | `TOMBSTONE` | `deletedAt`, `expiresAt` (14 days) |
| Rate counter | `USER#<userId>` | `RATE#<minute>` | `count`, `expiresAt` |

- DynamoDB may delete expired items days late, so the code always checks `expiresAt` itself.
- **Upload:** remove repeats within the batch, then write it in one transaction: a check that the user is active, plus
  up to 50 conditional puts. That is within DynamoDB's limit of 100 actions. If some results already exist, report
  them as duplicates and retry the rest. The user check stops an upload from recreating data during a deletion.
- **Validation:** the contract's limits, plus: field names are case-sensitive, repeated fields are refused, and counts
  have an upper bound. Fractions and numbers above 2^53 are refused. Names are checked at every level: request, result
  and exercise. Go's standard JSON decoder is lenient about names, so this needs explicit tests. The 256 KB limit is
  measured after base64 decoding, and a rejection reason never repeats what the client sent.

## 6. Privacy

- Stored about a person: a random user id, a keyed hash of the Google account id, dates and the uploaded
  results. No name, email, IP
  address or device identifier.
- **Logs** hold the request id, route, status, duration and error code. A 503 may add `cause`: fixed text, or an
  operation name with the service's error code and request id. If the last-seen date can't be written, a warning holds
  the request id and a cause. A failed start logs a fixed reason or the names of missing settings, never values.
  Nothing else is logged. API Gateway logs only a fixed list: request id, route, status, response size, latency and error code, with no IP
  address or user agent. Terraform creates every log group, kept for 14 days. Tracing is off, and no user id is used in
  metrics. A test checks that tokens and request bodies never reach the logs, including after a crash.
- **Deletion:** `DELETE /v1/me` marks the user as deleting, which blocks new writes, then removes results, families
  and counters, then the Google link and the profile. If it is interrupted, the daily sweep finishes it.
  Used nonces are not linked to a user and expire after 10 minutes. A small record of the deleted random user id is kept
  for 14 days, for the reason below.
- **Backups:** point-in-time recovery is set to 7 days, so deleted data remains recoverable for up to 7 days. The
  privacy notice must say so. A restored copy only knows about deletions made before the restore point. So before it
  goes live, the deletion records are read from the current table and every account in them is deleted from the copy,
  including those removed for inactivity. The restore steps and a test cover this. There are no other backups or
  exports of the table.
- **Inactive accounts:** the sweep deletes accounts unused for 24 months. A test with a fake clock checks that it
  removes every kind of item.
- Programme, session and exercise ids come from the imported plan. The app limits their characters, but a plan's author
  could still put a revealing word in one. The import guide should warn about this.

## 7. Security

- Each function has its own least-privilege role. No wildcards. The API may read and write this table, sign with the
  signing key, and make and check MACs with the HMAC key. The sweep has no access to keys.
- Requests are limited overall, more tightly on `/v1/auth/*`, and per user. Every 429 carries `Retry-After`.
- HTTPS only, TLS 1.2 or later.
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
  cmd/api/  cmd/sweep/  cmd/local/     entry points; cmd/local never ships
  internal/auth/  results/  store/  httpapi/
  infra/modules/service/               everything in section 1
  infra/envs/dev/  infra/envs/prod/
```

Environment-specific values go in gitignored `*.tfvars` and
`*.tfbackend` files, with `.example` versions in git. The `.gitignore` entries land before any Terraform does.
Provider lock files are committed.

## 9. Testing

- **Google tokens:** test RSA keys and a fake key server behind the library's HTTP client. Cases: valid, wrong `aud`,
  wrong `iss`, expired, bad signature, unknown key, ES256, missing `sub`, and a bad, expired or reused nonce.
- **Refresh rule:** a table test for each numbered rule, plus two refreshes at once.
- **Storage:** against DynamoDB Local, including repeat uploads, an upload during a deletion, and an interrupted
  deletion.
- **Contract:** a synthetic export, made by an app test from an example plan, is used as a fixture on both sides, so
  the field lists cannot drift apart.
- **Local runs:** `cmd/local` serves plain HTTP with keys made in memory at start-up and a fake Google issuer. The app
  uses `-Pbackend.url`; from the emulator that is `http://10.0.2.2:<port>`.
- **After each deploy:** a smoke test of health, a refused sign-in and a refused upload. One real sign-in, upload and
  deletion on the owner's phone comes before any release.
- Every suite runs under `memcap` with a timeout.

## 10. Deploying

`terraform plan` is saved and shown to the owner, and only that saved plan is applied, after the owner's yes. Stop if a
plan replaces or destroys the table or a key. The table has deletion protection, and both have `prevent_destroy`.
Afterwards, a second plan must show no changes. To roll back code, deploy the previous commit's build.

### Domain and DNS
- The Cloudflare provider (`~> 4.52`) reads the `elasticninja.com` zone through a data source and manages only our own
  records: the certificate validation record and the API's CNAME.
- The provider's token comes from the environment and is never in a file or in state. It is checked before every plan.
- The ACM certificate is in `eu-west-1`, one per hostname, validated by DNS. Its validation record stays for good, or
  renewal fails.
- Records are DNS-only, not proxied, so the app talks to the API directly.
- Order: deploy and test on the default `execute-api` address; add the certificate; add the custom domain and CNAME;
  test over HTTPS; then turn off the default address.

Every Cloudflare write needs the owner's yes, like any deploy.

### Environments
Start with `dev` only. Create `prod` from the same module before anyone but the owner uses the app.

## 11. Cost per environment, per month

Rough figures from published US prices; Ireland may differ slightly. Excludes tax and the domain.

| Item | Estimate |
|---|---|
| Two KMS keys | $2.00 |
| API Gateway, about 100,000 requests | $0.10 |
| Lambda, DynamoDB, logs, KMS requests, backups | under $1 |
| Alarms | $0 to $1 |

100,000 requests is roughly 1,000 people uploading once a day.

## 12. Work, in order

Each line is one task for the Spec Server, to be filed now that this is approved.

1. Skeleton: Go module, health route, strict JSON, error format, log rules, `cmd/local`, ignore rules.
2. Store: table access, users, conditional writes, DynamoDB Local tests.
3. Auth: nonce, Google verification, access tokens.
4. Refresh and logout, with the rotation rule.
5. Results upload.
6. Account deletion and the sweep.
7. Terraform: service module and `dev`. Plan only.
8. First `dev` deploy and smoke test (needs the owner's yes).
9. Certificate, custom domain and DNS for `dev` (needs the owner's yes).
10. End-to-end test with the app on the owner's phone.

## 13. Owner decisions (2026-12-26)

| # | Question | Decision |
|---|---|---|
| 1 | Region | `eu-west-1` |
| 2 | API address | `api.trainer.elasticninja.com`; `api.trainer-dev.elasticninja.com` for `dev` |
| 3 | Inactive accounts | Delete after 24 months |
| 4 | Environments | `dev` first, `prod` later |
| 5 | DNS records | Terraform |
| 6 | Google account id | Stored only as a keyed hash |

Every resource name starts with `elastic-trainer-<env>-` and is tagged with the project and environment. Stop if a plan
touches anything else.

Only the owner can create the Google Cloud project, consent screen and OAuth clients.

## Sources

- [KMS pricing](https://aws.amazon.com/kms/pricing/), [DynamoDB pricing](https://aws.amazon.com/dynamodb/pricing/)
- [HTTP APIs compared with REST APIs](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-vs-rest.html)
  and [throttling](https://docs.aws.amazon.com/apigateway/latest/developerguide/http-api-throttling.html)
- [DynamoDB transactions](https://docs.aws.amazon.com/amazondynamodb/latest/APIReference/API_TransactWriteItems.html)
  and [TTL](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/TTL.html)
- [Sign in with Google on Android](https://developer.android.com/identity/sign-in/credential-manager-siwg-implementation)
- `google.golang.org/api/idtoken` v0.319.0, `validate.go`, read directly
