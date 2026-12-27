package store

import (
	"context"
	"strings"
	"testing"
	"time"
)

func TestCreateFamilyRefusesInvalidFamilyID(t *testing.T) {
	f := &fakeAPI{}
	s := fakeStore(f)
	good := newID()
	for name, id := range map[string]string{
		"empty": "", "short": good[:31], "long": good + "0", "upper": strings.ToUpper("ab" + good[2:]),
		"not hex": "g" + good[1:], "separator": good[:31] + "#",
	} {
		got, err := s.CreateFamily(context.Background(), markerUser, id, hourAhead)
		want(t, err, ErrInvalid)
		if got != (Family{}) {
			t.Errorf("%s: family %+v", name, got)
		}
	}
	if f.calls != 0 {
		t.Fatalf("%d requests sent", f.calls)
	}
}

func TestCreateFamilyNeverOverwrites(t *testing.T) {
	e := newEnv(t)
	u := e.user("1." + strings.Repeat("A", 43))
	id := newID()
	first, err := e.s.CreateFamily(e.ctx, u.ID, id, e.now.Add(time.Hour))
	want(t, err, nil)
	if first.ID != id || first.Generation != 1 || first.Used {
		t.Fatalf("created %+v", first)
	}
	want(t, e.s.MarkFamilyUsed(e.ctx, u.ID, id, 1), nil)

	e.now = e.now.Add(time.Minute)
	second, err := e.s.CreateFamily(e.ctx, u.ID, id, e.now.Add(2*time.Hour))
	if err == nil {
		t.Fatalf("second create succeeded: %+v", second)
	}
	got, err := e.s.GetFamily(e.ctx, u.ID, id)
	want(t, err, nil)
	if !got.Used || !got.CreatedAt.Equal(first.CreatedAt) || !got.ExpiresAt.Equal(first.ExpiresAt) {
		t.Fatalf("overwritten: %+v, first %+v", got, first)
	}
}

func TestCreateFamilyForAnUnknownStatus(t *testing.T) {
	e := newEnv(t)
	u := e.user("1." + strings.Repeat("A", 43))
	profile, err := e.s.get(e.ctx, "test", profileKey(u.ID))
	want(t, err, nil)
	profile["status"] = str("odd")
	e.put(profile)

	before := len(e.scan())
	_, err = e.s.CreateFamily(e.ctx, u.ID, newID(), e.now.Add(time.Hour))
	want(t, err, ErrUserNotActive)
	if after := len(e.scan()); after != before {
		t.Errorf("%d items, then %d", before, after)
	}
}
