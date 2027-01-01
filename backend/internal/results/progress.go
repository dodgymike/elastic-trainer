package results

import "time"

// Days-done limits.
const (
	MaxDayChanges = 400
	MaxDay        = 999
)

// DayChange says that a day was marked done or not done at a time.
type DayChange struct {
	Day              int64 `json:"day"`
	Done             bool  `json:"done"`
	ChangedAtEpochMs int64 `json:"changedAtEpochMs"`
}

// ParseChanges decodes and validates the body of a days-done request: 1 to MaxDayChanges changes of distinct days.
// Unlike a result, one bad change refuses the whole request. The caller's duties and the errors are as for Parse.
func ParseChanges(body []byte, now time.Time) ([]DayChange, error) {
	p := newParser(body, now)
	var changes []DayChange
	var newest int64
	seen := map[int64]bool{}
	valid := true
	err := p.document(func(name string) error {
		if name != "changes" {
			return &RequestError{CodeUnknownField}
		}
		if p.d.PeekKind() != '[' {
			_, err := p.value()
			return err
		}
		return p.array(func() error {
			if len(changes) == MaxDayChanges && p.d.PeekKind() != 0 {
				return &RequestError{CodeInvalidRequest}
			}
			c, ok, err := p.change()
			valid = valid && ok && !seen[c.Day]
			seen[c.Day] = true
			newest = max(newest, c.ChangedAtEpochMs)
			changes = append(changes, c)
			return err
		})
	})
	if err == nil {
		err = p.verdict(valid && len(changes) > 0, newest)
	}
	if err != nil {
		return nil, err
	}
	return changes, nil
}

// change reads one element of changes; ok is false if it is not a complete, valid object, whatever its time.
func (p *parser) change() (c DayChange, ok bool, err error) {
	if p.d.PeekKind() != '{' {
		_, err = p.value()
		return c, false, err
	}
	var day, done, changedAt bool
	err = p.object(func(name string) (err error) {
		switch name {
		case "day":
			c.Day, day, err = p.integer(MaxDay)
		case "done":
			c.Done, done, err = p.boolean()
		case "changedAtEpochMs":
			c.ChangedAtEpochMs, changedAt, err = p.integer(MaxInteger)
		default:
			return &RequestError{CodeUnknownField}
		}
		return err
	})
	return c, day && done && changedAt, err
}

// ParseClear decodes and validates the body of a clear, and returns its time. Otherwise it is as ParseChanges.
func ParseClear(body []byte, now time.Time) (int64, error) {
	p := newParser(body, now)
	var clearedAt int64
	valid := false
	err := p.document(func(name string) (err error) {
		if name != "clearedAtEpochMs" {
			return &RequestError{CodeUnknownField}
		}
		clearedAt, valid, err = p.integer(MaxInteger)
		return err
	})
	if err == nil {
		err = p.verdict(valid, clearedAt)
	}
	if err != nil {
		return 0, err
	}
	return clearedAt, nil
}

// verdict refuses a well-formed request with a bad value, or else with a time too far ahead.
func (p *parser) verdict(valid bool, newest int64) error {
	switch {
	case !valid:
		return &RequestError{CodeInvalidRequest}
	case newest > p.latest:
		return &RequestError{CodeInFuture}
	}
	return nil
}
