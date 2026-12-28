import { useEffect, useState } from "preact/hooks";
import { TABS, parseHash } from "./route";

const EMPTY: Record<string, string> = {
  progress: "Nothing here yet. Your days done will show here.",
  history: "Nothing here yet. Your past workouts will show here.",
  stats: "Nothing here yet. Your times and totals will show here.",
};

export function App() {
  const [tab, setTab] = useState(() => parseHash(window.location.hash));
  useEffect(() => {
    const on = () => setTab(parseHash(window.location.hash));
    window.addEventListener("hashchange", on);
    return () => window.removeEventListener("hashchange", on);
  }, []);
  const current = TABS.find((t) => t.id === tab)!;
  useEffect(() => {
    document.title = `${current.label} · Elastic Trainer`;
  }, [current.label]);

  return (
    <div class="shell">
      <header class="top">
        <h1 class="brand">Elastic Trainer</h1>
        <nav class="tabs" aria-label="Sections">
          {TABS.map((t) => (
            <a href={`#/${t.id}`} class="tab" aria-current={t.id === tab ? "page" : undefined}>
              <span class="pill">{t.label}</span>
            </a>
          ))}
        </nav>
      </header>
      <main class="content">
        <section class="card">
          <h2>{current.label}</h2>
          <p>{EMPTY[current.id]}</p>
        </section>
      </main>
    </div>
  );
}
