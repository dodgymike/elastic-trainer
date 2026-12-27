package session

// These run without a database.

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
	"github.com/dodgymike/elastic-trainer/backend/internal/auth/localkeys"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
)

// mem holds one family and whether its account has a deletion record.
type mem struct {
	now     func() time.Time
	family  *pgstore.Family
	deleted bool
}

func (m *mem) GetFamily(ctx context.Context, _, _ string) (pgstore.Family, error) {
	if ctx.Err() != nil || m.family == nil || !m.now().Before(m.family.ExpiresAt) {
		return pgstore.Family{}, cmp.Or(ctx.Err(), pgstore.ErrNotFound)
	}
	return *m.family, nil
}

func (m *mem) AdvanceFamily(ctx context.Context, _, _ string, g int64, exp time.Time) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if exp.Unix() <= m.now().Unix() { // as the real store does
		return pgstore.ErrInvalid
	}
	m.family.Generation, m.family.Used, m.family.ExpiresAt, m.family.AdvancedAt = g+1, false, exp, m.now()
	return nil
}

func (m *mem) RevokeFamily(ctx context.Context, _, _ string) error {
	if ctx.Err() != nil {
		return ctx.Err()
	}
	if m.family == nil {
		return pgstore.ErrNotFound
	}
	m.family = nil
	return nil
}

func (m *mem) IsDeleted(ctx context.Context, _ string) (bool, error) { return m.deleted, ctx.Err() }

// The store calls each path makes, and the token generation that leads there.
type path struct {
	name     string
	gen      int64 // presented; the family is at 3, unused
	noFamily bool
	calls    []string
	want     error
}

var paths = []path{
	{"rotate", 3, false, []string{"GetFamily", "AdvanceFamily"}, nil},
	{"repeat", 2, false, []string{"GetFamily"}, nil},
	{"reuse", 1, false, []string{"GetFamily", "RevokeFamily", "IsDeleted"}, ErrSignedOut},
	{"no family", 3, true, []string{"GetFamily", "IsDeleted"}, ErrSignedOut},
}

// memCase is a fresh service over mem, set up for p.
func memCase(t *testing.T, p path) (r *rig, m *mem, h *hooked, svc *Service, user, family, token string) {
	r = newRig(t)
	user, family = newID(), newID()
	m = &mem{now: r.clock,
		family: &pgstore.Family{UserID: user, ID: family, Generation: 3, CreatedAt: r.now, ExpiresAt: r.now.Add(idle), AdvancedAt: r.now}}
	if p.noFamily {
		m.family = nil
	}
	h = hook(m)
	return r, m, h, r.service(h), user, family, r.token(user, family, p.gen)
}

func snapshot(m *mem) pgstore.Family {
	if m.family == nil {
		return pgstore.Family{}
	}
	return *m.family
}

// ErrBusy, any other store error and a cancelled context at every store call give ErrUnavailable.
func TestStoreFailureAtEachCall(t *testing.T) {
	errs := map[string]error{
		"busy": pgstore.ErrBusy, "generic": errors.New("boom"), "deadline": context.DeadlineExceeded,
		"condition lost": pgstore.ErrConditionLost, "cancelled": nil,
	}
	for _, p := range paths {
		for i, call := range p.calls {
			for name, cause := range errs {
				if name == "condition lost" && call == "AdvanceFamily" {
					continue // retried: TestConditionLost
				}
				t.Run(p.name+"/"+call+"/"+name, func(t *testing.T) {
					_, m, h, svc, user, family, token := memCase(t, p)
					ctx, cancel := context.WithCancel(context.Background())
					defer cancel()
					if cause == nil {
						h.before[call] = cancel
					} else {
						h.fail[call] = leaky(cause, token, user, family)
					}
					before := snapshot(m)
					got, err := svc.Refresh(ctx, token)
					is(t, err, ErrUnavailable, got)
					if want := cmp.Or(cause, context.Canceled); !errors.Is(err, want) {
						t.Fatalf("the cause %v is lost", want)
					}
					for _, secret := range []string{token, user, family} {
						if strings.Contains(err.Error(), secret) {
							t.Fatal("error holds a token or id")
						}
					}
					h.called(t, p.calls[:i+1]...) // nothing further, so no revocation or second read
					if p.name != "reuse" || i <= 1 {
						if snapshot(m) != before {
							t.Fatal("the family changed")
						}
					}
				})
			}
		}
	}
}

func TestCallsAndOutcomes(t *testing.T) {
	for _, p := range paths {
		t.Run(p.name, func(t *testing.T) {
			_, _, h, svc, _, _, token := memCase(t, p)
			got, err := svc.Refresh(context.Background(), token)
			is(t, err, p.want, got)
			h.called(t, p.calls...)
		})
	}
}

// What the store's sentinels mean at each call, for a live account and for one with a deletion record.
func TestStoreSentinels(t *testing.T) {
	rotate, reuse := paths[0], paths[2]
	for _, c := range []struct {
		p       path
		call    string
		cause   error
		deleted bool
		want    error
		calls   []string
	}{
		{rotate, "GetFamily", pgstore.ErrInvalid, false, ErrSignedOut, []string{"GetFamily"}},
		{rotate, "GetFamily", pgstore.ErrInvalid, true, ErrSignedOut, []string{"GetFamily"}},
		{rotate, "GetFamily", pgstore.ErrNotFound, false, ErrSignedOut, []string{"GetFamily", "IsDeleted"}},
		{rotate, "GetFamily", pgstore.ErrNotFound, true, ErrAccountGone, []string{"GetFamily", "IsDeleted"}},
		{rotate, "AdvanceFamily", pgstore.ErrNotFound, false, ErrSignedOut, []string{"GetFamily", "AdvanceFamily", "IsDeleted"}},
		{rotate, "AdvanceFamily", pgstore.ErrNotFound, true, ErrAccountGone, []string{"GetFamily", "AdvanceFamily", "IsDeleted"}},
		{reuse, "RevokeFamily", pgstore.ErrNotFound, false, ErrSignedOut, []string{"GetFamily", "RevokeFamily", "IsDeleted"}},
		{reuse, "RevokeFamily", pgstore.ErrNotFound, true, ErrAccountGone, []string{"GetFamily", "RevokeFamily", "IsDeleted"}},
	} {
		_, m, h, svc, user, _, token := memCase(t, c.p)
		m.deleted = c.deleted
		h.fail[c.call] = leaky(c.cause, token, user)
		got, err := svc.Refresh(context.Background(), token)
		if err != c.want || !slices.Equal(h.calls, c.calls) {
			t.Errorf("%s: %s %v, deleted %v: error = %v after %v, want %v after %v",
				c.p.name, c.call, c.cause, c.deleted, err, h.calls, c.want, c.calls)
		}
		is(t, err, err, got)
	}
}

// Every refusal after a good MAC asks the deletion record, once and last; nothing else decides account_gone.
func TestEveryRefusalChecksTheDeletionRecord(t *testing.T) {
	revoke := []string{"GetFamily", "RevokeFamily", "IsDeleted"}
	for _, c := range []struct {
		name  string
		token int64
		setup func(m *mem)
		calls []string
	}{
		{"no family", 3, func(m *mem) { m.family = nil }, []string{"GetFamily", "IsDeleted"}},
		{"idle expiry", 3, func(m *mem) { m.family.ExpiresAt = m.now() }, []string{"GetFamily", "IsDeleted"}},
		{"year old", 3, func(m *mem) { m.family.CreatedAt = m.now().Add(-year) }, []string{"GetFamily", "IsDeleted"}},
		{"previous, used", 2, func(m *mem) { m.family.Used = true }, revoke},
		{"older", 1, func(*mem) {}, revoke},
		{"ahead", 4, func(*mem) {}, revoke},
		{"out of generations", auth.MaxGeneration, func(m *mem) { m.family.Generation = auth.MaxGeneration }, revoke},
	} {
		for _, o := range []struct {
			name    string
			deleted bool
			fail    error
			want    error
		}{
			{"live", false, nil, ErrSignedOut},
			{"deleted", true, nil, ErrAccountGone},
			{"check fails", true, pgstore.ErrBusy, ErrUnavailable},
			{"check says not found", false, pgstore.ErrNotFound, ErrUnavailable},
		} {
			t.Run(c.name+"/"+o.name, func(t *testing.T) {
				_, m, h, svc, user, family, token := memCase(t, path{gen: c.token})
				c.setup(m)
				m.deleted = o.deleted
				if o.fail != nil {
					h.fail["IsDeleted"] = leaky(o.fail, token, user, family)
				}
				got, err := svc.Refresh(context.Background(), token)
				is(t, err, o.want, got)
				h.called(t, c.calls...)
			})
		}
	}
}

// The store counts whole seconds, so in the second a session's year ends it has already ended.
func TestTheYearEndsOnAWholeSecond(t *testing.T) {
	for _, c := range []struct {
		name string
		left time.Duration // from the start of the last second to the end
		want error
	}{
		{"same second", 700 * time.Millisecond, ErrSignedOut},
		{"next second", time.Second, nil},
	} {
		for _, gen := range []int64{3, 2} { // the current token, and the one before it
			t.Run(fmt.Sprintf("%s, generation %d", c.name, gen), func(t *testing.T) {
				_, m, h, svc, _, _, token := memCase(t, path{gen: gen})
				m.family.CreatedAt = m.now().Add(c.left - year)
				got, err := svc.Refresh(context.Background(), token)
				is(t, err, c.want, got)
				if c.want != nil {
					h.called(t, "GetFamily", "IsDeleted")
				}
			})
		}
	}
}

// A previous token after the new pair was used is a reuse; at the last generation the previous one still repeats.
func TestRepeatOnlyWhileUnused(t *testing.T) {
	r, m, h, svc, user, family, _ := memCase(t, paths[1])
	m.family.Generation = auth.MaxGeneration
	got, err := svc.Refresh(context.Background(), r.token(user, family, auth.MaxGeneration-1))
	is(t, err, nil)
	r.pair(got, user, family, auth.MaxGeneration)
	h.called(t, "GetFamily")
}

// The write happens and the store returns a plain error: try again, and the retry is decided afresh.
func TestUnknownOutcomeWithoutDatabase(t *testing.T) {
	r, m, h, svc, user, family, token := memCase(t, paths[0])
	h.lose["AdvanceFamily"] = leaky(errors.New("reply lost"), token)
	got, err := svc.Refresh(context.Background(), token)
	is(t, err, ErrUnavailable, got)
	h.called(t, "GetFamily", "AdvanceFamily")
	got, err = svc.Refresh(context.Background(), token)
	is(t, err, nil)
	r.pair(got, user, family, 4)
	if m.family.Generation != 4 {
		t.Fatal("advanced twice")
	}

	_, m, h, svc, _, _, token = memCase(t, paths[2])
	h.lose["RevokeFamily"] = leaky(errors.New("reply lost"), token)
	got, err = svc.Refresh(context.Background(), token)
	is(t, err, ErrUnavailable, got)
	if m.family != nil {
		t.Fatal("not revoked")
	}
	got, err = svc.Refresh(context.Background(), token)
	is(t, err, ErrSignedOut, got)
}

// ErrConditionLost starts over, a bounded number of times, and never revokes by itself.
func TestConditionLost(t *testing.T) {
	_, m, h, svc, _, _, token := memCase(t, paths[0])
	h.fail["AdvanceFamily"] = pgstore.ErrConditionLost
	got, err := svc.Refresh(context.Background(), token)
	is(t, err, ErrUnavailable, got)
	h.called(t, "GetFamily", "AdvanceFamily", "GetFamily", "AdvanceFamily", "GetFamily", "AdvanceFamily")
	if m.family == nil || m.family.Generation != 3 {
		t.Fatal("the family changed")
	}

	// Lost once: the second attempt applies the rules to what it reads then.
	r, _, h, svc, user, family, token := memCase(t, paths[0])
	h.fail["AdvanceFamily"] = pgstore.ErrConditionLost
	h.after["AdvanceFamily"] = func() { delete(h.fail, "AdvanceFamily") }
	got, err = svc.Refresh(context.Background(), token)
	is(t, err, nil)
	r.pair(got, user, family, 4)
	h.called(t, "GetFamily", "AdvanceFamily", "GetFamily", "AdvanceFamily")
}

// A failing key service at verify, access signing or refresh MAC changes nothing, and the token still works.
func TestKeyFailure(t *testing.T) {
	for _, p := range paths[:2] {
		next := int64(3) // the generation this path returns
		if p.name == "rotate" {
			next = 4
		}
		for _, step := range []struct {
			name      string
			sign, mac int
		}{{"verify", 0, 1}, {"access signature", 1, 0}, {"refresh MAC", 0, 2}} {
			t.Run(p.name+"/"+step.name, func(t *testing.T) {
				r, m, h, svc, user, family, token := memCase(t, p)
				r.signFail.arm(step.sign)
				r.macFail.arm(step.mac)
				before := snapshot(m)
				got, err := svc.Refresh(context.Background(), token)
				is(t, err, ErrUnavailable, got)
				if snapshot(m) != before || h.count("AdvanceFamily")+h.count("RevokeFamily") != 0 {
					t.Fatal("a key failure wrote to the family")
				}
				r.signFail.arm(0)
				r.macFail.arm(0)
				got, err = svc.Refresh(context.Background(), token)
				is(t, err, nil)
				r.pair(got, user, family, next)
			})
		}
	}
}

// badTokens are all refused before any store call.
func badTokens(r *rig, user, family string) map[string]string {
	good := r.token(user, family, 3)
	other := must(auth.NewMACKeys(must(localkeys.NewMAC())))
	parts := strings.Split(good, ".")
	wrongMAC := strings.Join(parts[:5], ".") + "." + strings.Split(r.token(user, family, 4), ".")[5]
	return map[string]string{
		"bad MAC": wrongMAC, "malformed": "v1.not-a-token", "empty": "", "oversized": strings.Repeat("a", 4096),
		"unknown key": must(auth.EncodeRefreshToken(context.Background(), other, user, family, 3)),
	}
}

func TestBadTokensTouchNothing(t *testing.T) {
	r, _, h, svc, user, family, _ := memCase(t, paths[0])
	for name, token := range badTokens(r, user, family) {
		t.Run(name, func(t *testing.T) {
			got, err := svc.Refresh(context.Background(), token)
			is(t, err, ErrSignedOut, got)
			is(t, svc.Logout(context.Background(), token), nil)
			h.called(t)
		})
	}
}

func TestLogoutFailures(t *testing.T) {
	for _, c := range []struct {
		name  string
		cause error // from RevokeFamily
		mac   int
		want  error
	}{
		{"busy", pgstore.ErrBusy, 0, ErrUnavailable},
		{"generic", errors.New("boom"), 0, ErrUnavailable},
		{"condition lost", pgstore.ErrConditionLost, 0, ErrUnavailable},
		{"cancelled", context.Canceled, 0, ErrUnavailable},
		{"MAC", nil, 1, ErrUnavailable},
		{"not found", pgstore.ErrNotFound, 0, nil},
		{"invalid id", pgstore.ErrInvalid, 0, nil},
	} {
		t.Run(c.name, func(t *testing.T) {
			r, m, h, svc, user, family, token := memCase(t, paths[0])
			if c.cause != nil {
				h.fail["RevokeFamily"] = leaky(c.cause, token, user, family)
			}
			r.macFail.arm(c.mac)
			m.deleted = true // never reported by logout
			is(t, svc.Logout(context.Background(), token), c.want)
			if h.count("IsDeleted") != 0 {
				t.Fatal("logout read the deletion state")
			}
			if m.family == nil {
				t.Fatal("the family is gone")
			}
		})
	}
}

func TestNewNeedsEveryDependency(t *testing.T) {
	r := newRig(t)
	m := &mem{}
	if _, err := New(r.keys, r.access, m, r.clock); err != nil {
		t.Fatal(err)
	}
	for name, build := range map[string]func() (*Service, error){
		"keys":   func() (*Service, error) { return New(nil, r.access, m, r.clock) },
		"access": func() (*Service, error) { return New(r.keys, nil, m, r.clock) },
		"store":  func() (*Service, error) { return New(r.keys, r.access, nil, r.clock) },
		"clock":  func() (*Service, error) { return New(r.keys, r.access, m, nil) },
	} {
		if svc, err := build(); svc != nil || err == nil {
			t.Errorf("accepted without %s", name)
		}
	}
	if errors.Is(ErrAccountGone, ErrSignedOut) || errors.Is(ErrUnavailable, ErrSignedOut) {
		t.Fatal("the sentinels must be distinct")
	}
}
