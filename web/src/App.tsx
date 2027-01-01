import { useCallback, useEffect, useRef, useState } from "preact/hooks";
import { TABS, parseHash } from "./route";
import { Tabs } from "./components/Tabs";
import { names } from "./names";
import { Progress } from "./views/Progress";
import { History } from "./views/History";
import { Stats } from "./views/Stats";
import { ExerciseDetail, exerciseTitle } from "./views/ExerciseDetail";
import { parseExerciseRoute } from "./views/exerciseRoute";
import { disableGisAutoSelect } from "./auth/gis";
import { fetchSessionApi, type SessionApi } from "./auth/session";
import { createApiClient, type ApiClient, type ResultsResume } from "./api/client";
import type { ApiError } from "./api/errors";
import type { ProgrammeProgress, UploadedResult } from "./api/types";
import { MAX_RESULTS } from "./api/client";
import { FAILURE_TEXT, SignIn, failureOf } from "./views/SignIn";
import type { SessionFailure } from "./auth/session";

/** The gate's notice when a read finds the sign-in has ended (401). */
export const SESSION_ENDED = "You've been signed out. Sign in again to see your results.";

/** Plain text for a failed read; `more` is a later page (Load more), otherwise the first read. */
export function readErrorText(error: ApiError, more = false): string {
  const offline = error.kind === "generic" && error.status === 0;
  // A bare 403 is the CDN's per-address limit (ET-99), not a sign-out.
  if (error.kind === "too_many_attempts") return more ? `Older sessions couldn't be loaded. ${FAILURE_TEXT.limited}` : FAILURE_TEXT.limited;
  if (!more) return error.kind === "waking_up" ? FAILURE_TEXT.waking : offline ? FAILURE_TEXT.offline : "Couldn't load your results.";
  if (error.kind === "waking_up") return "Older sessions couldn't be loaded. The server is waking up. Press Load more in a moment.";
  if (offline) return "Older sessions couldn't be loaded. Check your connection, then press Load more.";
  return "Older sessions couldn't be loaded. Press Load more to try again.";
}

/** Load more's merge: the new page's results appended, any resultId already shown dropped. */
export function mergeResults(shown: readonly UploadedResult[], more: readonly UploadedResult[]): { results: UploadedResult[]; added: number } {
  const ids = new Set(shown.map((r) => r.resultId));
  const fresh: UploadedResult[] = [];
  for (const r of more) {
    if (ids.has(r.resultId)) continue;
    ids.add(r.resultId);
    fresh.push(r);
  }
  return { results: [...shown, ...fresh], added: fresh.length };
}

/** History's line after a Load more that worked: what it added, or that nothing is left. */
export function loadedText(added: number, done: boolean): string {
  if (done) return "That's all your sessions.";
  if (added === 0) return "No new sessions on that page. Press Load more for older ones.";
  return `Loaded ${added} older ${added === 1 ? "session" : "sessions"}.`;
}

export const SIGNING_OUT = "Signing you out…";
/** The one line shown when Sign out fails, by why it failed; the results stay hidden. */
export function signOutFailedText(kind: SessionFailure["kind"]): string {
  // "until you do" would follow "try again" for the limit, so that line names the sign-out instead.
  if (kind === "limited") return `Couldn't sign out. ${FAILURE_TEXT.limited} Your results stay hidden until you're signed out.`;
  const why =
    kind === "offline"
      ? "Couldn't sign out. Check your connection, then press Sign out again."
      : kind === "waking"
        ? "Couldn't sign out. The server is waking up. Press Sign out again in a moment."
        : "Couldn't sign out. Press Sign out to try again.";
  return `${why} Your results stay hidden until you do.`;
}
export const PARTIAL_NOTE = "Some older sessions couldn't be loaded, so these totals may be too low.";
export const EXERCISE_PARTIAL_NOTE = "Some older sessions couldn't be loaded, so this history may be missing some.";
export const CAPPED_NOTE = `Only your latest ${new Intl.NumberFormat("en").format(MAX_RESULTS)} sessions are counted here.`;

/**
 * The note under Progress, Stats and exercise headings, strongest first: a failed later page (with the History
 * link), the cap or a stopped read, then rows the server sent that were invalid or repeated. Null when none applies.
 */
export function partialNoteOf(o: { exercise: boolean; resume: boolean; truncated: boolean; count: number; dropped: number }): { text: string; link: boolean } | null {
  const partial = o.exercise ? EXERCISE_PARTIAL_NOTE : PARTIAL_NOTE;
  if (o.resume) return { text: partial, link: true };
  if (o.truncated) return { text: o.count >= MAX_RESULTS ? CAPPED_NOTE : partial, link: false };
  if (o.dropped > 0) return { text: partial, link: false };
  return null;
}

type Gate =
  | { state: "checking"; focus?: boolean }
  | { state: "signed-out"; notice?: string; checkFailed?: boolean; focus?: boolean }
  | { state: "signed-in"; justSignedIn?: boolean };

const failureText = (e: unknown) => FAILURE_TEXT[failureOf(e).kind];

/** Asks for the session first: "Checking…", then sign-in until signed in, then the shell. */
export function App(props: { api?: SessionApi; reads?: ApiClient }) {
  const [api] = useState(() => props.api ?? fetchSessionApi());
  const [reads] = useState(() => props.reads ?? createApiClient(fetch.bind(globalThis), __TRAINER_CONFIG__.apiBase));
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
      <Shell
        api={api}
        reads={reads}
        focusHeading={gate.justSignedIn === true}
        onSignedOut={(notice) => setGate({ state: "signed-out", notice })}
      />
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

type Data =
  | { phase: "loading" }
  | { phase: "error"; error: ApiError }
  /** Dropped at Sign out, whatever the server replies. */
  | { phase: "cleared" }
  | {
      phase: "ready";
      results: UploadedResult[];
      progress: ProgrammeProgress[];
      truncated: boolean;
      /** Results the server sent that were invalid or repeated, across every page read. */
      dropped: number;
      /** Where Load more picks up after a failed later page; null when everything (up to the cap) was read. */
      resume: ResultsResume | null;
      moreError?: ApiError;
      loadingMore?: boolean;
      /** What the last Load more that worked added ("Loaded 12 older sessions."). */
      moreStatus?: string;
    };

function Shell({ api, reads, focusHeading, onSignedOut }: { api: SessionApi; reads: ApiClient; focusHeading: boolean; onSignedOut(notice: string): void }) {
  const [out, setOut] = useState<{ busy: boolean; error: string }>({ busy: false, error: "" });
  const [data, setData] = useState<Data>({ phase: "loading" });
  const main = useRef<HTMLElement>(null);
  const busy = useRef(false);
  // Bumped at Sign out and unmount, so a read that answers later can't bring data back.
  const generation = useRef(0);
  // The hash whose view's heading takes focus (after signing in or moving between routes); kept while loading so the
  // loaded view's heading gets it too. Keyed to the hash so a stale effect from the previous route can't consume it.
  const [hash, setHash] = useState(() => window.location.hash);
  // `moved` is set once the heading has had focus; after that, focus the user moved elsewhere cancels the request.
  const wantFocus = useRef<{ hash: string; moved: boolean } | null>(focusHeading ? { hash, moved: false } : null);
  // Set when Load more's button goes while focused: focus moves to its status line instead.
  const wantStatusFocus = useRef<string | null>(null);
  useEffect(() => {
    if (wantStatusFocus.current !== null) {
      const line = wantStatusFocus.current === hash ? main.current?.querySelector<HTMLElement>(".load-more-status") : null;
      wantStatusFocus.current = null;
      line?.focus();
    }
    const want = wantFocus.current;
    if (!want || want.hash !== hash) return;
    const active = document.activeElement;
    if (want.moved && active && active !== document.body && !(active.tagName === "H2" && main.current?.contains(active))) {
      wantFocus.current = null;
      return;
    }
    const h = main.current?.querySelector<HTMLElement>("h2");
    if (!h) return;
    h.tabIndex = -1;
    h.focus();
    want.moved = true;
    if (data.phase !== "loading") wantFocus.current = null;
  });
  const sessionEnded = () => {
    generation.current++;
    disableGisAutoSelect();
    onSignedOut(SESSION_ENDED);
  };

  const load = useCallback(() => {
    const mine = ++generation.current;
    setData({ phase: "loading" });
    Promise.all([reads.readResults(), reads.progress()])
      .then(([r, p]) => {
        if (mine !== generation.current) return;
        if ((!r.ok && r.error.kind === "signed_out") || (!p.ok && p.error.kind === "signed_out") || (r.ok && r.value.error?.kind === "signed_out"))
          return sessionEnded();
        if (!r.ok) return setData({ phase: "error", error: r.error });
        if (!p.ok) return setData({ phase: "error", error: p.error });
        const v = r.value;
        setData({ phase: "ready", results: v.results, progress: p.value.programmes, truncated: v.truncated, dropped: v.dropped, resume: v.resume, moreError: v.error });
      })
      .catch(() => {
        if (mine === generation.current) setData({ phase: "error", error: { kind: "generic", status: 500 } });
      });
  }, [reads]);
  useEffect(() => {
    load();
    return () => {
      generation.current++;
    };
  }, [load]);

  const loadMore = () => {
    if (data.phase !== "ready" || !data.resume || data.loadingMore) return;
    const mine = generation.current;
    const from = data.resume;
    setData({ ...data, loadingMore: true, moreError: undefined, moreStatus: undefined });
    const failed = (error: ApiError) => setData((d) => (d.phase === "ready" ? { ...d, loadingMore: false, moreError: error } : d));
    reads
      .readResults({}, from)
      .then((r) => {
        if (mine !== generation.current) return;
        const error = r.ok ? r.value.error : r.error;
        if (error?.kind === "signed_out") return sessionEnded();
        if (!r.ok) return failed(r.error);
        // The button goes once everything is read; its focus then moves to the status line in its place.
        const v = r.value;
        if (v.resume === null && document.activeElement?.classList.contains("load-more")) wantStatusFocus.current = window.location.hash;
        setData((d) => {
          if (d.phase !== "ready") return d;
          const merged = mergeResults(d.results, v.results);
          const moreStatus = loadedText(merged.added, v.resume === null && !v.truncated);
          return { ...d, results: merged.results, truncated: v.truncated, dropped: d.dropped + v.dropped, resume: v.resume, moreError: v.error, loadingMore: false, moreStatus };
        });
      })
      .catch(() => {
        if (mine === generation.current) failed({ kind: "generic", status: 500 });
      });
  };

  // aria-disabled, not disabled, while busy: a disabled button drops focus, so a failed sign-out would lose it.
  // The data goes at once, whatever the server replies.
  const signOut = async () => {
    if (busy.current) return;
    busy.current = true;
    generation.current++;
    wantFocus.current = null;
    wantStatusFocus.current = null;
    setData({ phase: "cleared" });
    setOut({ busy: true, error: "" });
    try {
      await api.signOut();
      disableGisAutoSelect();
      onSignedOut("Signed out.");
    } catch (e) {
      busy.current = false;
      setOut({ busy: false, error: signOutFailedText(failureOf(e).kind) });
    }
  };
  useEffect(() => {
    const on = () => {
      wantFocus.current = { hash: window.location.hash, moved: false };
      setHash(window.location.hash);
    };
    window.addEventListener("hashchange", on);
    return () => window.removeEventListener("hashchange", on);
  }, []);
  const exerciseId = parseExerciseRoute(hash);
  const tab = exerciseId !== null ? "stats" : parseHash(hash);
  const current = TABS.find((t) => t.id === tab)!;
  const results = data.phase === "ready" ? data.results : [];
  const title = exerciseId === null ? current.label : data.phase === "ready" ? exerciseTitle(results, names, exerciseId) ?? "Exercise" : "Exercise";
  useEffect(() => {
    document.title = `${title} · Elastic Trainer`;
  }, [title]);

  const now = Date.now();
  const timeZone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const heading = exerciseId === null ? current.label : "Exercise";
  const ready = data.phase === "ready" ? data : null;
  // One live region for loading, error and signing-out text, always in the tree so only its text changes.
  const statusText =
    data.phase === "loading"
      ? "Loading…"
      : data.phase === "error"
        ? readErrorText(data.error)
        : data.phase === "cleared"
          ? out.busy ? SIGNING_OUT : out.error
          : "";
  let view = null;
  if (ready) {
    const common = { results, names, now, timeZone };
    const partial =
      tab === "history"
        ? null
        : partialNoteOf({ exercise: exerciseId !== null, resume: ready.resume !== null, truncated: ready.truncated, count: results.length, dropped: ready.dropped });
    const note = partial && (
      <p class="history-note partial-note">
        {partial.text}
        {partial.link && (
          <>
            {" "}Go to <a class="text-link" href="#/history">History</a> and press Load more.
          </>
        )}
      </p>
    );
    view =
      exerciseId !== null ? (
        <ExerciseDetail {...common} exerciseId={exerciseId} note={note} />
      ) : tab === "progress" ? (
        <Progress {...common} progress={ready.progress} note={note} />
      ) : tab === "history" ? (
        <History
          {...common}
          hasMore={ready.resume !== null}
          truncated={ready.truncated}
          onLoadMore={loadMore}
          loadingMore={ready.loadingMore === true}
          loadMoreError={ready.moreError ? readErrorText(ready.moreError, true) : undefined}
          loadMoreStatus={ready.moreStatus}
        />
      ) : (
        <Stats {...common} note={note} />
      );
  }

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
        {/* Sign out always clears the data, so its failure shows in the read-status line below, not here. */}
        <p class="account-status" role="status">
          {data.phase === "cleared" ? "" : out.error}
        </p>
        {/* Before the data: a card with the heading, the status line and Try again; then the view in its place. */}
        <div class={ready ? "view" : "card"}>
          {!ready && <h2>{heading}</h2>}
          <p class="read-status" role="status">
            {statusText}
          </p>
          {data.phase === "error" && (
            <button
              type="button"
              class="button read-retry"
              onClick={() => {
                wantFocus.current = { hash, moved: false };
                load();
              }}
            >
              Try again
            </button>
          )}
          {view}
        </div>
      </main>
    </div>
  );
}
