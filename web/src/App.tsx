import { useEffect, useState } from "preact/hooks";
import { TABS, parseHash } from "./route";
import { Tabs } from "./components/Tabs";
import { names } from "./names";
import { Progress } from "./views/Progress";

const EMPTY: Record<string, string> = {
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
        <Tabs current={tab} />
      </header>
      <main class="content">
        {current.id === "progress" ? (
          // No data yet: the reads are wired in a later task.
          <Progress results={[]} progress={[]} names={names} now={Date.now()} timeZone={Intl.DateTimeFormat().resolvedOptions().timeZone} />
        ) : (
          <section class="card">
            <h2>{current.label}</h2>
            <p>{EMPTY[current.id]}</p>
          </section>
        )}
      </main>
    </div>
  );
}
