package auth_test

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"slices"
	"strings"
	"testing"
	"testing/iotest"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/auth"
)

type fakeStore struct {
	log                        []string
	args                       []any
	used                       map[string]bool
	userID                     string // an existing user; empty means create
	useErr, findErr, familyErr error
	families                   []auth.Family
}

func (s *fakeStore) UseNonce(_ context.Context, hash string, expiresAt time.Time) error {
	s.log = append(s.log, "UseNonce")
	s.args = append(s.args, hash, expiresAt)
	if s.useErr != nil {
		return s.useErr
	}
	if s.used[hash] {
		return fmt.Errorf("wrapped: %w", auth.ErrNonceUsed)
	}
	if s.used == nil {
		s.used = map[string]bool{}
	}
	s.used[hash] = true
	return nil
}

func (s *fakeStore) FindOrCreateUser(_ context.Context, sub, newID string, at time.Time) (string, error) {
	s.log = append(s.log, "FindOrCreateUser")
	s.args = append(s.args, sub, newID, at)
	if s.findErr != nil {
		return "partial-user", s.findErr
	}
	if s.userID != "" {
		return s.userID, nil
	}
	return newID, nil
}

func (s *fakeStore) CreateFamily(_ context.Context, f auth.Family) error {
	s.log = append(s.log, "CreateFamily")
	s.args = append(s.args, f)
	s.families = append(s.families, f)
	return s.familyErr
}

type rig struct {
	at          time.Time
	sub         string
	store       *fakeStore
	mac         *spyMAC
	refreshMAC  *spyMAC
	accountMAC  *spyMAC
	signer      *testSigner
	keys        *keyServer
	nonces      *auth.Nonces
	refreshKeys *auth.MACKeys
	service     *auth.SignInService
}

// newRig uses separate MAC keys for nonces, refresh tokens and accounts so that each can fail alone.
func newRig(random io.Reader) *rig {
	r := &rig{at: now(), sub: "sub-" + randomHex(), store: &fakeStore{}, mac: newSpyMAC(), refreshMAC: newSpyMAC(),
		accountMAC: newSpyMAC(), signer: newTestSigner(), keys: newKeyServer()}
	r.mac.log, r.refreshMAC.log, r.accountMAC.log, r.signer.log = &r.store.log, &r.store.log, &r.store.log, &r.store.log
	r.nonces = newNonces(keysOf(r.mac), at(r.at))
	r.refreshKeys = keysOf(r.refreshMAC)
	r.service = must(auth.NewSignInService(newGoogle(r.keys, at(r.at)), r.nonces, newIssuer(r.signer, at(r.at)),
		r.refreshKeys, r.accountMAC, r.store, at(r.at), random))
	return r
}

func (r *rig) nonce(t *testing.T) string {
	t.Helper()
	n, _, err := r.nonces.Issue(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	r.store.log = nil
	return n
}

func (r *rig) idToken(nonce string) string { return signID(idHeader(), idClaims(r.at, r.sub, nonce)) }

func TestSignIn(t *testing.T) {
	ids := []byte("0123456789abcdefFEDCBA9876543210")
	r := newRig(bytes.NewReader(ids))
	nonce := r.nonce(t)
	got, err := r.service.SignIn(context.Background(), r.idToken(nonce))
	if err != nil {
		t.Fatal(err)
	}
	wantOrder := []string{"mac et-nonce-v1", "UseNonce", "mac et-google-sub-v1", "FindOrCreateUser", "sign", "mac et-refresh-v1", "CreateFamily"}
	if !slices.Equal(r.store.log, wantOrder) {
		t.Fatalf("calls %v, want %v", r.store.log, wantOrder)
	}
	userID, familyID := hex.EncodeToString(ids[:16]), hex.EncodeToString(ids[16:])
	sum := sha256.Sum256(must(base64.RawURLEncoding.DecodeString(strings.Split(nonce, ".")[2])))
	wantArgs := []any{
		hex.EncodeToString(sum[:]), r.at.Add(10 * time.Minute).UTC(),
		"1." + r.accountMAC.tag("et-google-sub-v1|"+r.sub), userID, r.at,
		auth.Family{UserID: userID, FamilyID: familyID, Generation: 1, CreatedAt: r.at, ExpiresAt: r.at.Add(60 * 24 * time.Hour)},
	}
	if !slices.Equal(r.store.args, wantArgs) {
		t.Fatalf("store arguments %v, want %v", r.store.args, wantArgs)
	}
	if got.UserID != userID || got.AccessTokenLifetime != 15*time.Minute {
		t.Fatalf("session %+v", got)
	}
	claims, err := newVerifier(at(r.at), r.signer.PublicKey()).Verify(got.AccessToken)
	if err != nil || claims.UserID != userID || claims.FamilyID != familyID || claims.Generation != 1 {
		t.Fatal(claims, err)
	}
	refresh, err := auth.VerifyRefreshToken(context.Background(), r.refreshKeys, got.RefreshToken)
	if err != nil || refresh != (auth.RefreshClaims{UserID: userID, FamilyID: familyID, Generation: 1}) {
		t.Fatal(refresh, err)
	}
}

func TestSignInExistingUserAndRandomIDs(t *testing.T) {
	r := newRig(nil)
	r.store.userID = "existing-user"
	for range 2 {
		got, err := r.service.SignIn(context.Background(), r.idToken(r.nonce(t)))
		if err != nil || got.UserID != "existing-user" {
			t.Fatal(got, err)
		}
		claims, err := newVerifier(at(r.at), r.signer.PublicKey()).Verify(got.AccessToken)
		if err != nil || claims.UserID != "existing-user" {
			t.Fatal(claims, err)
		}
	}
	a, b := r.store.families[0].FamilyID, r.store.families[1].FamilyID
	if a == b || len(a) != 32 || r.store.families[0].UserID != "existing-user" {
		t.Fatal(r.store.families)
	}
}

func TestSignInReplay(t *testing.T) {
	r := newRig(nil)
	token := r.idToken(r.nonce(t))
	if _, err := r.service.SignIn(context.Background(), token); err != nil {
		t.Fatal(err)
	}
	r.store.log = nil
	got, err := r.service.SignIn(context.Background(), token)
	checkErr(t, err, auth.ErrBadToken, token, r.sub)
	if got != (auth.Session{}) || !slices.Equal(r.store.log, []string{"mac et-nonce-v1", "UseNonce"}) {
		t.Fatal(got, r.store.log)
	}
}

func TestSignInNeverSpendsNonceOnBadInput(t *testing.T) {
	for name, make := range map[string]func(*testing.T, *rig) string{
		"bad signature": func(t *testing.T, r *rig) string {
			p := strings.Split(r.idToken(r.nonce(t)), ".")
			return with(p, 2, otherChar(p[2]))
		},
		"wrong aud": func(t *testing.T, r *rig) string {
			c := idClaims(r.at, r.sub, r.nonce(t))
			c["aud"] = "someone-else"
			return signID(idHeader(), c)
		},
		"wrong iss": func(t *testing.T, r *rig) string {
			c := idClaims(r.at, r.sub, r.nonce(t))
			c["iss"] = "https://issuer.example.com"
			return signID(idHeader(), c)
		},
		"expired": func(t *testing.T, r *rig) string {
			c := idClaims(r.at, r.sub, r.nonce(t))
			c["exp"] = r.at.Unix()
			return signID(idHeader(), c)
		},
		"nonce MAC": func(t *testing.T, r *rig) string {
			p := strings.Split(r.nonce(t), ".")
			return r.idToken(with(p, 4, otherChar(p[4])))
		},
		"nonce from another key": func(t *testing.T, r *rig) string {
			other := newRig(nil)
			return r.idToken(other.nonce(t))
		},
		"nonce expired": func(t *testing.T, r *rig) string {
			old, _, err := newNonces(keysOf(r.mac), at(r.at.Add(-10*time.Minute))).Issue(context.Background())
			if err != nil {
				t.Fatal(err)
			}
			r.store.log = nil
			return r.idToken(old)
		},
		"nonce junk": func(t *testing.T, r *rig) string { return r.idToken("junk-" + randomHex()) },
	} {
		t.Run(name, func(t *testing.T) {
			r := newRig(nil)
			token := make(t, r)
			got, err := r.service.SignIn(context.Background(), token)
			checkErr(t, err, auth.ErrBadToken, token, r.sub)
			stored := slices.DeleteFunc(slices.Clone(r.store.log), func(s string) bool { return strings.HasPrefix(s, "mac ") })
			if got != (auth.Session{}) || len(stored) != 0 {
				t.Fatalf("session %+v, calls %v", got, r.store.log)
			}
		})
	}
}

func TestSignInFailures(t *testing.T) {
	// Store messages can hold the sub, so none of their text may come through.
	const storeText = "conditional-write-detail"
	storeErr := func(r *rig) error { return errors.New(storeText + " SUB#" + r.sub) }
	noRandom := func() io.Reader { return iotest.ErrReader(errors.New("no entropy")) }
	all := []string{"UseNonce", "mac", "FindOrCreateUser", "sign", "mac", "CreateFamily"}
	for _, c := range []struct {
		name   string
		random io.Reader
		setup  func(*rig)
		want   error
		calls  []string
	}{
		{"keys unreachable", nil, func(r *rig) { r.keys.status = 500 }, auth.ErrUnavailable, nil},
		{"nonce MAC unavailable", nil, func(r *rig) { r.mac.err = errors.New("kms down") }, auth.ErrUnavailable, nil},
		{"UseNonce fails", nil, func(r *rig) { r.store.useErr = storeErr(r) }, auth.ErrUnavailable, all[:1]},
		{"user being deleted at find", nil, func(r *rig) {
			r.store.findErr = fmt.Errorf("%w SUB#%s", auth.ErrAccountUnavailable, r.sub)
		}, auth.ErrAccountUnavailable, all[:3]},
		{"find fails", nil, func(r *rig) { r.store.findErr = storeErr(r) }, auth.ErrUnavailable, all[:3]},
		{"no randomness for user id", noRandom(), func(*rig) {}, auth.ErrUnavailable, all[:1]},
		{"no randomness for family id", bytes.NewReader(make([]byte, 16)), func(*rig) {}, auth.ErrUnavailable, all[:1]},
		{"store returns an unusable id", nil, func(r *rig) { r.store.userID = "a.b" }, auth.ErrUnavailable, all[:4]},
		{"signing fails", nil, func(r *rig) { r.signer.err = errors.New("kms down") }, auth.ErrUnavailable, all[:4]},
		{"refresh MAC fails", nil, func(r *rig) { r.refreshMAC.err = errors.New("kms down") }, auth.ErrUnavailable, all[:5]},
		{"user being deleted at create", nil, func(r *rig) {
			r.store.familyErr = fmt.Errorf("%w SUB#%s", auth.ErrAccountUnavailable, r.sub)
		}, auth.ErrAccountUnavailable, all},
		{"create fails", nil, func(r *rig) { r.store.familyErr = storeErr(r) }, auth.ErrUnavailable, all},
	} {
		t.Run(c.name, func(t *testing.T) {
			r := newRig(c.random)
			nonce := r.nonce(t)
			token := r.idToken(nonce)
			c.setup(r)
			got, err := r.service.SignIn(context.Background(), token)
			checkErr(t, err, c.want, token, nonce, r.sub)
			if strings.Contains(fmt.Sprintf("%+v", err), storeText) {
				t.Fatalf("store text in %v", err)
			}
			if got != (auth.Session{}) {
				t.Fatalf("session returned with an error: %+v", got)
			}
			// Store and token calls made, leaving out the nonce MAC check.
			var calls []string
			for _, call := range r.store.log {
				if call != "mac et-nonce-v1" {
					calls = append(calls, strings.SplitN(call, " ", 2)[0])
				}
			}
			if !slices.Equal(calls, c.calls) {
				t.Fatalf("calls %v, want %v", calls, c.calls)
			}
		})
	}
}

func TestSignInKeepsNoPersonalClaims(t *testing.T) {
	personal := []string{"Pat Example-Person", "pat.person@example.com", "https://images.example.com/pat-face.png", "Patricia-given"}
	for name, setup := range map[string]func(*rig){
		"success":        func(*rig) {},
		"store failure":  func(r *rig) { r.store.familyErr = errors.New("down") },
		"nonce refused":  func(r *rig) { r.store.useErr = auth.ErrNonceUsed },
		"wrong audience": nil,
	} {
		t.Run(name, func(t *testing.T) {
			r := newRig(nil)
			c := idClaims(r.at, r.sub, r.nonce(t))
			c["name"], c["email"], c["picture"], c["given_name"] = personal[0], personal[1], personal[2], personal[3]
			if setup == nil {
				c["aud"] = "someone-else"
			} else {
				setup(r)
			}
			got, err := r.service.SignIn(context.Background(), signID(idHeader(), c))
			if (name == "success") != (err == nil) {
				t.Fatal(err)
			}
			seen := fmt.Sprintf("%+v %+v %v %+v", r.store.args, got, err, err)
			if p := strings.Split(got.AccessToken, "."); len(p) == 3 {
				seen += string(must(base64.RawURLEncoding.DecodeString(p[1])))
			}
			for _, value := range personal {
				if strings.Contains(seen, value) {
					t.Fatalf("personal claim kept: %q", value)
				}
			}
		})
	}
}
