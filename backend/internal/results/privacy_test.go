package results

import (
	"bytes"
	"errors"
	"fmt"
	"log"
	"log/slog"
	"strings"
	"testing"
)

const marker = "Zq9Marker"

func TestNothingLeaks(t *testing.T) {
	var logged bytes.Buffer
	oldLogger, oldOut, oldFlags := slog.Default(), log.Writer(), log.Flags()
	t.Cleanup(func() { slog.SetDefault(oldLogger); log.SetOutput(oldOut); log.SetFlags(oldFlags) })
	// SetDefault also routes the log package here.
	slog.SetDefault(slog.New(slog.NewTextHandler(&logged, &slog.HandlerOptions{Level: slog.LevelDebug})))

	clean := func(what string, err error) {
		t.Helper()
		if err == nil {
			t.Errorf("%s: no error", what)
			return
		}
		if s := fmt.Sprintf("%s|%v|%+v|%q", err.Error(), err, err, err); strings.Contains(s, marker) {
			t.Errorf("%s leaks: %s", what, s)
		}
	}

	r := goodResult(marker+"r").with("sessionId", `"`+marker+`s"`)
	m := `"` + marker + `"`
	for what, b := range map[string]string{
		"unknown top":      `{` + m + `:1}`,
		"unknown nested":   body(`{` + m + `:` + m + `}`),
		"repeated":         body(`{"resultId":{` + m + `:1,` + m + `:2}}`),
		"repeated known":   body(`{"resultId":` + m + `,"resultId":` + m + `}`),
		"syntax in value":  body(`{"resultId":` + m + ` ` + m + `}`),
		"bad literal":      body(`{"resultId":` + marker + `}`),
		"bad escape":       body(`{"resultId":"` + marker + `\q"}`),
		"invalid UTF-8":    body(`{"resultId":"` + marker + "\xff\"}"),
		"trailing":         body() + m,
		"top string":       m,
		"results string":   `{"results":` + m + `}`,
		"too many":         body(repeat(r.json(), 51)...),
		"unknown exercise": body(r.with("exercises", `[{`+m+`:1}]`).json()),
	} {
		_, err := Parse([]byte(b), now)
		clean(what, err)
	}

	// Rejections echo only a usable resultId.
	for _, name := range []string{"resultId", "sessionId", "programmeId", "activeSeconds", "activity", "exercises"} {
		batch := mustParse(t, body(goodResult("r1").with(name, `"`+marker+` x"`).json()))
		if got := fmt.Sprintf("%+v", *batch[0].Rejection); strings.Contains(got, marker) {
			t.Errorf("rejection for %s leaks: %s", name, got)
		}
	}

	batch := mustParse(t, body(r.json()))
	storeText := errors.New(marker + " item content")
	for what, s := range map[string]*fakeStore{
		"store error": {t: t, errs: []error{storeText}},
		"not active":  {t: t, errs: []error{fmt.Errorf("%s: %w", marker, ErrUserNotActive)}},
		"broken":      {t: t, unknown: []string{marker}},
	} {
		s.stored = map[string]Result{}
		_, err := upload(t, s, batch)
		clean(what, err)
	}

	if _, err := upload(t, newFakeStore(t), batch); err != nil {
		t.Fatal(err)
	}
	if logged.Len() != 0 {
		t.Errorf("something was logged: %s", logged.String())
	}
	log.Print("probe")
	if !strings.Contains(logged.String(), "probe") {
		t.Fatal("log capture is not working")
	}
}
