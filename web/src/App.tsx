import { useCallback, useEffect, useRef, useState } from "preact/hooks";
import { TABS, parseHash } from "./route";
import { Tabs } from "./components/Tabs";
import { names } from "./names";
import { Progress } from "./views/Progress";
import { disableGisAutoSelect } from "./auth/gis";
import { fetchSessionApi, type SessionApi } from "./auth/session";
import { FAILURE_TEXT, SignIn, failureOf } from "./views/SignIn";

const EMPTY: Record<string, string> = {
  history: "Nothing here yet. Your past workouts will show here.",
  stats: "Nothing here yet. Your times and totals will show here.",
};

type Gate =
  | { state: "checking"; focus?: boolean }
  | { state: "signed-out"; notice?: string; checkFailed?: boolean; focus?: boolean }
  | { state: "signed-in"; justSignedIn?: boolean };

const failureText = (e: unknown) => FAILURE_TEXT[failureOf(e).kind];

/** Asks for the session first: "Checking…", then sign-in until signed in, then the shell. */
export function App(props: { api?: SessionApi }) {
  const [api] = useState(() => props.api ?? fetchSessionApi());
  const [gate, setGate] = useState<Gate>({ state: "checking" });
  const alive = useRef(true);
  // `focus` is set when the user pressed "Try again": its button goes, so focus follows to the next view's heading.
  const check = useCallback(
    (focus = false) => {
      setGate({ state: "checking", focus });
      api
        .signedIn()
        .then((yes) => alive.current && setGate(yes ? { state: "signed-in", justSignedIn: focus } : { state: "signed-out", focus }))
        .catch((e) => alive.current && setGate({ state: "signed-out", notice: failureText(e), checkFailed: true }));
    },
    [api],
  );
  useEffect(() => {
    alive.current = true;
    check();
    return () => {
      alive.current = false;
    };
  }, [check]);
  useEffect(() => {
    if (gate.state !== "signed-in") document.title = gate.state === "checking" ? "Elastic Trainer" : "Sign in · Elastic Trainer";
  }, [gate.state]);

  if (gate.state === "signed-in")
    return (
      <Shell api={api} focusHeading={gate.justSignedIn === true} onSignedOut={() => setGate({ state: "signed-out", notice: "Signed out." })} />
    );
  return (
    <div class="shell">
      <header class="top">
        <div class="brand-row">
          <h1 class="brand">Elastic Trainer</h1>
        </div>
      </header>
      <main class="content">
        {gate.state === "checking" ? (
          <section class="card">
            <Checking focus={gate.focus === true} />
          </section>
        ) : (
          <SignIn
            api={api}
            notice={gate.notice}
            recheck={gate.checkFailed ? () => check(true) : undefined}
            focusHeading={gate.focus === true}
            onSignedIn={() => setGate({ state: "signed-in", justSignedIn: true })}
          />
        )}
      </main>
    </div>
  );
}

function Checking({ focus }: { focus: boolean }) {
  const line = useRef<HTMLParagraphElement>(null);
  useEffect(() => {
    if (focus) line.current?.focus();
  }, []);
  return (
    <p role="status" ref={line} tabIndex={-1}>
      Checking…
    </p>
  );
}

function Shell({ api, focusHeading, onSignedOut }: { api: SessionApi; focusHeading: boolean; onSignedOut(): void }) {
  const [out, setOut] = useState<{ busy: boolean; error: string }>({ busy: false, error: "" });
  const main = useRef<HTMLElement>(null);
  const busy = useRef(false);
  // The view's first heading takes focus after signing in, so it doesn't drop to the page.
  useEffect(() => {
    const h = focusHeading ? main.current?.querySelector<HTMLElement>("h2") : null;
    if (!h) return;
    h.tabIndex = -1;
    h.focus();
  }, []);
  // aria-disabled, not disabled, while busy: a disabled button drops focus, so a failed sign-out would lose it.
  const signOut = async () => {
    if (busy.current) return;
    busy.current = true;
    setOut({ busy: true, error: "" });
    try {
      await api.signOut();
      disableGisAutoSelect();
      onSignedOut();
    } catch (e) {
      busy.current = false;
      setOut({ busy: false, error: failureText(e) });
    }
  };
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
        <div class="brand-row">
          <h1 class="brand">Elastic Trainer</h1>
          <button type="button" class="button sign-out" aria-disabled={out.busy ? "true" : undefined} onClick={() => void signOut()}>
            {out.busy ? "Signing out…" : "Sign out"}
          </button>
        </div>
        <Tabs current={tab} />
      </header>
      <main class="content" ref={main}>
        <p class="account-status" role="status">
          {out.error}
        </p>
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
