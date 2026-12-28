import type { VNode } from "preact";

// No DOM library is installed, so expand the vnode tree (function components included) and inspect it.
export type Node = { type: string; props: Record<string, unknown>; kids: Node[]; text: string };

export function expand(v: unknown): Node[] {
  if (v === null || v === undefined || typeof v === "boolean") return [];
  if (typeof v === "string" || typeof v === "number") return [{ type: "#text", props: {}, kids: [], text: String(v) }];
  if (Array.isArray(v)) return v.flatMap(expand);
  const n = v as VNode<Record<string, unknown>>;
  if (typeof n.type === "function") return expand((n.type as (p: unknown) => unknown)(n.props));
  const { children, ...rest } = n.props as Record<string, unknown>;
  return [{ type: n.type as string, props: rest, kids: expand(children), text: "" }];
}
export const walk = (n: Node, out: Node[] = []): Node[] => (out.push(n), n.kids.forEach((k) => walk(k, out)), out);
export const textOf = (n: Node): string => (n.type === "#text" ? n.text : n.kids.map(textOf).join(""));
