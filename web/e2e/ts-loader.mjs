// Node module hook: strips types from .ts files with the project's own TypeScript (no extra dependency).
import { readFile } from "node:fs/promises";
import ts from "typescript";

// Only strips types; it does not resolve extensionless imports, hence the .ts suffixes and allowImportingTsExtensions.
export async function load(url, context, nextLoad) {
  if (!url.startsWith("file:") || !url.endsWith(".ts")) return nextLoad(url, context);
  const source = await readFile(new URL(url), "utf8");
  const out = ts.transpileModule(source, {
    fileName: url,
    compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2020, sourceMap: false },
  });
  return { format: "module", source: out.outputText, shortCircuit: true };
}
