// In-memory stand-in for the website's API (docs/backend-api.md section 5b, contract v0.3). Synthetic data only.
import type { IncomingMessage, ServerResponse } from "node:http";
import { randomBytes } from "node:crypto";

export const COOKIE = "__Host-et_web";
// Secure works over http://localhost because Chromium treats localhost as a secure context.
const COOKIE_ATTRS = "HttpOnly; Secure; SameSite=Strict; Path=/";

type Activity = "training" | "post_run";
interface ExerciseResult {
  exerciseId: string;
  setsCompleted: number;
  repsCompleted: number;
  workSeconds: number;
  skipped: boolean;
}
export interface WebResult {
  resultId: string;
  sessionId: string;
  programmeId: string;
  startedAtEpochMs: number;
  finishedAtEpochMs: number;
  activeSeconds: number;
  completed: boolean;
  activity: Activity;
  exercises: ExerciseResult[];
}

const DAY_MS = 86_400_000;
const BASE_MS = 1_767_000_000_000;

/** Twelve invented results, two days apart, newest first, mixing training and after-run. */
export const RESULTS: WebResult[] = Array.from({ length: 12 }, (_, i): WebResult => {
  const postRun = i % 3 === 2;
  const started = BASE_MS + (11 - i) * 2 * DAY_MS;
  const active = postRun ? 300 : 600 + i * 30;
  return {
    resultId: `00000000-0000-4000-8000-${String(100 + i).padStart(12, "0")}`,
    sessionId: postRun ? "short" : `q${(i % 4) + 1}`,
    programmeId: postRun ? "post-run-v1" : "p-demo",
    startedAtEpochMs: started,
    finishedAtEpochMs: started + (active + 60) * 1000,
    activeSeconds: active,
    completed: i % 5 !== 4,
    activity: postRun ? "post_run" : "training",
    exercises: postRun
      ? [
          { exerciseId: "pr-demo-a", setsCompleted: 2, repsCompleted: 0, workSeconds: 60, skipped: false },
          { exerciseId: "pr-demo-b", setsCompleted: 0, repsCompleted: 0, workSeconds: 0, skipped: i % 2 === 0 },
        ]
      : [
          { exerciseId: "e-demo-1", setsCompleted: 3, repsCompleted: 24, workSeconds: 180, skipped: false },
          { exerciseId: "e-demo-2", setsCompleted: 2, repsCompleted: 0, workSeconds: 120, skipped: false },
        ],
  };
});

export const PROGRESS = {
  programmes: [
    { programmeId: "p-demo", daysDone: [0, 1, 2, 4, 5], updatedAtEpochMs: BASE_MS + 22 * DAY_MS },
    { programmeId: "quick-test", daysDone: [], updatedAtEpochMs: BASE_MS },
  ],
};

/** 600 invented results a day apart (newest first, training and after-run), so a 500 page leaves a second page to read. */
export const MANY_RESULTS: WebResult[] = Array.from({ length: 600 }, (_, i): WebResult => {
  const r = RESULTS[i % 12];
  const started = BASE_MS + 22 * DAY_MS - i * DAY_MS;
  return {
    ...r,
    resultId: `00000000-0000-4000-8000-${String(1000 + i).padStart(12, "0")}`,
    startedAtEpochMs: started,
    finishedAtEpochMs: started + (r.finishedAtEpochMs - r.startedAtEpochMs),
  };
});

/**
 * Each fake account is a test scenario, chosen by the sign-in credential `fake-<account>.<nonce>`:
 * known (the twelve results), empty, read-error (500 on reads), waking (503 on reads), load-more-fails (600 results;
 * the first two requests for a later page get 500), slow (known, reads answered after 1.5 s), session-ends (reads
 * get 401 and the session ends). `no-account` has no backend account (403).
 */
export const SCENARIOS = ["known", "empty", "read-error", "waking", "load-more-fails", "slow", "session-ends"] as const;
type Scenario = (typeof SCENARIOS)[number];
const TOKEN = new RegExp(`^fake-(${[...SCENARIOS, "no-account"].join("|")})\\.([0-9a-f]{32})$`);
export const SLOW_MS = 1500;
const NONCE_TTL_S = 600;

export interface MockApi {
  handle(req: IncomingMessage, res: ServerResponse, body: string): void;
}

/** `origin` is the only Origin accepted on cookie writes (the local stand-in for https://trainer.elasticninja.com). */
export function createMockApi(origin: string, now: () => number = Date.now): MockApi {
  const nonces = new Map<string, number>(); // nonce -> expiry ms
  const sessions = new Map<string, Scenario>(); // session id -> its account's scenario
  const laterPageFailures = new Map<string, number>(); // load-more-fails: later-page requests failed per session

  function send(res: ServerResponse, status: number, json?: unknown, headers: Record<string, string> = {}) {
    res.statusCode = status;
    for (const [k, v] of Object.entries(headers)) res.setHeader(k, v);
    if (json === undefined) return res.end();
    res.setHeader("Content-Type", "application/json; charset=utf-8");
    res.end(JSON.stringify(json));
  }
  const error = (res: ServerResponse, status: number, code: string, message: string, headers = {}) =>
    send(res, status, { error: code, message }, headers);

  function sessionOf(req: IncomingMessage): string | undefined {
    const raw = req.headers.cookie;
    const header = Array.isArray(raw) ? raw.join("; ") : raw ?? "";
    for (const part of header.split(/;\s*/)) {
      const eq = part.indexOf("=");
      if (part.slice(0, eq) === COOKIE && sessions.has(part.slice(eq + 1))) return part.slice(eq + 1);
    }
    return undefined;
  }

  /** CSRF rules for cookie writes: exact Origin and a JSON content type. */
  function writeCheck(req: IncomingMessage, res: ServerResponse): boolean {
    if (req.headers.origin !== origin) {
      error(res, 403, "bad_origin", "Origin not allowed");
      return false;
    }
    const type = String(req.headers["content-type"] ?? "").split(";")[0].trim().toLowerCase();
    if (type !== "application/json") {
      error(res, 400, "invalid_content_type", "Content-Type must be application/json");
      return false;
    }
    return true;
  }

  function nonce(res: ServerResponse) {
    const value = randomBytes(16).toString("hex");
    nonces.set(value, now() + NONCE_TTL_S * 1000);
    send(res, 200, { nonce: value, expiresIn: NONCE_TTL_S });
  }

  function signIn(req: IncomingMessage, res: ServerResponse, body: string) {
    if (!writeCheck(req, res)) return;
    let idToken: unknown;
    try {
      const parsed = JSON.parse(body);
      const keys = parsed && typeof parsed === "object" && !Array.isArray(parsed) ? Object.keys(parsed) : null;
      if (!keys || keys.length !== 1 || keys[0] !== "idToken") return error(res, 400, "invalid_request", "Body must be { idToken }");
      idToken = parsed.idToken;
    } catch {
      return error(res, 400, "malformed_json", "Body is not JSON");
    }
    const m = typeof idToken === "string" ? TOKEN.exec(idToken) : null;
    const expiry = m ? nonces.get(m[2]) : undefined;
    if (m) nonces.delete(m[2]); // single use, even when the sign-in then fails
    if (!m || expiry === undefined || expiry < now()) return error(res, 401, "invalid_token", "ID token not accepted");
    if (m[1] === "no-account") return error(res, 403, "no_account", "No account for this Google account");
    const id = randomBytes(24).toString("base64url");
    sessions.set(id, m[1] as Scenario);
    send(res, 204, undefined, { "Set-Cookie": `${COOKIE}=${id}; ${COOKIE_ATTRS}` });
  }

  function results(res: ServerResponse, query: URLSearchParams, rows: WebResult[]) {
    const activity = query.get("activity");
    if (activity !== null && activity !== "training" && activity !== "post_run")
      return error(res, 400, "invalid_request", "activity must be training or post_run");
    const since = query.get("since");
    if (since !== null && !/^\d+$/.test(since)) return error(res, 400, "invalid_request", "since must be epoch ms");
    const limitRaw = query.get("limit") ?? "100";
    const limit = /^\d+$/.test(limitRaw) ? Number(limitRaw) : NaN;
    if (!(limit >= 1 && limit <= 500)) return error(res, 400, "invalid_request", "limit must be 1..500");
    const cursor = query.get("cursor");
    let offset = 0;
    if (cursor !== null) {
      const m = /^c-(\d+)$/.exec(cursor);
      if (!m) return error(res, 400, "invalid_cursor", "Unknown cursor");
      offset = Number(m[1]);
    }
    const all = rows.filter(
      (r) => (activity === null || r.activity === activity) && (since === null || r.startedAtEpochMs >= Number(since)),
    );
    const page = all.slice(offset, offset + limit);
    const next = offset + limit < all.length ? `c-${offset + limit}` : null;
    send(res, 200, { results: page, nextCursor: next });
  }

  /** GET /v1/web/results or /v1/web/progress for a signed-in session, as its scenario answers. */
  function read(res: ServerResponse, url: URL, id: string, scenario: Scenario) {
    if (scenario === "read-error") return error(res, 500, "internal", "Something went wrong");
    if (scenario === "waking") return error(res, 503, "unavailable", "Waking up", { "Retry-After": "1" });
    if (scenario === "session-ends") {
      sessions.delete(id);
      return error(res, 401, "unauthorized", "Not signed in");
    }
    const empty = scenario === "empty";
    if (url.pathname === "/v1/web/progress") return send(res, 200, empty ? { programmes: [] } : PROGRESS);
    if (scenario === "load-more-fails" && url.searchParams.has("cursor")) {
      const n = laterPageFailures.get(id) ?? 0;
      if (n < 2) {
        laterPageFailures.set(id, n + 1);
        return error(res, 500, "internal", "Something went wrong");
      }
    }
    return results(res, url.searchParams, empty ? [] : scenario === "load-more-fails" ? MANY_RESULTS : RESULTS);
  }

  const routes: Record<string, string[]> = {
    "/v1/auth/nonce": ["POST"],
    "/v1/web/session": ["GET", "POST", "DELETE"],
    "/v1/web/results": ["GET"],
    "/v1/web/progress": ["GET"],
  };

  return {
    handle(req, res, body) {
      const url = new URL(req.url ?? "/", origin);
      const method = req.method ?? "GET";
      if (url.pathname.startsWith("/v1/web/")) res.setHeader("Cache-Control", "no-store");
      const allowed = routes[url.pathname];
      if (!allowed) return error(res, 404, "not_found", "Not found");
      if (!allowed.includes(method))
        return error(res, 405, "method_not_allowed", "Method not allowed", { Allow: allowed.join(", ") });

      if (url.pathname === "/v1/auth/nonce") return nonce(res);
      if (url.pathname === "/v1/web/session") {
        if (method === "POST") return signIn(req, res, body);
        if (method === "DELETE") {
          if (!writeCheck(req, res)) return;
          const id = sessionOf(req);
          if (id) sessions.delete(id);
          return send(res, 204, undefined, { "Set-Cookie": `${COOKIE}=; Max-Age=0; ${COOKIE_ATTRS}` });
        }
      }
      const id = sessionOf(req);
      if (!id) return error(res, 401, "unauthorized", "Not signed in");
      if (url.pathname === "/v1/web/session") return send(res, 200, { signedIn: true });
      const scenario = sessions.get(id)!;
      const reply = () => read(res, url, id, scenario);
      if (scenario === "slow") setTimeout(reply, SLOW_MS);
      else reply();
    },
  };
}
