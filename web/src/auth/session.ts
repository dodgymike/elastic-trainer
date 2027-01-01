// The website's cookie session (docs/backend-api.md 5b). SessionApi is the seam; ET-83's client replaces the fetch one.

import { isNetworkLimit } from "../api/errors";

/** Why a call did not sign in. `waking` is a 503; `retryAfterSeconds` comes from Retry-After when it is given. */
export type SessionFailure =
  | { kind: "no_account" }
  /** 403 with no JSON error code, on any call: the CDN's per-address limit (docs/backend-api.md section 2, ET-99). */
  | { kind: "limited" }
  | { kind: "too_many"; retryAfterSeconds?: number }
  | { kind: "waking"; retryAfterSeconds?: number }
  | { kind: "offline" }
  | { kind: "failed" };

export type SignInOutcome = { kind: "signed-in" } | SessionFailure;

/** Thrown by nonce(), signedIn() and signOut() when the server can't be used. */
export class SessionError extends Error {
  constructor(readonly failure: SessionFailure) {
    super(failure.kind);
  }
}

/** A single-use nonce and how many seconds it stays valid (the contract says 10 minutes). */
export interface Nonce {
  nonce: string;
  expiresIn: number;
}

// The backend's nonce is v1.<key id>.<random>.<expiry>.<MAC> in base64url segments, at most 256 characters.
const NONCE_SHAPE = /^[A-Za-z0-9._-]{16,256}$/;
const DEFAULT_NONCE_TTL_S = 600;

export interface SessionApi {
  /** A fresh single-use nonce for one Google sign-in attempt. */
  nonce(): Promise<Nonce>;
  /** Swaps a Google ID token for the session cookie. The token is sent once and not kept. */
  signIn(idToken: string): Promise<SignInOutcome>;
  signedIn(): Promise<boolean>;
  /** Ends the session. A 401 means it had already ended, so that counts as signed out too. */
  signOut(): Promise<void>;
}

/** Maps a non-success status. 403 no_account means "start in the app"; a 403 with no code is the network limit. */
export function failureFor(status: number, error: string | undefined, retryAfter: string | null): SessionFailure {
  if (status === 403 && error === "no_account") return { kind: "no_account" };
  if (isNetworkLimit(status, { error })) return { kind: "limited" };
  if (status === 429 || status === 503) {
    const kind = status === 429 ? "too_many" : "waking";
    const s = retryAfter !== null && /^\d+$/.test(retryAfter.trim()) ? Number(retryAfter.trim()) : undefined;
    return s === undefined ? { kind } : { kind, retryAfterSeconds: s };
  }
  return { kind: "failed" };
}

async function errorCode(res: Response): Promise<string | undefined> {
  try {
    const body = await res.json();
    return body && typeof body.error === "string" ? body.error : undefined;
  } catch {
    return undefined; // API Gateway errors may have no body
  }
}

export function fetchSessionApi(base: string = __TRAINER_CONFIG__.apiBase, f: typeof fetch = fetch.bind(globalThis)): SessionApi {
  const call = async (method: string, path: string, body?: string): Promise<Response> => {
    const headers: Record<string, string> = body !== undefined || method === "DELETE" ? { "Content-Type": "application/json" } : {};
    try {
      return await f(`${base}${path}`, { method, headers, body, credentials: "same-origin", cache: "no-store" });
    } catch {
      throw new SessionError({ kind: "offline" });
    }
  };
  const fail = async (res: Response) => new SessionError(failureFor(res.status, await errorCode(res), res.headers.get("Retry-After")));

  return {
    async nonce() {
      const res = await call("POST", "/v1/auth/nonce");
      if (!res.ok) throw await fail(res);
      const body = await res.json().catch(() => null);
      if (!body || typeof body.nonce !== "string" || !NONCE_SHAPE.test(body.nonce)) throw new SessionError({ kind: "failed" });
      const ok = typeof body.expiresIn === "number" && Number.isFinite(body.expiresIn) && body.expiresIn > 0;
      // Capped at the contract's 10 minutes so a huge value can't overflow setTimeout into a tight renew loop.
      const ttl = ok ? Math.min(DEFAULT_NONCE_TTL_S, body.expiresIn) : DEFAULT_NONCE_TTL_S;
      return { nonce: body.nonce, expiresIn: ttl };
    },
    async signIn(idToken) {
      let res: Response;
      try {
        res = await call("POST", "/v1/web/session", JSON.stringify({ idToken }));
      } catch (e) {
        return e instanceof SessionError ? e.failure : { kind: "failed" };
      }
      if (res.status === 204) return { kind: "signed-in" };
      return (await fail(res)).failure;
    },
    async signedIn() {
      const res = await call("GET", "/v1/web/session");
      if (res.status === 401) return false;
      if (!res.ok) throw await fail(res);
      const body = await res.json().catch(() => null);
      return body?.signedIn === true;
    },
    async signOut() {
      const res = await call("DELETE", "/v1/web/session");
      if (res.status !== 204 && res.status !== 401) throw await fail(res);
    },
  };
}
