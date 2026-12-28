// Minimal Node typings for the e2e server (merges with src/node-shim.d.ts; avoids an @types/node dependency).
declare module "node:http" {
  export interface IncomingMessage {
    method?: string;
    url?: string;
    headers: Record<string, string | string[] | undefined>;
    on(event: "data", cb: (chunk: Uint8Array) => void): this;
    on(event: "end" | "error", cb: (err?: unknown) => void): this;
  }
  export interface ServerResponse {
    statusCode: number;
    setHeader(name: string, value: string | string[]): this;
    end(body?: string | Uint8Array): void;
    on(event: "error", cb: () => void): this;
    destroy(): void;
  }
  export interface Server {
    listen(port: number, host: string, cb?: () => void): this;
  }
  export function createServer(handler: (req: IncomingMessage, res: ServerResponse) => void): Server;
}
declare module "node:fs" {
  export function readFileSync(path: string): Uint8Array;
  export function realpathSync(path: string): string;
  export function statSync(path: string, opts: { throwIfNoEntry: false }): { isFile(): boolean } | undefined;
}
declare module "node:path" {
  export function relative(from: string, to: string): string;
  export function extname(p: string): string;
  export function isAbsolute(p: string): boolean;
}
declare module "node:crypto" {
  export function randomBytes(n: number): { toString(enc: "hex" | "base64url"): string };
}
