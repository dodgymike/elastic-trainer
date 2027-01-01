import { TABS } from "../route";
import type { TabId } from "../route";

/** The shell's section nav: a pill per tab, the current one marked for screen readers and styled as the app's nav bar. */
export function Tabs({ current }: { current: TabId }) {
  return (
    <nav class="tabs" aria-label="Sections">
      {TABS.map((t) => (
        <a href={`#/${t.id}`} class="tab" aria-current={t.id === current ? "page" : undefined}>
          <span class="pill">{t.label}</span>
        </a>
      ))}
    </nav>
  );
}
