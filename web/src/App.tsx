import { useEffect, useState } from "preact/hooks";
import { TABS, parseHash } from "./route";
import { TrailMap } from "./components/TrailMap";

// Temporary demo for ET-86: invented 4x7 days, 12 done; replaced when real progress is loaded.
const DEMO = { weeks: [0, 1, 2, 3].map((w) => ({ days: [0, 1, 2, 3, 4, 5, 6].map((d) => ({ index: w * 7 + d, restDay: d === 6 })) })) };
const DEMO_DONE = new Set([0, 1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 13]);
const DEMO_TOTAL = DEMO.weeks.reduce((n, w) => n + w.days.length, 0);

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
          {current.id === "progress" ? (
            <>
              <p class="stat big-stat">
                {DEMO_DONE.size} of {DEMO_TOTAL} days done
              </p>
              <TrailMap programme={DEMO} done={DEMO_DONE} />
            </>
          ) : (
            <p>{EMPTY[current.id]}</p>
          )}
        </section>
      </main>
    </div>
  );
}
