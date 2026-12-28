// Google Identity Services: loaded by a <script src> added from here (the CSP allows no inline code).

export interface GoogleId {
  initialize(config: { client_id: string; nonce: string; callback: (r: { credential?: string }) => void }): void;
  renderButton(parent: HTMLElement, options: Record<string, string | number>): void;
  disableAutoSelect?(): void;
}
type GisWindow = Window & { google?: { accounts?: { id?: GoogleId } } };

/** On sign-out: stops Google signing this browser straight back in. Does nothing if GIS never loaded. */
export function disableGisAutoSelect() {
  try {
    (window as GisWindow).google?.accounts?.id?.disableAutoSelect?.();
  } catch {
    // GIS is optional here; signing out already worked
  }
}

let loading: Promise<GoogleId> | null = null;
const LOAD_TIMEOUT_MS = 15_000;

/** Loads the GIS script once. Rejects (and lets the next call try again) if it can't load: treat that as offline. */
export function loadGis(url: string = __TRAINER_CONFIG__.gisScriptUrl): Promise<GoogleId> {
  const ready = () => (window as GisWindow).google?.accounts?.id;
  if (ready()) return Promise.resolve(ready()!);
  if (loading) return loading;
  loading = new Promise<GoogleId>((resolve, reject) => {
    const s = document.createElement("script");
    // Any failure removes the tag, so a retry adds a fresh one instead of a duplicate.
    const fail = (why: string) => {
      clearTimeout(timer);
      s.remove();
      reject(new Error(why));
    };
    const timer = setTimeout(() => fail("gis load timed out"), LOAD_TIMEOUT_MS);
    s.src = url;
    s.async = true;
    s.addEventListener("load", () => {
      const id = ready();
      if (!id) return fail("gis missing");
      clearTimeout(timer);
      resolve(id);
    });
    s.addEventListener("error", () => fail("gis load failed"));
    document.head.append(s);
  }).catch((e) => {
    loading = null;
    throw e;
  });
  return loading;
}

/**
 * Shows Google's button in `parent` for one attempt with this single-use nonce. `onCredential` gets the ID token;
 * the caller sends it once and drops it.
 */
export function renderGisButton(id: GoogleId, parent: HTMLElement, nonce: string, onCredential: (idToken: string) => void) {
  // Each attempt needs a fresh nonce, so initialize runs again per button; GIS may warn it was called multiple times.
  id.initialize({
    client_id: __TRAINER_CONFIG__.googleWebClientId,
    nonce,
    callback: (r) => {
      if (typeof r.credential === "string" && r.credential !== "") onCredential(r.credential);
    },
  });
  // Google allows 200 to 400 px; fit the slot so the button never overflows a narrow or zoomed screen.
  const width = Math.max(200, Math.min(400, parent.clientWidth || 0));
  id.renderButton(parent, { type: "standard", theme: "outline", size: "large", shape: "pill", text: "signin_with", width });
}
