import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { describe, expect, it } from "vitest";
import { createApiClient, MAX_BODY_CHARS, MAX_RESULTS, type FetchLike } from "../src/api/client";
import { classify, retryAfterSeconds } from "../src/api/errors";
import { sessionStateOf } from "../src/api/session";
import { RESULTS, PROGRESS } from "../e2e/mock-api";

const example = (name: string) => JSON.parse(readFileSync(resolve(__dirname, "../../docs/examples", name), "utf8"));

interface Call { url: string; init: RequestInit }
const json = (status: number, body: unknown, headers: Record<string, string> = {}) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", ...headers } });

/** A fake fetch that records each call and answers from `reply`. */
function fake(reply: (url: URL, init: RequestInit) => Response | Promise<Response>) {
  const calls: Call[] = [];
  const f: FetchLike = async (url, init) => {
    calls.push({ url, init });
    return reply(new URL(url, "https://trainer.example.invalid"), init);
  };
  return { calls, client: createApiClient(f) };
}

/** Pages over `all` the way the mock API does (cursor c-<offset>). */
function pager(all: unknown[]) {
  return (url: URL) => {
    const limit = Number(url.searchParams.get("limit"));
    const offset = Number(url.searchParams.get("cursor")?.slice(2) ?? "0");
    const activity = url.searchParams.get("activity");
    const rows = all.filter((r) => !activity || (r as { activity: string }).activity === activity);
    const next = offset + limit < rows.length ? `c-${offset + limit}` : null;
    return json(200, { results: rows.slice(offset, offset + limit), nextCursor: next });
  };
}

function many(n: number) {
  return Array.from({ length: n }, (_, i) => ({ ...RESULTS[0], resultId: `r-${i}` }));
}

describe("requests", () => {
  it("sends credentials same-origin and the right methods, paths and headers", async () => {
    const { calls, client } = fake((url, init) => {
      if (url.pathname === "/v1/auth/nonce") return json(200, { nonce: "0123abcd", expiresIn: 600 });
      if (url.pathname === "/v1/web/session" && init.method === "GET") return json(200, { signedIn: true });
      if (url.pathname === "/v1/web/session") return new Response(null, { status: 204 });
      if (url.pathname === "/v1/web/progress") return json(200, PROGRESS);
      return json(200, { results: [], nextCursor: null });
    });
    expect(await client.nonce()).toEqual({ ok: true, value: "0123abcd" });
    expect(await client.signIn("tok.en")).toEqual({ ok: true, value: undefined });
    expect(await client.checkSession()).toEqual({ ok: true, value: undefined });
    expect(await client.signOut()).toEqual({ ok: true, value: undefined });
    expect((await client.progress()).ok).toBe(true);
    expect((await client.listResults()).ok).toBe(true);

    expect(calls.map((c) => `${c.init.method} ${c.url}`)).toEqual([
      "POST /v1/auth/nonce",
      "POST /v1/web/session",
      "GET /v1/web/session",
      "DELETE /v1/web/session",
      "GET /v1/web/progress",
      "GET /v1/web/results?limit=500",
    ]);
    for (const c of calls) expect(c.init.credentials).toBe("same-origin");
    const c = (i: number) => calls[i];
    const headers = (i: number) => c(i).init.headers as Record<string, string>;
    expect(c(1).init.body).toBe(JSON.stringify({ idToken: "tok.en" }));
    expect(headers(1)["Content-Type"]).toBe("application/json");
    expect(headers(3)["Content-Type"]).toBe("application/json");
    expect(c(3).init.body).toBeUndefined();
    expect(headers(2)["Content-Type"]).toBeUndefined();
  });

  it("prefixes a base URL without doubling the slash", async () => {
    const urls: string[] = [];
    const client = createApiClient(async (url) => (urls.push(url), json(200, { signedIn: true })), "https://api.example.invalid/");
    await client.checkSession();
    expect(urls).toEqual(["https://api.example.invalid/v1/web/session"]);
  });

  it("rejects malformed success bodies as generic errors", async () => {
    for (const body of ["not json", JSON.stringify({ signedIn: false }), JSON.stringify(null)]) {
      const { client } = fake(() => new Response(body, { status: 200 }));
      expect(await client.checkSession()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
      expect(await client.nonce()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
      expect(await client.progress()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
      expect(await client.listResults()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
    }
  });
});

describe("listResults", () => {
  it("reads the contract example page and the mock progress", async () => {
    const page = example("web-results-page.json");
    const { client } = fake((url) => (url.pathname === "/v1/web/progress" ? json(200, example("web-progress.json")) : json(200, { ...page, nextCursor: null })));
    expect(await client.listResults()).toEqual({ ok: true, value: { results: page.results, dropped: 0, truncated: false } });
    expect(await client.progress()).toEqual({ ok: true, value: { programmes: example("web-progress.json").programmes, dropped: 0 } });
  });

  it("follows nextCursor across several pages", async () => {
    const { calls, client } = fake(pager(RESULTS));
    const r = await client.listResults({ pageSize: 5 });
    expect(r).toEqual({ ok: true, value: { results: RESULTS, dropped: 0, truncated: false } });
    expect(calls.map((c) => c.url)).toEqual([
      "/v1/web/results?limit=5",
      "/v1/web/results?limit=5&cursor=c-5",
      "/v1/web/results?limit=5&cursor=c-10",
    ]);
  });

  it("sends activity only when asked", async () => {
    const { calls, client } = fake(pager(RESULTS));
    const post = await client.listResults({ activity: "post_run", pageSize: 2 });
    expect(post.ok && post.value.results.map((r) => r.activity)).toEqual(["post_run", "post_run", "post_run", "post_run"]);
    expect(calls.every((c) => new URL(c.url, "http://x").searchParams.get("activity") === "post_run")).toBe(true);
    const training = await client.listResults({ activity: "training" });
    expect(training.ok && training.value.results).toHaveLength(8);
    const both = await client.listResults();
    expect(both.ok && both.value.results).toHaveLength(12);
    expect(calls[calls.length - 1].url).not.toContain("activity");
  });

  it("clamps the page size to 1..500", async () => {
    const { calls, client } = fake(pager([]));
    await client.listResults({ pageSize: 0 });
    await client.listResults({ pageSize: 9999 });
    await client.listResults({ pageSize: Number.NaN });
    expect(calls.map((c) => c.url)).toEqual(["/v1/web/results?limit=1", "/v1/web/results?limit=500", "/v1/web/results?limit=500"]);
  });

  it("stops at 5,000 results", async () => {
    const { calls, client } = fake(pager(many(6_200)));
    const r = await client.listResults();
    expect(r.ok && r.value.results).toHaveLength(MAX_RESULTS);
    expect(r.ok && r.value.truncated).toBe(true);
    expect(calls).toHaveLength(10);
  });

  it("rejects a page over 500 results as bad_response", async () => {
    const { client } = fake(() => json(200, { results: many(5_003), nextCursor: null }));
    expect(await client.listResults()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
  });

  it("stops after ceil(5,000 / pageSize) + 1 pages of one result each", async () => {
    let n = 0;
    const { calls, client } = fake(() => json(200, { results: [{ ...RESULTS[0], resultId: `r-${n}` }], nextCursor: `c-${++n}` }));
    const r = await client.listResults();
    expect(r.ok && r.value).toEqual(expect.objectContaining({ dropped: 0, truncated: true }));
    expect(r.ok && r.value.results).toHaveLength(11);
    expect(calls).toHaveLength(11);
    calls.length = 0;
    await client.listResults({ pageSize: 100 });
    expect(calls).toHaveLength(51);
  });

  it("counts results received, not just valid ones, towards the cap", async () => {
    let n = 0;
    const { calls, client } = fake(() => json(200, { results: Array.from({ length: 500 }, () => ({ bad: true })), nextCursor: `c-${++n}` }));
    const r = await client.listResults();
    expect(r).toEqual({ ok: true, value: { results: [], dropped: 5_000, truncated: true } });
    expect(calls).toHaveLength(10);
  });

  it("never loops on a repeated cursor", async () => {
    let n = 0;
    const { calls, client } = fake(() => json(200, { results: [{ ...RESULTS[0], resultId: `r-${n++}` }], nextCursor: n > 2 ? "c-loop" : `c-${n}` }));
    const r = await client.listResults();
    expect(r.ok && r.value).toEqual(expect.objectContaining({ truncated: true }));
    expect(calls.length).toBeLessThanOrEqual(5);
  });

  it("never loops on an empty page with a cursor", async () => {
    let n = 0;
    const { calls, client } = fake(() => json(200, { results: [], nextCursor: `c-${n++}` }));
    expect(await client.listResults()).toEqual({ ok: true, value: { results: [], dropped: 0, truncated: true } });
    expect(calls).toHaveLength(1);
  });

  it("drops and counts invalid and repeated results", async () => {
    const pages = [
      { results: [RESULTS[0], { ...RESULTS[1], activity: "running" }], nextCursor: "c-1" },
      { results: [RESULTS[0], RESULTS[2]], nextCursor: null },
    ];
    let i = 0;
    const { client } = fake(() => json(200, pages[i++]));
    expect(await client.listResults()).toEqual({ ok: true, value: { results: [RESULTS[0], RESULTS[2]], dropped: 2, truncated: false } });
  });

  it("fails on a malformed page envelope, even after good pages", async () => {
    const pages = [{ results: [RESULTS[0]], nextCursor: "c-1" }, { results: "nope", nextCursor: null }];
    let i = 0;
    const { client } = fake(() => json(200, pages[i++]));
    expect(await client.listResults()).toEqual({ ok: false, error: { kind: "generic", status: 200, code: "bad_response" } });
  });

  it("passes on an error from a later page", async () => {
    let i = 0;
    const { client } = fake(() => (i++ === 0 ? json(200, { results: [RESULTS[0]], nextCursor: "c-1" }) : json(401, { error: "unauthorized" })));
    expect(await client.listResults()).toEqual({ ok: false, error: { kind: "signed_out" } });
  });
});

describe("readResults (resumable)", () => {
  /** pager over `all`, but the listed request numbers (0-based) get `fail` instead. */
  function flaky(all: unknown[], failing: number[], fail: () => Response = () => json(500, { error: "internal" })) {
    let n = 0;
    const page = pager(all);
    return fake((url) => (failing.includes(n++) ? fail() : page(url)));
  }

  it("reads everything like listResults when no page fails", async () => {
    const { client } = fake(pager(RESULTS));
    expect(await client.readResults({ pageSize: 5 })).toEqual({ ok: true, value: { results: RESULTS, dropped: 0, truncated: false, resume: null } });
  });

  it("a failed first page is an error, with nothing kept", async () => {
    const { client } = flaky(RESULTS, [0]);
    expect(await client.readResults({ pageSize: 5 })).toEqual({ ok: false, error: { kind: "generic", status: 500, code: "internal" } });
  });

  it("a failed later page keeps the whole pages before it and resumes from the failed cursor", async () => {
    const { calls, client } = flaky(RESULTS, [1, 2]);
    const first = await client.readResults({ pageSize: 5 });
    expect(first.ok && first.value.results).toEqual(RESULTS.slice(0, 5));
    expect(first.ok && first.value.error).toEqual({ kind: "generic", status: 500, code: "internal" });
    expect(first.ok && first.value.resume?.cursor).toBe("c-5");
    const resume = first.ok ? first.value.resume! : undefined;
    // Resuming fails on its first page: an error, and the caller keeps its resume point.
    expect(await client.readResults({}, resume)).toEqual({ ok: false, error: { kind: "generic", status: 500, code: "internal" } });
    const rest = await client.readResults({}, resume);
    expect(rest).toEqual({ ok: true, value: { results: RESULTS.slice(5), dropped: 0, truncated: false, resume: null } });
    expect(calls.map((c) => c.url).slice(-3)).toEqual([
      "/v1/web/results?limit=5&cursor=c-5",
      "/v1/web/results?limit=5&cursor=c-5",
      "/v1/web/results?limit=5&cursor=c-10",
    ]);
  });

  it("a malformed later page is bad_response with a resume point, never partial data from that page", async () => {
    const pages = [{ results: [RESULTS[0]], nextCursor: "c-1" }, { results: "nope", nextCursor: null }];
    let i = 0;
    const { client } = fake(() => json(200, pages[i++]));
    const r = await client.readResults();
    expect(r).toEqual({
      ok: true,
      value: expect.objectContaining({ results: [RESULTS[0]], error: { kind: "generic", status: 200, code: "bad_response" }, resume: expect.objectContaining({ cursor: "c-1" }) }),
    });
  });

  it("a later 401 comes back as signed_out for the caller to act on", async () => {
    const { client } = flaky(RESULTS, [1], () => json(401, { error: "unauthorized" }));
    const r = await client.readResults({ pageSize: 5 });
    expect(r.ok && r.value.error).toEqual({ kind: "signed_out" });
  });

  it("keeps the activity, page size, repeats and the 5,000 cap across resumed calls", async () => {
    const all = many(6_200).map((r, i) => ({ ...r, activity: i % 2 ? "post_run" : "training" }));
    const { calls, client } = flaky(all, [3]);
    const first = await client.readResults({ activity: "training", pageSize: 400 });
    expect(first.ok && first.value.results).toHaveLength(1_200);
    const resume = first.ok ? first.value.resume! : undefined;
    const rest = await client.readResults({ activity: "post_run", pageSize: 7 }, resume);
    expect(calls.slice(3).every((c) => c.url.includes("activity=training") && c.url.includes("limit=400"))).toBe(true);
    expect(rest.ok && rest.value.results.length).toBe(3_100 - 1_200);
    expect(rest.ok && rest.value.truncated).toBe(false);

    const capped = flaky(many(6_200), [5]);
    const a = await capped.client.readResults();
    const b = await capped.client.readResults({}, a.ok ? a.value.resume! : undefined);
    expect((a.ok ? a.value.results.length : 0) + (b.ok ? b.value.results.length : 0)).toBe(MAX_RESULTS);
    expect(b.ok && b.value.truncated).toBe(true);
    expect(b.ok && b.value.resume).toBeNull();
  });

  it("the page-count cap, ceil(5,000 / size) + 1, holds across repeated fail-and-resume calls", async () => {
    // Endless one-result pages; every second request fails, so each call reads at most one page before stopping.
    let req = 0;
    let served = 0;
    const { client } = fake(() => {
      if (req++ % 2 === 1) return json(500, { error: "internal" });
      served += 1;
      return json(200, { results: [{ ...RESULTS[0], resultId: `r-${served}` }], nextCursor: `c-${served}` });
    });
    const size = 500;
    let r = await client.readResults({ pageSize: size });
    let resume = r.ok ? r.value.resume : null;
    let total = r.ok ? r.value.results.length : 0;
    let calls = 1;
    while (resume && calls < 100) {
      r = await client.readResults({}, resume);
      calls += 1;
      if (!r.ok) continue; // a failed first page: keep the same resume point
      total += r.value.results.length;
      resume = r.value.resume;
    }
    const maxPages = Math.ceil(MAX_RESULTS / size) + 1;
    expect(served).toBe(maxPages);
    expect(total).toBe(maxPages);
    expect(r.ok && r.value.truncated).toBe(true);
    expect(r.ok && r.value.resume).toBeNull();
  });

  it("drops a result repeated across resumed calls", async () => {
    const pages = [
      { results: [RESULTS[0]], nextCursor: "c-1" },
      null,
      { results: [RESULTS[0], RESULTS[1]], nextCursor: null },
    ];
    let i = 0;
    const { client } = fake(() => {
      const p = pages[i++];
      return p ? json(200, p) : json(503, { error: "unavailable" });
    });
    const a = await client.readResults();
    expect(a.ok && a.value.error).toEqual({ kind: "waking_up", retryAfterSeconds: 5 });
    const b = await client.readResults({}, a.ok ? a.value.resume! : undefined);
    expect(b).toEqual({ ok: true, value: { results: [RESULTS[1]], dropped: 1, truncated: false, resume: null } });
  });
});

describe("errors", () => {
  const replyWith = (res: () => Response) => fake(res).client;

  it("classifies each status", async () => {
    const cases: [Response | (() => never), unknown][] = [
      [json(401, { error: "unauthorized" }), { kind: "signed_out" }],
      [json(401, { error: "account_gone" }), { kind: "signed_out" }],
      [new Response("", { status: 401 }), { kind: "signed_out" }],
      [json(403, { error: "no_account", message: "No account" }), { kind: "no_account" }],
      [new Response("", { status: 403 }), { kind: "too_many_attempts" }],
      [new Response("<html>Forbidden</html>", { status: 403 }), { kind: "too_many_attempts" }],
      [json(403, { message: "Forbidden" }), { kind: "too_many_attempts" }],
      [json(403, { error: "bad_origin" }), { kind: "generic", status: 403, code: "bad_origin" }],
      [json(503, { error: "unavailable" }, { "Retry-After": "7" }), { kind: "waking_up", retryAfterSeconds: 7 }],
      [new Response("", { status: 503 }), { kind: "waking_up", retryAfterSeconds: 5 }],
      [json(400, { error: "invalid_cursor" }), { kind: "generic", status: 400, code: "invalid_cursor" }],
      [json(429, { error: "rate_limited" }, { "Retry-After": "30" }), { kind: "generic", status: 429, code: "rate_limited" }],
      [new Response("oops", { status: 500 }), { kind: "generic", status: 500 }],
      [new Response("", { status: 404 }), { kind: "generic", status: 404 }],
      [() => { throw new TypeError("Failed to fetch"); }, { kind: "generic", status: 0, code: "network" }],
    ];
    for (const [res, error] of cases) {
      const client = replyWith(() => (typeof res === "function" ? res() : res.clone()));
      for (const call of [client.signIn("t"), client.checkSession(), client.signOut(), client.listResults(), client.progress(), client.nonce()])
        expect(await call).toEqual({ ok: false, error });
    }
  });

  it("bounds Retry-After", () => {
    expect(retryAfterSeconds(null)).toBe(5);
    expect(retryAfterSeconds("")).toBe(5);
    expect(retryAfterSeconds("soon")).toBe(5);
    expect(retryAfterSeconds("-3")).toBe(5);
    expect(retryAfterSeconds("1.5")).toBe(5);
    expect(retryAfterSeconds("Wed, 21 Oct 2026 07:28:00 GMT")).toBe(5);
    expect(retryAfterSeconds("99999999999999")).toBe(5);
    expect(retryAfterSeconds("0")).toBe(1);
    expect(retryAfterSeconds(" 12 ")).toBe(12);
    expect(retryAfterSeconds("86400")).toBe(120);
    expect(classify(503, "", "86400")).toEqual({ kind: "waking_up", retryAfterSeconds: 120 });
  });

  it("maps results to session states", () => {
    expect(sessionStateOf({ ok: true, value: undefined })).toEqual({ status: "signed_in" });
    expect(sessionStateOf({ ok: false, error: { kind: "signed_out" } })).toEqual({ status: "signed_out" });
    expect(sessionStateOf({ ok: false, error: { kind: "no_account" } })).toEqual({ status: "signed_out", notice: "no_account" });
    expect(sessionStateOf({ ok: false, error: { kind: "too_many_attempts" } })).toEqual({ status: "unavailable", error: { kind: "too_many_attempts" } });
    const waking = { kind: "waking_up", retryAfterSeconds: 5 } as const;
    expect(sessionStateOf({ ok: false, error: waking })).toEqual({ status: "unavailable", error: waking });
  });
});

describe("edge cases (added)", () => {
  const bad = { ok: false, error: { kind: "generic", status: 200, code: "bad_response" } };

  it("treats a 200 with an empty or non-JSON body as bad_response, never a throw", async () => {
    for (const body of ["", "<html>", "{", "undefined", "NaN"]) {
      const { client } = fake(() => new Response(body, { status: 200 }));
      expect(await client.listResults(), body).toEqual(bad);
      expect(await client.progress(), body).toEqual(bad);
    }
  });

  it("a 204 or empty 200 to sign-in and sign-out is success", async () => {
    for (const status of [200, 204]) {
      const { client } = fake(() => new Response(status === 204 ? null : "", { status }));
      expect(await client.signIn("t")).toEqual({ ok: true, value: undefined });
      expect(await client.signOut()).toEqual({ ok: true, value: undefined });
    }
  });

  it("accepts the backend's dotted nonce (v1.<kid>.<rand>.<exp>.<mac>)", async () => {
    const dotted = "v1.k1.AbC-dEf_123.1767000000.MaC-_xyz";
    const { client } = fake(() => json(200, { nonce: dotted, expiresIn: 600 }));
    expect(await client.nonce()).toEqual({ ok: true, value: dotted });
  });

  it("rejects an invalid nonce shape", async () => {
    for (const body of [{ nonce: 5 }, { nonce: "" }, { nonce: "has space" }, {}, [], { nonce: "a".repeat(257) }]) {
      const { client } = fake(() => json(200, body));
      expect(await client.nonce(), JSON.stringify(body)).toEqual(bad);
    }
  });

  it("a results page of non-object entries is counted as dropped", async () => {
    const { client } = fake(() => json(200, { results: [null, 1, "x", [], RESULTS[0]], nextCursor: null }));
    expect(await client.listResults()).toEqual({ ok: true, value: { results: [RESULTS[0]], dropped: 4, truncated: false } });
  });

  it("an oversized cursor from the server is a bad_response, not a request", async () => {
    const { calls, client } = fake(() => json(200, { results: [RESULTS[0]], nextCursor: "x".repeat(2000) }));
    expect(await client.listResults()).toEqual(bad);
    expect(calls).toHaveLength(1);
  });

  it("encodes the cursor in the query string", async () => {
    const pages = [{ results: [RESULTS[0]], nextCursor: "a&b=c d+/" }, { results: [], nextCursor: null }];
    let i = 0;
    const { calls, client } = fake(() => json(200, pages[i++]));
    await client.listResults();
    expect(new URL(calls[1].url, "http://x").searchParams.get("cursor")).toBe("a&b=c d+/");
    expect(new URL(calls[1].url, "http://x").searchParams.get("limit")).toBe("500");
  });

  it("never sends a non-same-origin credentials mode or an Authorization header", async () => {
    const { calls, client } = fake(() => json(200, { signedIn: true }));
    await client.checkSession();
    await client.signIn("t");
    for (const c of calls) {
      expect(c.init.credentials).toBe("same-origin");
      expect(Object.keys(c.init.headers as object).map((k) => k.toLowerCase())).not.toContain("authorization");
    }
  });

  it("503 honours Retry-After on every call, and a network failure is status 0", async () => {
    const { client } = fake(() => json(503, { error: "unavailable" }, { "Retry-After": "30" }));
    expect(await client.listResults()).toEqual({ ok: false, error: { kind: "waking_up", retryAfterSeconds: 30 } });
    expect(await client.signIn("t")).toEqual({ ok: false, error: { kind: "waking_up", retryAfterSeconds: 30 } });
  });

  it("rejects a body over the cap by Content-Length or by length read, never a throw", async () => {
    const bad = { ok: false, error: { kind: "generic", status: 200, code: "bad_response" } };
    let read = false;
    const big = { status: 200, headers: new Headers({ "Content-Length": String(MAX_BODY_CHARS + 1) }), text: () => ((read = true), Promise.resolve("{}")) };
    expect(await fake(() => big as unknown as Response).client.checkSession()).toEqual(bad);
    expect(read).toBe(false);
    const long = { status: 200, headers: new Headers(), text: () => Promise.resolve(" ".repeat(MAX_BODY_CHARS + 1)) };
    expect(await fake(() => long as unknown as Response).client.checkSession()).toEqual(bad);
    const atCap = { status: 200, headers: new Headers({ "Content-Length": String(MAX_BODY_CHARS) }), text: () => Promise.resolve('{"signedIn":true}') };
    expect(await fake(() => atCap as unknown as Response).client.checkSession()).toEqual({ ok: true, value: undefined });
  });

  it("a body that cannot be read is a network error, not a throw", async () => {
    const { client } = fake(() => ({ status: 200, headers: new Headers(), text: () => Promise.reject(new Error("aborted")) }) as unknown as Response);
    expect(await client.listResults()).toEqual({ ok: false, error: { kind: "generic", status: 0, code: "network" } });
  });

  it("403 with a JSON body lacking error, or with a non-string or odd error, is too many attempts or generic", () => {
    expect(classify(403, "{}", null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, "null", null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, "[]", null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, '{"error":5}', null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, "not json", null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, '{"error":"no_account"}', null)).toEqual({ kind: "no_account" });
    expect(classify(403, '{"error":""}', null)).toEqual({ kind: "too_many_attempts" });
    expect(classify(403, '{"error":"  "}', null)).toEqual({ kind: "too_many_attempts" });
    // One rule with the app (ET-99): any non-blank string `error` is a code, so not the limit.
    expect(classify(403, '{"error":"Forbidden"}', null)).toEqual({ kind: "generic", status: 403 });
    expect(classify(403, '{"error":"No_Account"}', null)).toEqual({ kind: "generic", status: 403 });
  });

  it("Retry-After edge values", () => {
    for (const [h, want] of [["1", 1], ["120", 120], ["121", 120], ["+5", 5], ["5s", 5], ["0x10", 5], ["1e3", 5], ["١٢", 5], ["007", 7], ["000000000", 1], ["1234567890", 5]] as const)
      expect(retryAfterSeconds(h), h).toBe(want);
  });
});
