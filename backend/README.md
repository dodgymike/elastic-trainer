# elastic-trainer backend

The Go service that the Android app will upload results to. So far it is a skeleton: the only
route is `GET /v1/health`, and it is not deployed.

- Design: [DESIGN.md](DESIGN.md)
- Contract with the app: `docs/backend-api.md` (not on this branch yet)

You need Go 1.27.5 or later. Run the commands below from `backend/` unless noted.

## Run locally

```
go run ./cmd/local                        # listens on 127.0.0.1:8080
go run ./cmd/local -addr 127.0.0.1:9000   # another port
curl -i http://127.0.0.1:8080/v1/health   # in a second terminal; 200 {"status":"ok"}
```

This server speaks plain HTTP and is for development only. It listens on loopback by default;
keep it that way. The Android emulator reaches the host's loopback at `http://10.0.2.2:8080`.

## Test and check

```
go test -race ./...   # where memcap is installed, put `memcap -m 4G -t 5m` in front
go vet ./...
gofmt -l .            # should print nothing
```

## Build the Lambda binary

```
CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -tags lambda.norpc -o dist/bootstrap ./cmd/api
```

Always build into `bin/` or `dist/`. Other build output is not ignored, and this repo is public.

## Before committing

From the repo root, stage your paths, then run the check. It looks at staged changes only.

```
git add backend/<your files>
python3 backend/scripts/check-no-secrets.py
```

## Layout

- `cmd/api`: Lambda entry point behind an API Gateway HTTP API.
- `cmd/local`: local development server, never deployed.
- `internal/httpapi`: the routes and handler that both entry points share.

## Adding a route

Add it to the route table in `New` in `internal/httpapi/httpapi.go`.

- A handler returns a response or an error. It never writes the reply itself.
- Read request bodies with `readJSON`.
- Return `rateLimited(wait)` for a 429.
- Never log request data.
