package session

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

const (
	day    = 24 * time.Hour
	idle   = 60 * day
	year   = 365 * day
	marker = "zzmarker" // planted in every fake's error; must never come back out
)

func must[T any](v T, err error) T {
	if err != nil {
		panic(err)
	}
	return v
}

func newID() string {
	b := make([]byte, 16)
	rand.Read(b)
	return hex.EncodeToString(b)
}

// flaky fails the failAt-th key operation (MAC or signature) counted from the last arm.
type flaky struct {
	mu            sync.Mutex
	calls, failAt int
}

func (f *flaky) arm(n int) { f.calls, f.failAt = 0, n }

func (f *flaky) next() error {
	f.mu.Lock()
	defer f.mu.Unlock()
	if f.calls++; f.calls == f.failAt {
		return errors.New(marker + " key service")
	}
	return nil
}

type flakyMAC struct {
	inner auth.MAC
	f     *flaky
}

func (m flakyMAC) KeyID() string { return m.inner.KeyID() }

func (m flakyMAC) MAC(ctx context.Context, msg []byte) ([]byte, error) {
	if err := m.f.next(); err != nil {
		return nil, err
	}
	return m.inner.MAC(ctx, msg)
}

type flakySigner struct {
	auth.Signer
	f *flaky
}

func (s flakySigner) SignDigest(ctx context.Context, d []byte) ([]byte, error) {
	if err := s.f.next(); err != nil {
		return nil, err
	}
	return s.Signer.SignDigest(ctx, d)
}

// rig is the keys and the fake clock shared by the service and the store.
type rig struct {
	t        *testing.T
	now      time.Time
	mac      auth.MAC
	keys     *auth.MACKeys // the test's own, never failing
	macFail  flaky
	signFail flaky
	access   *auth.AccessTokenIssuer
	verifier *auth.AccessTokenVerifier
}

func newRig(t *testing.T) *rig {
	r := &rig{t: t, now: time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)}
	signer := must(localkeys.NewSigner())
	r.mac = must(localkeys.NewMAC())
	r.keys = must(auth.NewMACKeys(r.mac))
	r.access = must(auth.NewAccessTokenIssuer(flakySigner{signer, &r.signFail}, "iss", "aud", r.clock))
	r.verifier = must(auth.NewAccessTokenVerifier("iss", "aud", r.clock, signer.PublicKey()))
	return r
}

func (r *rig) clock() time.Time { return r.now }

// service builds a Service; with no MACs given it uses the rig's key, which macFail can break.
func (r *rig) service(st Store, macs ...auth.MAC) *Service {
	if len(macs) == 0 {
		macs = []auth.MAC{flakyMAC{r.mac, &r.macFail}}
	}
	return must(New(must(auth.NewMACKeys(macs[0], macs[1:]...)), r.access, st, r.clock))
}

func (r *rig) token(user, family string, generation int64) string {
	return must(auth.EncodeRefreshToken(context.Background(), r.keys, user, family, generation))
}

// pair checks a returned session in full.
func (r *rig) pair(got auth.Session, user, family string, generation int64) {
	r.t.Helper()
	claims, err := r.verifier.Verify(got.AccessToken)
	wantClaims := auth.AccessClaims{UserID: user, FamilyID: family, Generation: generation,
		ExpiresAt: time.Unix(r.now.Add(auth.AccessTokenLifetime).Unix(), 0).UTC()}
	if err != nil || claims != wantClaims {
		r.t.Fatalf("access claims = %+v, %v; want %+v", claims, err, wantClaims)
	}
	if got.RefreshToken != r.token(user, family, generation) || got.UserID != user ||
		got.AccessTokenLifetime != auth.AccessTokenLifetime {
		r.t.Fatalf("session has the wrong refresh token, user or lifetime (generation %d)", generation)
	}
}

// is requires the bare sentinel itself (==), or for ErrUnavailable an error matching it with exactly its
// text, and no session with an error.
func is(t *testing.T, err, want error, got ...auth.Session) {
	t.Helper()
	if want == ErrUnavailable {
		if !errors.Is(err, want) || err.Error() != want.Error() {
			t.Fatalf("error = %v, want one matching %v with its text", err, want)
		}
	} else if err != want {
		t.Fatalf("error = %v, want %v", err, want)
	}
	for _, s := range got {
		if want != nil && s != (auth.Session{}) {
			t.Fatal("a session came with an error")
		}
	}
	if err != nil && strings.Contains(err.Error(), marker) {
		t.Fatalf("error leaks its cause: %v", err)
	}
}

// hooked records the service's store calls and can run code around them or replace their result.
type hooked struct {
	inner         Store
	mu            sync.Mutex
	calls         []string
	before, after map[string]func() // each runs once
	each          func(i int)       // before the i-th call
	fail          map[string]error  // returned instead of making the call
	lose          map[string]error  // returned after making the call: the write happened, the reply did not
}

func hook(inner Store) *hooked {
	return &hooked{inner: inner, before: map[string]func(){}, after: map[string]func(){}, fail: map[string]error{}, lose: map[string]error{}}
}

func (h *hooked) take(m map[string]func(), name string) func() {
	h.mu.Lock()
	defer h.mu.Unlock()
	f := m[name]
	delete(m, name)
	if f == nil {
		return func() {}
	}
	return f
}

func (h *hooked) enter(name string) (leave func(), err error) {
	h.mu.Lock()
	i := len(h.calls)
	h.calls = append(h.calls, name)
	h.mu.Unlock()
	if h.each != nil {
		h.each(i)
	}
	h.take(h.before, name)()
	return func() { h.take(h.after, name)() }, h.fail[name]
}

func (h *hooked) count(name string) (n int) {
	for _, c := range h.calls {
		if c == name {
			n++
		}
	}
	return n
}

func (h *hooked) called(t *testing.T, names ...string) {
	t.Helper()
	if !slices.Equal(h.calls, names) {
		t.Fatalf("store calls = %v, want %v", h.calls, names)
	}
}

func (h *hooked) GetFamily(ctx context.Context, u, f string) (pgstore.Family, error) {
	leave, err := h.enter("GetFamily")
	defer leave()
	if err != nil {
		return pgstore.Family{}, err
	}
	return h.inner.GetFamily(ctx, u, f)
}

func (h *hooked) AdvanceFamily(ctx context.Context, u, f string, g int64, exp time.Time) error {
	leave, err := h.enter("AdvanceFamily")
	defer leave()
	if err != nil {
		return err
	}
	if err := h.inner.AdvanceFamily(ctx, u, f, g, exp); err != nil {
		return err
	}
	return h.lose["AdvanceFamily"]
}

func (h *hooked) RevokeFamily(ctx context.Context, u, f string) error {
	leave, err := h.enter("RevokeFamily")
	defer leave()
	if err != nil {
		return err
	}
	if err := h.inner.RevokeFamily(ctx, u, f); err != nil {
		return err
	}
	return h.lose["RevokeFamily"]
}

func (h *hooked) IsDeleted(ctx context.Context, u string) (bool, error) {
	leave, err := h.enter("IsDeleted")
	defer leave()
	if err != nil {
		return false, err
	}
	return h.inner.IsDeleted(ctx, u)
}

// backend is all that the database tests need beyond the four Store methods. One harness file per storage.
type backend interface {
	store() Store
	// newUser makes a live account and returns its id.
	newUser(t *testing.T) string
	// putFamily writes the family as given, replacing any with that id; it may already be expired.
	putFamily(t *testing.T, user, family string, f stored)
	// readFamily returns the stored family, expired or revoked too, or the zero value if there is none.
	readFamily(t *testing.T, user, family string) stored
	// account reports whether the user's own record exists and how many families are stored for it.
	account(t *testing.T, user string) (exists bool, families int)
	// deleteAccount writes the deletion record and removes the user and its families, as one step.
	deleteAccount(t *testing.T, user string)
	// lossy returns a store over the same data whose first write is applied and its reply lost. retried says
	// whether the storage client may try again by itself; a nil store means it never does. lost reports the drop.
	lossy(t *testing.T, retried bool) (st Store, lost func() bool)
}

// harness is registered by each storage's file; env names the variable that turns it on.
type harness struct {
	env   string
	start func(t *testing.T, clock func() time.Time) backend
}

var harnesses []harness

// stored is a whole family record; the zero value means there is none.
type stored struct {
	gen              int64
	used             bool
	created, expires int64
	advanced         int64
	revoked          bool
}

// revoked is what a revocation leaves of f: the same record, marked.
func revoked(f stored) stored {
	f.revoked = true
	return f
}

// world is a rig over a real store with its own data.
type world struct {
	*rig
	be  backend
	db  Store
	svc *Service // no hooks
}

func newWorld(t *testing.T) *world {
	t.Helper()
	var vars []string
	var set []harness
	for _, h := range harnesses {
		vars = append(vars, h.env)
		if os.Getenv(h.env) != "" {
			set = append(set, h)
		}
	}
	switch len(set) {
	case 0:
		t.Skipf("no test database configured (set %s): database test skipped", strings.Join(vars, " or "))
	case 1:
	default:
		t.Fatalf("set only one of %s: one run tests one database", strings.Join(vars, ", "))
	}
	w := &world{rig: newRig(t)}
	w.be = set[0].start(t, w.clock)
	w.db = w.be.store()
	w.svc = w.service(w.db)
	return w
}

func (w *world) user() string { return w.be.newUser(w.t) }

// fam is a family signed in now, and just moved to gen.
func (w *world) fam(gen int64, used bool) stored {
	return stored{gen: gen, used: used, created: w.now.Unix(), expires: w.now.Add(idle).Unix(), advanced: w.now.Unix()}
}

// put stores a new family and returns its id.
func (w *world) put(user string, f stored) string {
	w.t.Helper()
	if f.expires <= f.created {
		w.t.Fatal("a stored family always expires after its creation")
	}
	id := newID()
	w.be.putFamily(w.t, user, id, f)
	return id
}

// family is a new user with one family.
func (w *world) family(gen int64, used bool) (user, id string) {
	user = w.user()
	return user, w.put(user, w.fam(gen, used))
}

func (w *world) check(user, id string, want stored) {
	w.t.Helper()
	if got := w.be.readFamily(w.t, user, id); got != want {
		w.t.Fatalf("stored family = %+v, want %+v", got, want)
	}
}

func (w *world) holds(user string, exists bool, families int) {
	w.t.Helper()
	if e, n := w.be.account(w.t, user); e != exists || n != families {
		w.t.Fatalf("account exists = %v with %d families, want %v with %d", e, n, exists, families)
	}
}

func (w *world) delete(user string) { w.be.deleteAccount(w.t, user) }

// use marks the current generation used, as a first signed-in request with the new pair does.
func (w *world) use(user, id string, gen int64) {
	w.t.Helper()
	f := w.be.readFamily(w.t, user, id)
	if f.gen != gen {
		w.t.Fatalf("marking generation %d used, but the family is %+v", gen, f)
	}
	f.used = true
	w.be.putFamily(w.t, user, id, f)
}

// refresh and logout run one call on the unhooked service and require its outcome.
func (w *world) refresh(token string, want error) auth.Session {
	w.t.Helper()
	got, err := w.svc.Refresh(context.Background(), token)
	is(w.t, err, want, got)
	return got
}

func (w *world) logout(token string) {
	w.t.Helper()
	is(w.t, w.svc.Logout(context.Background(), token), nil)
}

// leaky is a store error that carries a sentinel and everything that must not come out.
func leaky(cause error, secrets ...string) error {
	return fmt.Errorf("%s %v: %w", marker, secrets, cause)
}
