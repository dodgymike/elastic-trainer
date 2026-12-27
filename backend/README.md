# elastic-trainer backend

The Go service that the Android app signs in to and uploads results to. It is not deployed.

- Design: [DESIGN.md](DESIGN.md)
- Contract with the app: [`docs/backend-api.md`](../docs/backend-api.md)

## Status

| Route | State |
|---|---|
| `GET /v1/health` | built |
| `POST /v1/auth/nonce`, `POST /v1/auth/google` | built |
| `POST /v1/results` | built |
| `POST /v1/auth/refresh`, `POST /v1/auth/logout`, `DELETE /v1/me` | not yet |

Also not yet: the daily sweep and the Terraform. Until the store can look up deletion records, both
commands use a stand-in (`app.NoDeletionRecords`), so a deleted account whose profile is already gone
gets an ordinary 401 instead of `account_gone`.

You need Go 1.27.5 or later. Run the commands below from `backend/` unless noted.

## Run locally

You need [DynamoDB Local](https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DynamoDBLocal.html)
listening on this machine, by default on port 8000. Keep it on loopback.

```
go run ./cmd/local -dynamodb http://127.0.0.1:8000
```

| Flag | Meaning |
|---|---|
| `-dynamodb` | required: `http://` and a loopback IP address |
| `-addr` | loopback address to listen on, default `127.0.0.1:8080` |
| `-table` | table name, default `elastic-trainer-local`; created if missing |

The server speaks plain HTTP, uses no AWS account and calls nothing outside this machine. Its keys are
made in memory, so a restart signs everyone out, and the same account name becomes a new user. A fake
Google issuer stands in for signing in on a phone. The Android emulator reaches the host's loopback at
`http://10.0.2.2:8080`. Requests whose `Host` is not a loopback IP, `localhost` or `10.0.2.2` get a 403.

### Walk-through

In a second terminal, from `backend/`. It needs `curl` and `jq`.

```
B=http://127.0.0.1:8080
JSON='Content-Type: application/json'

curl -s $B/v1/health

# 1. A nonce, valid once for 10 minutes.
NONCE=$(curl -s -X POST $B/v1/auth/nonce | jq -r .nonce)

# 2. Local only: a made-up Google ID token for any account name.
ID_TOKEN=$(curl -s -H "$JSON" -d "{\"nonce\":\"$NONCE\",\"account\":\"alice\"}" $B/local/google-token | jq -r .idToken)

# 3. Sign in. The reply has accessToken, accessTokenExpiresIn, refreshToken and userId.
SESSION=$(curl -s -H "$JSON" -d "{\"idToken\":\"$ID_TOKEN\"}" $B/v1/auth/google)
ACCESS=$(echo "$SESSION" | jq -r .accessToken)

# 4. Upload the example batch. Run it again and every id comes back as a duplicate.
curl -s -H "$JSON" -H "Authorization: Bearer $ACCESS" \
  --data-binary @../docs/examples/upload-batch.json $B/v1/results
```

## Settings of `cmd/api`

All are required; it refuses to start and names any that is missing. AWS credentials and region come
from the Lambda environment.

| Variable | Meaning |
|---|---|
| `TABLE_NAME` | the DynamoDB table |
| `SIGNING_KEY_ID` | KMS P-256 key that signs access tokens |
| `MAC_KEY_ID` | KMS HMAC key id or ARN for nonces and refresh tokens |
| `ACCOUNT_MAC_KEY_ID` | KMS HMAC key id or ARN that keys users by their Google account; never delete it |
| `GOOGLE_CLIENT_ID` | the Web OAuth client id |
| `TOKEN_ISSUER`, `TOKEN_AUDIENCE` | `iss` and `aud` of our access tokens |

## Test and check

```
go test -race ./...   # where memcap is installed, put `memcap -m 3G -t 5m` in front
go vet ./...
gofmt -l .            # should print nothing
```

Tests that need DynamoDB Local are skipped unless `STORE_TEST_DYNAMODB_ENDPOINT` holds its loopback URL.

## Build the Lambda binary

```
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -tags lambda.norpc -o dist/bootstrap ./cmd/api
```

Build into `bin/` or `dist/`. Other build output is mostly not ignored, and this repo is public.

## Before committing

From the repo root, stage your paths, then run the check. It looks at staged changes only.

```
git add backend/<your files>
python3 backend/scripts/check-no-secrets.py
```

## Layout

- `cmd/api`: Lambda entry point behind an API Gateway HTTP API.
- `cmd/local`: local development server with the fake Google issuer, never deployed.
- `internal/app`: joins the packages below into the one handler both commands serve.
- `internal/httpapi`: routes, the signed-in checks and replies.
- `internal/auth`: nonces, Google sign-in checks and our tokens.
- `internal/results`: decoding, validating and storing uploads.
- `internal/store`: the DynamoDB table.

## Adding a route

Add it to the route table in `New` in `internal/httpapi/httpapi.go`; wrap it in `signedIn` if it needs
an access token.

- A handler returns a response or an error. It never writes the reply itself.
- Read request bodies with `readJSON`.
- Return `rateLimited(wait)` for a 429 and `unavailable(err)` for a 503.
- In a signed-in handler, let `refuse` decide any refusal that concerns the account.
- Never log request data.
