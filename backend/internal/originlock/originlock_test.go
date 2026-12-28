package originlock

import (
	"bytes"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

var (
	current  = "MARKER-" + strings.Repeat("c", minSecret)
	previous = "MARKER-" + strings.Repeat("p", minSecret)
)

// serve sends one request with the given header values and reports the status, whether next ran, and the log.
func serve(t *testing.T, s Settings, values ...string) (status int, ran bool, log string) {
	t.Helper()
	l, err := New(s)
	if err != nil {
		t.Fatal(err)
	}
	var out bytes.Buffer
	next := http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { ran = true })
	h := l.Wrap(next, slog.New(slog.NewJSONHandler(&out, nil)), func(*http.Request) string { return "id-1" })
	r := httptest.NewRequest("GET", "/v1/health?MARKER-query", nil)
	r.RemoteAddr = "MARKER-ip"
	r.Header.Set("X-Forwarded-For", "MARKER-ip")
	for _, v := range values {
		r.Header.Add(Header, v)
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	if strings.Contains(out.String()+w.Body.String(), "MARKER") {
		t.Errorf("value in the log or reply: %s %s", out.String(), w.Body)
	}
	if w.Code == http.StatusForbidden && (w.Body.String() != `{"error":"forbidden","message":"forbidden"}` ||
		w.Header().Get("Cache-Control") != "no-store" || w.Header().Get("Content-Type") != "application/json") {
		t.Errorf("refusal %v %s", w.Header(), w.Body)
	}
	return w.Code, ran, out.String()
}

func TestModes(t *testing.T) {
	headers := []struct {
		name   string
		values []string
		good   bool // with current and previous accepted
	}{
		{"current", []string{current}, true},
		{"previous", []string{previous}, true},
		{"missing", nil, false},
		{"empty", []string{""}, false},
		{"wrong, same length", []string{current[:len(current)-1] + "x"}, false},
		{"prefix", []string{current[:len(current)-1]}, false},
		{"longer", []string{current + "c"}, false},
		{"twice", []string{current, current}, false},
		{"joined", []string{current + "," + current}, false},
	}
	for _, mode := range []string{"", "off", "log", "enforce"} {
		for _, h := range headers {
			status, ran, log := serve(t, Settings{mode, current, previous}, h.values...)
			checks := mode == "log" || mode == "enforce"
			refused := mode == "enforce" && !h.good
			if ran == refused || (status == http.StatusForbidden) != refused {
				t.Errorf("mode %q, %s: status %d, handler ran %t", mode, h.name, status, ran)
			}
			want := 0
			if checks && !h.good {
				want = 1
			}
			if strings.Count(log, "\n") != want || want == 1 && !strings.Contains(log, `"request_id":"id-1"`) {
				t.Errorf("mode %q, %s: log %q", mode, h.name, log)
			}
		}
	}
}

// After a rotation the previous value no longer works.
func TestPreviousIsRefusedOnceRemoved(t *testing.T) {
	if status, ran, _ := serve(t, Settings{"enforce", current, ""}, previous); status != http.StatusForbidden || ran {
		t.Errorf("status %d, handler ran %t", status, ran)
	}
	if status, ran, _ := serve(t, Settings{"enforce", current, ""}, ""); status != http.StatusForbidden || ran {
		t.Errorf("empty value: status %d, handler ran %t", status, ran)
	}
}

func TestBadSettingsStopTheStart(t *testing.T) {
	short := "MARKER-short"
	for _, s := range []Settings{
		{"enforce", "", ""}, {"enforce", "", previous}, {"enforce", short, ""}, {"enforce", current, short},
		{"log", "", ""}, {"Enforce", current, ""}, {"enforce ", current, ""}, {"MARKER", current, ""},
	} {
		l, err := New(s)
		if err == nil || l != nil {
			t.Fatalf("%q accepted", s.Mode)
		}
		if strings.Contains(err.Error(), "MARKER") {
			t.Errorf("value in %v", err)
		}
	}
	for _, mode := range []string{"", "off"} {
		if _, err := New(Settings{mode, "", ""}); err != nil {
			t.Errorf("%q: %v", mode, err)
		}
	}
}

func TestFromEnv(t *testing.T) {
	env := map[string]string{"ORIGIN_LOCK_MODE": "enforce", "ORIGIN_SECRET": current, "ORIGIN_SECRET_ALSO_ACCEPTED": previous}
	l, err := FromEnv(func(name string) string { return env[name] })
	if err != nil || !l.enforce || !l.accepts([]string{current}) || !l.accepts([]string{previous}) {
		t.Fatalf("%+v, %v", l, err)
	}
	if l, err := FromEnv(func(string) string { return "" }); err != nil || l.enabled {
		t.Errorf("no settings: %+v, %v", l, err)
	}
}
