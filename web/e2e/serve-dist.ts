// e2e server: serves the e2e build with production's security headers and routes /v1/* to the mock API.
// Run: node --import ./e2e/ts-hooks.mjs e2e/serve-dist.ts   (E2E_PORT, E2E_DIST optional)
import { createServer, type IncomingMessage, type ServerResponse } from "node:http";
import { readFileSync, realpathSync, statSync } from "node:fs";
import { dirname, extname, isAbsolute, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { SECURITY_HEADERS } from "./csp.ts";
import { createMockApi } from "./mock-api.ts";

const here = dirname(fileURLToPath(import.meta.url));
const env = (globalThis as unknown as { process: { env: Record<string, string | undefined> } }).process.env;
const PORT = Number(env.E2E_PORT ?? "4792");
const ROOT = realpathSync(resolve(here, "..", env.E2E_DIST ?? "dist-e2e"));
const FAKE_GIS = resolve(here, "fake-gis", "client.js");
const ORIGIN = `http://localhost:${PORT}`;
const MAX_BODY = 256 * 1024;

const TYPES: Record<string, string> = {
  ".html": "text/html; charset=utf-8",
  ".js": "text/javascript; charset=utf-8",
  ".css": "text/css; charset=utf-8",
  ".json": "application/json; charset=utf-8",
  ".svg": "image/svg+xml",
  ".png": "image/png",
  ".ico": "image/x-icon",
  ".webmanifest": "application/manifest+json",
};

const api = createMockApi(ORIGIN);

/** A file inside ROOT for this URL path, or null (missing, a folder, or anything resolving outside ROOT). */
function fileFor(pathname: string): string | null {
  let decoded: string;
  try {
    decoded = decodeURIComponent(pathname);
  } catch {
    return null;
  }
  if (decoded.includes("\0")) return null;
  const candidate = resolve(ROOT, "." + (decoded === "/" ? "/index.html" : decoded));
  if (!statSync(candidate, { throwIfNoEntry: false })?.isFile()) return null;
  const real = realpathSync(candidate); // follow symlinks before the containment check
  const rel = relative(ROOT, real);
  if (rel === "" || rel.startsWith("..") || isAbsolute(rel)) return null;
  return real;
}

function sendFile(res: ServerResponse, file: string, head: boolean) {
  const isHtml = extname(file) === ".html";
  res.statusCode = 200;
  res.setHeader("Content-Type", TYPES[extname(file)] ?? "application/octet-stream");
  res.setHeader("Cache-Control", isHtml ? "no-cache" : "public, max-age=31536000, immutable");
  res.end(head ? undefined : readFileSync(file));
}

function notFound(res: ServerResponse) {
  res.statusCode = 404;
  res.setHeader("Content-Type", "text/plain; charset=utf-8");
  res.end("Not found");
}

function handle(req: IncomingMessage, res: ServerResponse, body: string) {
  for (const [k, v] of Object.entries(SECURITY_HEADERS)) res.setHeader(k, v);
  const url = new URL(req.url ?? "/", ORIGIN);
  if (url.pathname.startsWith("/v1/")) return api.handle(req, res, body);
  const method = req.method ?? "GET";
  if (method !== "GET" && method !== "HEAD") {
    res.statusCode = 405;
    res.setHeader("Allow", "GET, HEAD");
    return res.end();
  }
  // Same origin as the page, so script-src 'self' allows it; the real GIS URL stays in the CSP untouched.
  if (url.pathname === "/__e2e__/gsi/client") return sendFile(res, FAKE_GIS, method === "HEAD");
  const file = fileFor(url.pathname);
  return file ? sendFile(res, file, method === "HEAD") : notFound(res);
}

createServer((req, res) => {
  const chunks: Uint8Array[] = [];
  let size = 0;
  req.on("error", () => res.destroy());
  res.on("error", () => {});
  req.on("data", (c) => {
    size += c.length;
    if (size <= MAX_BODY) chunks.push(c);
  });
  req.on("end", () => {
    if (size > MAX_BODY) {
      res.statusCode = 413;
      return res.end();
    }
    const body = new TextDecoder().decode(concat(chunks));
    try {
      handle(req, res, body);
    } catch (e) {
      res.statusCode = 500;
      console.error(e);
      res.end();
    }
  });
}).listen(PORT, "localhost", () => console.log(`e2e server on ${ORIGIN} serving ${ROOT}`));

function concat(parts: Uint8Array[]): Uint8Array {
  const out = new Uint8Array(parts.reduce((n, p) => n + p.length, 0));
  let at = 0;
  for (const p of parts) {
    out.set(p, at);
    at += p.length;
  }
  return out;
}
