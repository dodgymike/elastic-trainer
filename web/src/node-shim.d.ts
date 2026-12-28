// Minimal Node typings for vite.config.ts and tests (avoids an @types/node dependency).
declare const __dirname: string;
declare const process: { env: Record<string, string | undefined> };
declare module "node:fs" {
  export function readFileSync(path: string, enc: "utf8"): string;
  export function readdirSync(path: string, opts?: { recursive?: boolean }): string[];
  export function existsSync(path: string): boolean;
  export function mkdtempSync(prefix: string): string;
  export function rmSync(path: string, opts?: { recursive?: boolean; force?: boolean }): void;
}
declare module "node:path" {
  export function join(...p: string[]): string;
  export function resolve(...p: string[]): string;
  export function dirname(p: string): string;
}
declare module "node:url" {
  export function fileURLToPath(u: string | URL): string;
}
declare module "node:os" {
  export function tmpdir(): string;
}
