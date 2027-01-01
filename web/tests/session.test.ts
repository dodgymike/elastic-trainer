import { describe, expect, it } from "vitest";
import { fetchSessionApi, SessionError } from "../src/auth/session";

type Call = { url: string; init: RequestInit };
function stub(res: Response | Error) {
  const calls: Call[] = [];
  const f = (async (url: string, init: RequestInit) => {
    calls.push({ url, init });
    if (res instanceof Error) throw res;
    return res.clone();
  }) as unknown as typeof fetch;
  return { api: fetchSessionApi("https://api.test", f), calls };
}
const json = (status: number, body: unknown, headers: Record<string, string> = {}) =>
  new Response(JSON.stringify(body), { status, headers: { "Content-Type": "application/json", ...headers } });
const bare = (status: number, headers: Record<string, string> = {}) => new Response(null, { status, headers });

describe("signIn status mapping", () => {
  const cases: [string, Response | Error, unknown][] = [
    ["204 signs in", bare(204), { kind: "signed-in" }],
    ["403 no_account", json(403, { error: "no_account" }), { kind: "no_account" }],
    ["403 other is generic", json(403, { error: "bad_origin" }), { kind: "failed" }],
    ["403 with no body is the network limit", bare(403), { kind: "limited" }],
    ["403 HTML is the network limit", new Response("<html>Forbidden</html>", { status: 403 }), { kind: "limited" }],
    ["403 {message} is the network limit", json(403, { message: "Forbidden" }), { kind: "limited" }],
    ["403 {error:null} is the network limit", json(403, { error: null }), { kind: "limited" }],
    ["403 {error:\"\"} is the network limit", json(403, { error: "" }), { kind: "limited" }],
    ["403 {error:5} is the network limit", json(403, { error: 5 }), { kind: "limited" }],
    ["403 {error:\"Forbidden\"} is a code, not the limit", json(403, { error: "Forbidden" }), { kind: "failed" }],
    ["429", json(429, { error: "rate" }), { kind: "too_many" }],
    ["429 with Retry-After", json(429, { error: "rate" }, { "Retry-After": "12" }), { kind: "too_many", retryAfterSeconds: 12 }],
    ["503 without Retry-After", bare(503), { kind: "waking" }],
    ["503 with Retry-After", bare(503, { "Retry-After": "7" }), { kind: "waking", retryAfterSeconds: 7 }],
    ["503 with date Retry-After", bare(503, { "Retry-After": "Wed, 21 Oct 2026 07:28:00 GMT" }), { kind: "waking" }],
    ["401 invalid_token", json(401, { error: "invalid_token" }), { kind: "failed" }],
    ["400", json(400, { error: "invalid_request" }), { kind: "failed" }],
    ["500 with no body", bare(500), { kind: "failed" }],
    ["fetch throws", new TypeError("network"), { kind: "offline" }],
  ];
  for (const [name, res, want] of cases)
    it(name, async () => {
      expect(await stub(res).api.signIn("tok")).toEqual(want);
    });

  it("sends exactly { idToken } as JSON, once, with the cookie settings", async () => {
    const { api, calls } = stub(bare(204));
    await api.signIn("tok.en");
    expect(calls).toHaveLength(1);
    expect(calls[0].url).toBe("https://api.test/v1/web/session");
    expect(calls[0].init.method).toBe("POST");
    expect(calls[0].init.body).toBe(JSON.stringify({ idToken: "tok.en" }));
    expect(calls[0].init.headers).toEqual({ "Content-Type": "application/json" });
    expect(calls[0].init.credentials).toBe("same-origin");
  });
});

describe("signedIn", () => {
  it("200 with signedIn true", async () => expect(await stub(json(200, { signedIn: true })).api.signedIn()).toBe(true));
  it("401 is false", async () => expect(await stub(json(401, { error: "unauthorized" })).api.signedIn()).toBe(false));
  it("200 without signedIn true is false", async () => expect(await stub(json(200, {})).api.signedIn()).toBe(false));
  it("500 throws failed", async () => {
    await expect(stub(bare(500)).api.signedIn()).rejects.toMatchObject({ failure: { kind: "failed" } });
  });
  it("a bare 403 on the session check throws limited, never false (signed out)", async () => {
    for (const res of [bare(403), new Response("<html>Forbidden</html>", { status: 403 }), json(403, {}), json(403, { message: "x" }), json(403, { error: "" })])
      await expect(stub(res).api.signedIn()).rejects.toMatchObject({ failure: { kind: "limited" } });
  });
  it("a 403 with a JSON code on the session check is a plain failure", async () => {
    await expect(stub(json(403, { error: "bad_origin" })).api.signedIn()).rejects.toMatchObject({ failure: { kind: "failed" } });
  });
  it("fetch throwing is offline", async () => {
    const e = await stub(new TypeError("x")).api.signedIn().catch((x) => x);
    expect(e).toBeInstanceOf(SessionError);
    expect(e.failure).toEqual({ kind: "offline" });
  });
});

describe("nonce and signOut", () => {
  const MOCK = "0123456789abcdef0123456789abcdef"; // e2e mock: 32 hex
  const REAL = "v1.Ab_9-xYz01234567." + "A".repeat(43) + ".1798761600." + "b".repeat(43); // backend: base64url segments
  it("nonce returns the value and expiresIn", async () => {
    expect(await stub(json(200, { nonce: MOCK, expiresIn: 600 })).api.nonce()).toEqual({ nonce: MOCK, expiresIn: 600 });
    expect(await stub(json(200, { nonce: REAL, expiresIn: 300 })).api.nonce()).toEqual({ nonce: REAL, expiresIn: 300 });
  });
  it("nonce expiresIn above 600 s is capped at 600 s", async () => {
    expect((await stub(json(200, { nonce: MOCK, expiresIn: 1e12 })).api.nonce()).expiresIn).toBe(600);
    expect((await stub(json(200, { nonce: MOCK, expiresIn: 601 })).api.nonce()).expiresIn).toBe(600);
  });
  it("nonce without a usable expiresIn defaults to 600 s", async () => {
    expect((await stub(json(200, { nonce: MOCK })).api.nonce()).expiresIn).toBe(600);
    expect((await stub(json(200, { nonce: MOCK, expiresIn: "9" })).api.nonce()).expiresIn).toBe(600);
    expect((await stub(json(200, { nonce: MOCK, expiresIn: -1 })).api.nonce()).expiresIn).toBe(600);
  });
  for (const [name, body] of [
    ["missing", {}],
    ["empty", { nonce: "" }],
    ["too short", { nonce: "abc" }],
    ["too long", { nonce: "a".repeat(257) }],
    ["bad characters", { nonce: "abcdefghijklmnop<script>" }],
    ["not a string", { nonce: 1234567890123456 }],
  ] as const)
    it(`nonce ${name} fails`, async () => {
      await expect(stub(json(200, body)).api.nonce()).rejects.toMatchObject({ failure: { kind: "failed" } });
    });
  it("signOut 401 counts as signed out", async () => {
    await expect(stub(json(401, { error: "unauthorized" })).api.signOut()).resolves.toBeUndefined();
  });
  it("a bare 403 on signOut throws limited; with a JSON code it is a plain failure", async () => {
    for (const res of [bare(403), new Response("<html>Forbidden</html>", { status: 403 }), json(403, {})])
      await expect(stub(res).api.signOut()).rejects.toMatchObject({ failure: { kind: "limited" } });
    await expect(stub(json(403, { error: "bad_origin" })).api.signOut()).rejects.toMatchObject({ failure: { kind: "failed" } });
  });
  it("a bare 403 on the nonce throws limited", async () => {
    await expect(stub(bare(403)).api.nonce()).rejects.toMatchObject({ failure: { kind: "limited" } });
  });
  it("signOut 204 resolves; 503 throws waking", async () => {
    await expect(stub(bare(204)).api.signOut()).resolves.toBeUndefined();
    await expect(stub(bare(503, { "Retry-After": "3" })).api.signOut()).rejects.toMatchObject({
      failure: { kind: "waking", retryAfterSeconds: 3 },
    });
  });
});
