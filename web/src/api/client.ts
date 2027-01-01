// The website's API client (docs/backend-api.md section 5b). Fetch is injected; every call is same-origin with the
// cookie, and every outcome is an ApiResult (never a thrown error).
import { classify, type ApiError, type ApiResult } from "./errors";
import { parseProgress, parseResultsPage, type ProgressReply } from "./parse";
import type { Activity, UploadedResult } from "./types";

/** The account limit and the site's read cap (section 5b, Stats). */
export const MAX_RESULTS = 5_000;
export const MAX_PAGE_SIZE = 500;
/** Largest reply body the site will read (Content-Length, then the text read); bigger is bad_response. */
export const MAX_BODY_CHARS = 8 * 1024 * 1024;

export type FetchLike = (url: string, init: RequestInit) => Promise<Response>;

export interface ResultsRead {
  results: UploadedResult[];
  /** Results that failed the section 4 checks or repeated a resultId. */
  dropped: number;
  /** True when reading stopped early: the 5,000 cap, a repeated cursor or an empty page with a cursor. */
  truncated: boolean;
}

export interface ListOptions {
  /** Omitted: both kinds (no query parameter). */
  activity?: Activity;
  /** 1..500, default 500. */
  pageSize?: number;
}

/** Where a read that stopped at a failed page picks up again; the caps count across the calls. */
export interface ResultsResume {
  readonly cursor: string;
  readonly activity?: Activity;
  readonly size: number;
  readonly ids: ReadonlySet<string>;
  readonly cursors: ReadonlySet<string>;
  readonly received: number;
  readonly pages: number;
}

export interface ResumableRead extends ResultsRead {
  /** Set when a page after the first of this call failed; the whole pages before it are kept. */
  error?: ApiError;
  /** Non-null with `error`: pass it back to read on from the page that failed. */
  resume: ResultsResume | null;
}

export interface ApiClient {
  nonce(): Promise<ApiResult<string>>;
  signIn(idToken: string): Promise<ApiResult<void>>;
  checkSession(): Promise<ApiResult<void>>;
  signOut(): Promise<ApiResult<void>>;
  listResults(options?: ListOptions): Promise<ApiResult<ResultsRead>>;
  /** As listResults, but a later page's failure keeps the pages read so far and gives a resume point. */
  readResults(options?: ListOptions, resume?: ResultsResume): Promise<ApiResult<ResumableRead>>;
  progress(): Promise<ApiResult<ProgressReply>>;
}

const JSON_TYPE = { "Content-Type": "application/json" };
const fail = (error: ApiError): { ok: false; error: ApiError } => ({ ok: false, error });
const badResponse = (status: number) => fail({ kind: "generic", status, code: "bad_response" });

export function createApiClient(fetchImpl: FetchLike, baseUrl = ""): ApiClient {
  const base = baseUrl.replace(/\/+$/, "");

  /** One request: 2xx gives the body text, anything else (or a network failure) a classified error. */
  async function call(method: string, path: string, headers?: Record<string, string>, body?: string): Promise<ApiResult<{ status: number; text: string }>> {
    try {
      const init: RequestInit = { method, credentials: "same-origin", headers: { Accept: "application/json", ...headers } };
      if (body !== undefined) init.body = body;
      const res = await fetchImpl(base + path, init);
      const length = Number(res.headers.get("Content-Length") ?? "0");
      if (length > MAX_BODY_CHARS) return badResponse(res.status);
      const text = res.status === 204 ? "" : await res.text();
      if (text.length > MAX_BODY_CHARS) return badResponse(res.status);
      if (res.status >= 200 && res.status < 300) return { ok: true, value: { status: res.status, text } };
      return fail(classify(res.status, text, res.headers.get("Retry-After")));
    } catch {
      return fail({ kind: "generic", status: 0, code: "network" });
    }
  }

  async function getJson(method: string, path: string): Promise<ApiResult<{ status: number; json: unknown }>> {
    const r = await call(method, path);
    if (!r.ok) return r;
    try {
      return { ok: true, value: { status: r.value.status, json: JSON.parse(r.value.text) } };
    } catch {
      return badResponse(r.value.status);
    }
  }

  const done = (r: ApiResult<unknown>): ApiResult<void> => (r.ok ? { ok: true, value: undefined } : r);

  /** Reads pages from the start or from `resume`; `results` holds only this call's new results. */
  async function readResults(options: ListOptions = {}, resume?: ResultsResume): Promise<ApiResult<ResumableRead>> {
    const want = options.pageSize ?? MAX_PAGE_SIZE;
    const size = resume?.size ?? (Number.isFinite(want) ? Math.min(Math.max(Math.trunc(want), 1), MAX_PAGE_SIZE) : MAX_PAGE_SIZE);
    const activity = resume ? resume.activity : options.activity;
    const results: UploadedResult[] = [];
    const ids = new Set(resume?.ids);
    const cursors = new Set(resume?.cursors);
    let dropped = 0;
    let received = resume?.received ?? 0;
    let capped = false;
    let cursor: string | null = resume?.cursor ?? null;
    let pages = resume?.pages ?? 0;
    const maxPages = Math.ceil(MAX_RESULTS / size) + 1;
    const value = (truncated: boolean, error?: ApiError): ResumableRead => {
      const stop: ResultsResume | null =
        error && cursor !== null ? { cursor, ...(activity ? { activity } : {}), size, ids, cursors, received, pages } : null;
      return error ? { results, dropped, truncated, error, resume: stop } : { results, dropped, truncated, resume: null };
    };
    // Stops at the cap (counting every result received), after maxPages pages, on a repeated cursor or an empty page with a cursor.
    for (let first = true; ; first = false) {
      const q = new URLSearchParams({ limit: String(size) });
      if (activity) q.set("activity", activity);
      if (cursor !== null) q.set("cursor", cursor);
      const r = await getJson("GET", `/v1/web/results?${q}`);
      const page = r.ok ? parseResultsPage(r.value.json) : null;
      if (!page) {
        const error: ApiError = r.ok ? { kind: "generic", status: r.value.status, code: "bad_response" } : r.error;
        return first ? fail(error) : { ok: true, value: value(false, error) };
      }
      received += page.received;
      pages += 1;
      dropped += page.dropped;
      for (const res of page.results) {
        if (ids.has(res.resultId)) dropped += 1;
        else if (ids.size >= MAX_RESULTS) capped = true;
        else {
          ids.add(res.resultId);
          results.push(res);
        }
      }
      const next = page.nextCursor;
      if (next === null) return { ok: true, value: value(capped) };
      if (capped || received >= MAX_RESULTS || pages >= maxPages || page.received === 0 || cursors.has(next))
        return { ok: true, value: value(true) };
      cursors.add(next);
      cursor = next;
    }
  }

  return {
    async nonce() {
      const r = await getJson("POST", "/v1/auth/nonce");
      if (!r.ok) return r;
      const n = (r.value.json as { nonce?: unknown } | null)?.nonce;
      return typeof n === "string" && /^[A-Za-z0-9_.-]{1,256}$/.test(n) ? { ok: true, value: n } : badResponse(r.value.status);
    },
    async signIn(idToken) {
      return done(await call("POST", "/v1/web/session", JSON_TYPE, JSON.stringify({ idToken })));
    },
    async checkSession() {
      const r = await getJson("GET", "/v1/web/session");
      if (!r.ok) return r;
      return (r.value.json as { signedIn?: unknown } | null)?.signedIn === true ? { ok: true, value: undefined } : badResponse(r.value.status);
    },
    async signOut() {
      // The CSRF rule needs a JSON content type on every cookie write, even with no body.
      return done(await call("DELETE", "/v1/web/session", JSON_TYPE));
    },
    async listResults(options = {}) {
      const r = await readResults(options);
      if (!r.ok) return r;
      if (r.value.error) return fail(r.value.error);
      return { ok: true, value: { results: r.value.results, dropped: r.value.dropped, truncated: r.value.truncated } };
    },
    readResults,
    async progress() {
      const r = await getJson("GET", "/v1/web/progress");
      if (!r.ok) return r;
      const parsed = parseProgress(r.value.json);
      return parsed ? { ok: true, value: parsed } : badResponse(r.value.status);
    },
  };
}
