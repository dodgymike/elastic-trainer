// How a failed API call is shown to the site (docs/backend-api.md sections 5b and 6). Never a raw fetch error.

export type ApiError =
  /** 401, any body (including `account_gone`): the cookie session is missing or ended. */
  | { kind: "signed_out" }
  /** 403 `{ error: "no_account" }`: the Google account has no backend account; start in the app. */
  | { kind: "no_account" }
  /** 403 with no JSON error code (a gateway throttle): too many sign-in attempts. */
  | { kind: "too_many_attempts" }
  /** 503: the server is waking up; try again after `retryAfterSeconds`. */
  | { kind: "waking_up"; retryAfterSeconds: number }
  /** Anything else. `status` is 0 for a network failure; `code` is the body's `error`, or a local reason. */
  | { kind: "generic"; status: number; code?: string };

export type ApiResult<T> = { ok: true; value: T } | { ok: false; error: ApiError };

export const RETRY_AFTER_DEFAULT_S = 5;
export const RETRY_AFTER_MAX_S = 120;

/** Retry-After in whole seconds, clamped to 1..120; absent, a date or garbage gives the default 5. */
export function retryAfterSeconds(header: string | null): number {
  const raw = header?.trim() ?? "";
  if (!/^\d{1,9}$/.test(raw)) return RETRY_AFTER_DEFAULT_S;
  return Math.min(Math.max(Number(raw), 1), RETRY_AFTER_MAX_S);
}

/** The body's `error` code when the body is a JSON object with a short string `error`, else undefined. */
export function errorCodeOf(body: string): string | undefined {
  try {
    const parsed: unknown = JSON.parse(body);
    if (parsed === null || typeof parsed !== "object" || Array.isArray(parsed)) return undefined;
    const code = (parsed as { error?: unknown }).error;
    return typeof code === "string" && /^[a-z0-9_]{1,64}$/.test(code) ? code : undefined;
  } catch {
    return undefined;
  }
}

/** Classifies a non-2xx reply from its status, body text and Retry-After header. */
export function classify(status: number, body: string, retryAfter: string | null): ApiError {
  const code = errorCodeOf(body);
  if (status === 401) return { kind: "signed_out" };
  if (status === 403) {
    if (code === "no_account") return { kind: "no_account" };
    if (code === undefined) return { kind: "too_many_attempts" };
    return { kind: "generic", status, code };
  }
  if (status === 503) return { kind: "waking_up", retryAfterSeconds: retryAfterSeconds(retryAfter) };
  return code === undefined ? { kind: "generic", status } : { kind: "generic", status, code };
}
