import { useEffect, useRef, useState } from "preact/hooks";
import { loadGis, renderGisButton } from "../auth/gis";
import { SessionError, type SessionApi, type SessionFailure } from "../auth/session";

/** Status line text for each failure, in the app's wording (account_strings.xml). */
export const FAILURE_TEXT: Record<SessionFailure["kind"], string> = {
  no_account:
    "This Google account isn't set up yet. Sign in with it in the app (Settings), then sign in here again. To see results here, switch on Upload my results in the app.",
  offline: "Couldn't reach the server. Check your connection and try again.",
  waking: "The server is waking up. Try again in a moment.",
  limited: "Too many requests from this network. Wait a few minutes, then try again.",
  too_many: "Too many tries. Wait a few minutes, then try again.",
  failed: "That didn't work. Try again later.",
};

/** Anything that isn't a SessionError is unexpected, so it reads as "failed". */
export const failureOf = (e: unknown): SessionFailure => (e instanceof SessionError ? e.failure : { kind: "failed" });

const RETRY_DEFAULT_S = 5;
const RETRY_CAP_S = 30;
const NONCE_MARGIN_S = 60;

interface Props {
  api: SessionApi;
  /** Announced in the status line after mount, e.g. "Signed out."; the heading takes focus. */
  notice?: string;
  /** When given, "Try again" re-runs the session check instead of only preparing a new button. */
  recheck?(): void;
  /** Focus the heading on mount even without a notice (after a user-started recheck). */
  focusHeading?: boolean;
  onSignedIn(): void;
}

export function SignIn({ api, notice, recheck, focusHeading, onSignedIn }: Props) {
  const slot = useRef<HTMLDivElement>(null);
  const section = useRef<HTMLElement>(null);
  const heading = useRef<HTMLHeadingElement>(null);
  const statusLine = useRef<HTMLParagraphElement>(null);
  const signedIn = useRef(onSignedIn);
  signedIn.current = onSignedIn;
  const run = useRef<() => void>(() => undefined);
  const [status, setStatus] = useState("");
  const [stuck, setStuck] = useState(false);
  const [waiting, setWaiting] = useState(false);
  const [focusStatus, setFocusStatus] = useState(0);

  // One nonce per button: nonces are single use and expire, so the button is renewed before expiry and after a failure.
  useEffect(() => {
    let alive = true;
    let busy = false;
    let generation = 0;
    let waitingNow = false;
    // Set when the status shows a failure the next fresh button resolves (prepare's own, or one waited out).
    let clearOnReady = false;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const after = (seconds: number, f: () => void) => {
      clearTimeout(timer);
      timer = setTimeout(f, seconds * 1000);
    };
    const clearSlot = () => slot.current?.replaceChildren();
    // Waits out a 503 or 429 with the message up and "Try again" shown, then asks for a new nonce.
    const waitThen = (failure: SessionFailure, auto: boolean) => {
      const s = "retryAfterSeconds" in failure ? failure.retryAfterSeconds : undefined;
      generation++;
      clearSlot();
      clearOnReady = true;
      waitingNow = true;
      setWaiting(true);
      after(Math.min(RETRY_CAP_S, s ?? RETRY_DEFAULT_S), () => void prepare(auto, true));
    };

    /**
     * `auto` marks the one automatic retry after a busy nonce call; a second busy answer then waits for the user.
     * `checking` (Try again, or the retry after a wait) shows "Checking…" so a repeated failure is announced again.
     */
    const prepare = async (auto = false, checking = false) => {
      clearTimeout(timer);
      const mine = ++generation;
      clearSlot();
      // Try again is about to go away; keep focus in the view rather than letting it drop to the page.
      if (waitingNow && section.current?.contains(document.activeElement)) heading.current?.focus();
      waitingNow = false;
      if (checking) setStatus("Checking…");
      setStuck(false);
      setWaiting(false);
      try {
        const [id, n] = await Promise.all([
          loadGis().catch(() => Promise.reject(new SessionError({ kind: "offline" }))),
          api.nonce(),
        ]);
        if (!alive || mine !== generation || !slot.current) return;
        renderGisButton(id, slot.current, n.nonce, (idToken) => void attempt(idToken));
        if (clearOnReady || checking) setStatus("");
        clearOnReady = false;
        after(Math.max(10, n.expiresIn - NONCE_MARGIN_S), () => {
          if (!busy) void prepare();
        });
      } catch (e) {
        if (!alive || mine !== generation) return;
        const failure = failureOf(e);
        setStatus(FAILURE_TEXT[failure.kind]);
        clearOnReady = true;
        if ((failure.kind === "waking" || failure.kind === "too_many") && !auto) waitThen(failure, true);
        else setStuck(true);
      }
    };

    const attempt = async (idToken: string) => {
      if (busy) return;
      busy = true;
      clearTimeout(timer);
      setStatus("Signing in…");
      const outcome = await api.signIn(idToken).catch((e: unknown) => failureOf(e));
      busy = false;
      if (!alive) return;
      if (outcome.kind === "signed-in") return signedIn.current();
      setStatus(FAILURE_TEXT[outcome.kind]);
      setFocusStatus((n) => n + 1);
      if (outcome.kind === "waking" || outcome.kind === "too_many") waitThen(outcome, false);
      else if (outcome.kind === "limited") {
        // A fresh nonce would hit the same limit, so the user waits and presses Try again.
        generation++;
        clearSlot();
        clearOnReady = true;
        setStuck(true);
      } else {
        clearOnReady = false; // the reason stays next to the fresh button
        void prepare();
      }
    };

    run.current = () => void prepare(false, true);
    void prepare();
    return () => {
      alive = false;
      clearTimeout(timer);
    };
  }, [api]);

  // Set after mount so screen readers announce it: a live region that starts filled is not read out.
  useEffect(() => {
    if (notice) setStatus(notice);
    if (notice || focusHeading) heading.current?.focus();
  }, []);

  useEffect(() => {
    if (focusStatus > 0) statusLine.current?.focus();
  }, [focusStatus]);

  // The button goes away once preparing starts, so focus moves to the heading instead of dropping to the page.
  const tryAgain = () => {
    if (recheck) return recheck();
    run.current();
    heading.current?.focus();
  };

  return (
    <section class="card signin" ref={section} aria-labelledby="signin-title">
      <h2 id="signin-title" ref={heading} tabIndex={-1}>
        Sign in
      </h2>
      <p>To see your progress, history and stats, sign in with the Google account you use in the app.</p>
      <div class="gis-slot" ref={slot} hidden={stuck} />
      {(stuck || waiting || recheck) && (
        <button type="button" class="button" onClick={tryAgain}>
          Try again
        </button>
      )}
      <p class="signin-status" role="status" ref={statusLine} tabIndex={-1}>
        {status}
      </p>
      <p class="signin-note">
        This site shows only what the app has uploaded. Your name, email, notes, pain scores, test scores and weights are
        never uploaded.
      </p>
      <p class="signin-note">
        The sign-in button comes from Google and may show your Google name and photo. This site and its server don't keep
        them. Signing in sets one cookie. You stay signed in for up to 12 hours, or until you've been away for 2 hours.
      </p>
      <p class="signin-note">
        To delete your online account and everything uploaded with it, open the app's Settings, sign in with this Google
        account if you aren't already, then tap Delete my online account.
      </p>
      <p class="signin-note">
        Your data is stored in Ireland. Amazon's network passes your requests on and may handle them briefly in other
        countries. It also uses your internet address briefly to limit how many requests one address can make. We don't
        store it.
      </p>
    </section>
  );
}
