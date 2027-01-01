# elastic-trainer backend

The Go service that the Android app signs in to and uploads results to. Only `dev` is deployed, without Google sign-in yet.

- Design: [DESIGN.md](DESIGN.md)
- Contract with the app: [`docs/backend-api.md`](../docs/backend-api.md)

## Status

| Route | State |
|---|---|
| `GET /v1/health` | built |
| `POST /v1/auth/nonce`, `POST /v1/auth/google` | built |
| `POST /v1/auth/refresh`, `POST /v1/auth/logout` | built |
| `POST /v1/results` | built |
| `POST /v1/progress/{programmeId}/changes`, `/clear` | built |
| `DELETE /v1/me` | built |
| `POST`, `GET`, `DELETE /v1/web/session` | built; off without `WEB_ORIGIN` |
| `GET /v1/web/results`, `GET /v1/web/progress` | built; off without `WEB_ORIGIN` |

Storage is PostgreSQL (Aurora). A second Lambda, `cmd/sweep`, runs daily and deletes unused accounts and expired rows.
The Terraform is in [infra](infra/README.md).

You need Go 1.27.5 or later. Run the commands below from `backend/` unless noted.

## Run locally

You need a PostgreSQL server (16 or later) on this machine. `cmd/local` refuses any other.

### Set up the database (once)

As a PostgreSQL superuser, for example in `psql`. Choose your own passwords; an owner login changes the
schema and the app login only reads and writes rows.

```sql
CREATE ROLE trainer_owner LOGIN PASSWORD 'choose-one';
CREATE ROLE trainer_app LOGIN PASSWORD 'choose-another';
CREATE DATABASE trainer_local OWNER trainer_owner;
REVOKE ALL ON DATABASE trainer_local FROM PUBLIC;
GRANT CONNECT ON DATABASE trainer_local TO trainer_app;
```

### Run

```
APP=postgres://trainer_app:choose-another@127.0.0.1:5432/trainer_local
OWNER=postgres://trainer_owner:choose-one@127.0.0.1:5432/trainer_local

go run ./cmd/local -database "$APP" -owner "$OWNER"   # the first time, and after a schema change
go run ./cmd/local -database "$APP"
```

| Flag | Meaning |
|---|---|
| `-database` | required: the app login's URL, naming a loopback address |
| `-owner` | the owner login's URL; when given, the schema is applied before serving |
| `-addr` | loopback address to listen on, default `127.0.0.1:8080` |

The server speaks plain HTTP, uses no AWS account and calls nothing outside this machine. Its keys are
made in memory, so a restart signs everyone out, and the same account name becomes a new user (the old
rows stay in the database). A fake Google issuer stands in for signing in on a phone. The Android
emulator reaches the host's loopback at `http://10.0.2.2:8080`. Requests whose `Host` is not a loopback
IP, `localhost` or `10.0.2.2` get a 403.

### Walk-through

In a second terminal, from `backend/`. It needs `curl` and `jq`.

```
B=http://127.0.0.1:8080
JSON='Content-Type: application/json'
STATUS='%{http_code}\n'

curl -s -w '\n' $B/v1/health

# A nonce (valid once, for 10 minutes), a made-up Google ID token (local only), then sign-in.
# The reply has accessToken, accessTokenExpiresIn, refreshToken and userId.
signin() {
  NONCE=$(curl -s -X POST $B/v1/auth/nonce | jq -r .nonce)
  ID_TOKEN=$(curl -s -H "$JSON" -d "{\"nonce\":\"$NONCE\",\"account\":\"alice\"}" $B/local/google-token | jq -r .idToken)
  SESSION=$(curl -s -H "$JSON" -d "{\"idToken\":\"$ID_TOKEN\"}" $B/v1/auth/google)
  ACCESS=$(echo "$SESSION" | jq -r .accessToken)
  REFRESH=$(echo "$SESSION" | jq -r .refreshToken)
}
upload() {
  curl -s -H "$JSON" -H "Authorization: Bearer $ACCESS" \
    --data-binary @../docs/examples/upload-batch.json $B/v1/results
  echo
}

# 1. Sign in and upload the example batch. Upload again a second later: every id is a duplicate.
signin
upload
sleep 1
upload

# 2. Refresh: a new pair. Save the new refresh token before using the new access token.
SESSION=$(curl -s -H "$JSON" -d "{\"refreshToken\":\"$REFRESH\"}" $B/v1/auth/refresh)
REFRESH=$(echo "$SESSION" | jq -r .refreshToken)
ACCESS=$(echo "$SESSION" | jq -r .accessToken)
upload

# 3. Log out: 204. The session is then refused with 401.
curl -s -o /dev/null -w "$STATUS" -H "$JSON" -d "{\"refreshToken\":\"$REFRESH\"}" $B/v1/auth/logout
curl -s -w " $STATUS" -H "$JSON" -d "{\"refreshToken\":\"$REFRESH\"}" $B/v1/auth/refresh

# 4. Sign in again and delete the account: 204. Then every call with it is 401 account_gone.
signin
curl -s -o /dev/null -w "$STATUS" -X DELETE -H "Authorization: Bearer $ACCESS" $B/v1/me
curl -s -w " $STATUS" -X DELETE -H "Authorization: Bearer $ACCESS" $B/v1/me
curl -s -w " $STATUS" -H "$JSON" -d "{\"refreshToken\":\"$REFRESH\"}" $B/v1/auth/refresh
```

## Settings of `cmd/api`

All but `WEB_ORIGIN` are required; it refuses to start and names any that is missing. AWS credentials and region come
from the Lambda environment.

| Variable | Meaning |
|---|---|
| `DB_CLUSTER_ARN` | the PostgreSQL (Aurora) cluster, reached through the RDS Data API |
| `DB_SECRET_ARN` | the Secrets Manager secret holding the app login |
| `DB_NAME` | the database |
| `SIGNING_KEY_ID` | KMS P-256 key that signs access tokens |
| `MAC_KEY_ID` | KMS HMAC key id or ARN for nonces and refresh tokens |
| `ACCOUNT_MAC_KEY_ID` | KMS HMAC key id or ARN that keys users by their Google account; never delete it |
| `GOOGLE_CLIENT_ID` | the Web OAuth client id |
| `TOKEN_ISSUER`, `TOKEN_AUDIENCE` | `iss` and `aud` of our access tokens |
| `WEB_ORIGIN` | the website's origin, such as `https://trainer.elasticninja.com`; empty turns `/v1/web/*` off (404) |

## Set up the database for `cmd/api`

The database and its two logins are made elsewhere. A person then runs `cmd/dbsetup` with the owner
login's secret, through the Data API:

```
go run ./cmd/dbsetup migrate -cluster-arn "$DB_CLUSTER_ARN" -secret-arn "$OWNER_SECRET_ARN" -database "$DB_NAME" -app-login "$APP_LOGIN"
go run ./cmd/dbsetup verify  -cluster-arn "$DB_CLUSTER_ARN" -secret-arn "$OWNER_SECRET_ARN" -database "$DB_NAME" -app-login "$APP_LOGIN"
```

`migrate` applies the schema and gives the app login its rights; `verify` checks them and the logging settings.

## Test and check

```
go test -race ./...   # where memcap is installed, put `memcap -m 3G -t 5m` in front
go vet ./...
gofmt -l .            # should print nothing
```

The database tests are skipped unless `PGSTORE_TEST_ADMIN_URL` is the URL of a superuser on a PostgreSQL
server on this machine. They also need `PGSTORE_TEST_SERVER_LOG`, the path of that server's log file, and
fail without it. A test fails if the server logged an error, or one of the test's secret values, while it
ran, so only one test run at a time may use a server: another run's errors would fail it. Each test makes
its own database and logins there, and removes them. Use a throwaway server.

## Build the Lambda zips

```
scripts/build.sh
```

It needs a clean commit and writes `dist/api.zip` and `dist/sweep.zip`. Put any other build
output in `bin/` or `dist/`: elsewhere it is mostly not ignored, and this repo is public.

## Check a deployed API

```
go run ./cmd/smoke https://API_ADDRESS
```

It sends no real credential. A pass says nothing about the database: sign in with the app to test that.

## Before committing

From the repo root, stage your paths, then run the check. It looks at staged changes only.

```
git add backend/<your files>
python3 backend/scripts/check-no-secrets.py
```

## Layout

- `cmd/api`: Lambda entry point behind an API Gateway HTTP API.
- `cmd/sweep`: the daily clean-up Lambda.
- `cmd/local`: local development server with the fake Google issuer, never deployed.
- `internal/app`: joins the packages below into the one handler both commands serve.
- `internal/httpapi`: routes, the signed-in checks and replies.
- `internal/auth`: nonces, Google sign-in checks and our tokens.
- `internal/results`: decoding, validating and storing uploads, and decoding days done.
- `internal/pgstore`: the PostgreSQL storage, its schema and its two drivers.
- `internal/session`: refresh and logout.
- `internal/deletion`: the daily clean-up, and repeating deletions on a restored copy.
- `cmd/dbsetup`: applies and checks the schema, run by a person.
- `cmd/redelete`: repeats deletions on a restored copy, run by a person. See [infra](infra/README.md).
- `cmd/smoke`: checks a deployed API from outside.
- `scripts`: the Lambda build, the Terraform plan checker, the database cluster check and the secrets check.

## Adding a route

Add it to the route table in `New` in `internal/httpapi/httpapi.go`; wrap it in `signedIn` if it needs
an access token, and in `seen` inside that if the call counts as using the account. A route for the website goes in
`webRoutes` in `internal/httpapi/web.go` instead: a read in `webSignedIn`, and a call that changes something in
`fromSite` too.

- A handler returns a response or an error. It never writes the reply itself.
- Read request bodies with `readJSON`.
- Return `rateLimited(wait)` for a 429 and `unavailable(err)` for a 503.
- In a signed-in handler, let `refuse` decide any refusal that concerns the account.
- Never log request data.
