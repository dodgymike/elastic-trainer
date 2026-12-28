// Minimal Node typings for vite.config.ts and tests (avoids an @types/node dependency).
declare const __dirname: string;
declare namespace NodeJS {
  type ProcessEnv = Record<string, string | undefined>;
}
declare const process: { env: NodeJS.ProcessEnv; platform: string; execPath: string; cwd(): string };
interface Buffer extends Uint8Array { toString(enc?: "utf8"): string }
declare module "node:fs" {
  export function readFileSync(path: string, enc: "utf8"): string;
  export function readFileSync(path: string): Buffer;
  export function writeFileSync(path: string, data: string | Uint8Array, opts?: { mode?: number } | "utf8"): void;
  export function mkdirSync(path: string, opts?: { recursive?: boolean }): string | undefined;
  export function readdirSync(path: string, opts?: { recursive?: boolean }): string[];
  export function existsSync(path: string): boolean;
  export function mkdtempSync(prefix: string): string;
  export function rmSync(path: string, opts?: { recursive?: boolean; force?: boolean }): void;
  export function chmodSync(path: string, mode: number): void;
  export function copyFileSync(src: string, dest: string): void;
}
declare module "node:child_process" {
  export interface SpawnSyncResult {
    status: number | null;
    signal: string | null;
    stdout: string;
    stderr: string;
    error?: Error;
  }
  export function spawnSync(
    cmd: string,
    args?: string[],
    opts?: { env?: NodeJS.ProcessEnv; cwd?: string; encoding: "utf8"; input?: string; timeout?: number; stdio?: unknown },
  ): SpawnSyncResult;
}
declare module "node:path" {
  export function join(...p: string[]): string;
  export function resolve(...p: string[]): string;
  export function dirname(p: string): string;
  export function basename(p: string): string;
}
declare module "node:url" {
  export function fileURLToPath(u: string | URL): string;
}
declare module "node:os" {
  export function tmpdir(): string;
}
