import { h } from "preact";
import type { ComponentChildren } from "preact";

/** A surface card with its heading, as the app's cards. Level 2 for a page's main card, 3 inside a page. */
export function Card({ title, level = 2, class: cls, children }: { title: string; level?: 2 | 3; class?: string; children?: ComponentChildren }) {
  return (
    <section class={cls ? `card ${cls}` : "card"}>
      {h(level === 2 ? "h2" : "h3", null, title)}
      {children}
    </section>
  );
}
