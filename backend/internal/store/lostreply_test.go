package store

import (
	"context"
	"crypto/sha256"
	"net/http"
	"os"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"time"

	sdkretry "github.com/aws/aws-sdk-go-v2/aws/retry"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
)

// lossyStore is a store whose first write is applied by DynamoDB Local and its reply dropped,
// so the SDK sends it again. sent counts the write requests.
func lossyStore(t *testing.T, e *env) (s *Store, sent *int) {
	t.Helper()
	transport := loopbackTransport()
	t.Cleanup(transport.CloseIdleConnections)
	endpoint := os.Getenv(endpointEnv) // newEnv has checked it is loopback
	sent = new(int)
	o := fakeOptions(endpoint, roundTrip(func(r *http.Request) (*http.Response, error) {
		res, err := transport.RoundTrip(r)
		if err != nil || strings.HasSuffix(r.Header.Get("X-Amz-Target"), ".GetItem") {
			return res, err
		}
		if *sent++; *sent == 1 {
			if res.StatusCode != http.StatusOK {
				t.Errorf("the dropped write was not applied: status %d", res.StatusCode)
			}
			res.Body.Close()
			return nil, syscall.ECONNRESET
		}
		return res, nil
	}))
	o.Retryer = sdkretry.NewStandard(func(o *sdkretry.StandardOptions) {
		o.Backoff = sdkretry.BackoffDelayerFunc(func(int, error) (time.Duration, error) { return 0, nil })
	})
	return New(dynamodb.New(o), e.table, WithClock(func() time.Time { return e.now })), sent
}

func TestLostReplyThenSDKRetry(t *testing.T) {
	e := newEnv(t)
	type subject struct {
		gk string
		u  User
		f  Family
	}
	count := func(prefix string) (n int) {
		for k := range e.scan() {
			if strings.HasPrefix(k, prefix) {
				n++
			}
		}
		return n
	}
	hash := NonceHash(sha256.Sum256([]byte("made-up nonce")))
	family := func(s *subject) Family {
		f, err := e.s.GetFamily(e.ctx, s.u.ID, s.f.ID)
		want(e.t, err, nil)
		return f
	}
	ctx := context.Background()
	rows := map[string]struct {
		run   func(*Store, *subject) error
		want  error
		check func(*subject)
	}{
		"FindOrCreateUser": {
			run: func(l *Store, s *subject) error {
				gk := fakeKey("2", s.gk)
				u, err := l.FindOrCreateUser(ctx, gk)
				profiles := 0
				for _, it := range e.scan() {
					if v, _ := getStr(it, "googleKey"); v == gk {
						profiles++
					}
				}
				if err == nil && (profiles != 1 || count("GOOGLE#"+gk) != 1 || e.user(gk) != u) {
					e.t.Errorf("duplicate or different user: %d profiles", profiles)
				}
				return err
			},
		},
		"TouchLastSeen": {run: func(l *Store, s *subject) error {
			e.now = e.now.Add(24 * time.Hour)
			return l.TouchLastSeen(ctx, s.u)
		}},
		"MarkUserDeleting": {run: func(l *Store, s *subject) error { return l.MarkUserDeleting(ctx, s.u.ID) }},
		"CreateFamily": {
			run: func(l *Store, s *subject) error {
				f, err := l.CreateFamily(ctx, s.u.ID, newID(), e.now.Add(time.Hour))
				s.f = f
				return err
			},
			check: func(s *subject) {
				if n := count("USER#" + s.u.ID + "|FAMILY#"); n != 2 || family(s) != s.f {
					e.t.Errorf("%d families, want the earlier one and the returned one", n)
				}
			},
		},
		"AdvanceFamily": {
			run: func(l *Store, s *subject) error {
				return l.AdvanceFamily(ctx, s.u.ID, s.f.ID, 1, s.f.ExpiresAt)
			},
			want: ErrConditionLost,
			check: func(s *subject) {
				if f := family(s); f.Generation != 2 || f.Used {
					e.t.Errorf("re-read = %+v, want an unused generation 2", f)
				}
			},
		},
		"MarkFamilyUsed": {run: func(l *Store, s *subject) error { return l.MarkFamilyUsed(ctx, s.u.ID, s.f.ID, 1) }},
		"RevokeFamily": {
			run:  func(l *Store, s *subject) error { return l.RevokeFamily(ctx, s.u.ID, s.f.ID) },
			want: ErrNotFound,
		},
		"ConsumeNonce": {
			run:  func(l *Store, s *subject) error { return l.ConsumeNonce(ctx, hash, e.now.Add(time.Minute)) },
			want: ErrConditionLost,
		},
		"IncrementRate": {run: func(l *Store, s *subject) error {
			n, err := l.IncrementRate(ctx, s.u.ID)
			if n != 2 {
				e.t.Errorf("count = %d, want the one request counted twice", n)
			}
			return err
		}},
		"PutNew": {
			run: func(l *Store, s *subject) error {
				existing, err := l.PutNew(ctx, s.u.ID, e.now, batch("a", "b"))
				if existing != nil {
					e.t.Errorf("own write reported as stored: %v", existing)
				}
				return err
			},
			check: func(s *subject) {
				if n := count("USER#" + s.u.ID + "|RESULT#"); n != 2 {
					e.t.Errorf("%d results, want 2", n)
				}
			},
		},
	}
	if len(rows) != len(writeOps) {
		t.Fatalf("%d rows for %d write operations", len(rows), len(writeOps))
	}
	for i, op := range writeOps {
		c, ok := rows[op.name]
		if !ok {
			t.Fatalf("no row for %s", op.name)
		}
		t.Run(op.name, func(t *testing.T) {
			e.t, e.now = t, testNow
			s := &subject{gk: strconv.Itoa(i)}
			s.u = e.user(fakeKey("1", s.gk))
			s.f = e.family(s.u)
			lossy, sent := lossyStore(t, e)
			err := c.run(lossy, s)
			want(t, err, c.want)
			if *sent != 2 {
				t.Fatalf("%d write requests, want the lost one and one SDK retry", *sent)
			}
			if c.check != nil {
				c.check(s)
			}
		})
	}
}
