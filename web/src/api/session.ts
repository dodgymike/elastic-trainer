// The site's sign-in state, derived from session calls. The cookie is HttpOnly, so this is all the browser holds.
import type { ApiError, ApiResult } from "./errors";

export type SessionState =
  /** Only the UI's starting value before the first check; sessionStateOf never returns it. */
  | { status: "checking" }
  | { status: "signed_in" }
  /** `notice` explains a refused sign-in: no backend account yet, or too many attempts. */
  | { status: "signed_out"; notice?: "no_account" | "too_many_attempts" }
  /** The server could not answer (waking up, network, other errors); the session is unknown. */
  | { status: "unavailable"; error: ApiError };

/** The state after GET or POST /v1/web/session (or a read that may reply 401). */
export function sessionStateOf(r: ApiResult<unknown>): SessionState {
  if (r.ok) return { status: "signed_in" };
  switch (r.error.kind) {
    case "signed_out":
      return { status: "signed_out" };
    case "no_account":
    case "too_many_attempts":
      return { status: "signed_out", notice: r.error.kind };
    default:
      return { status: "unavailable", error: r.error };
  }
}
