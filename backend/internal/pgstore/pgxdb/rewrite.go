package pgxdb

import (
	"strconv"
	"strings"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// rewrite turns :name into $n, leaving quoted text and "--" comments alone. Every placeholder
// needs an argument and every argument a placeholder, as a mismatch is a programming error.
func rewrite(sql string, args db.Args) (string, []any, error) {
	var out strings.Builder
	var values []any
	position := map[string]int{}
	bad := db.NewError("BadParameters", "", false, nil)
	for i := 0; i < len(sql); {
		c := sql[i]
		end := i + 1
		switch {
		case c == '\'' || c == '"':
			if n := strings.IndexByte(sql[i+1:], c); n >= 0 {
				end = i + n + 2
			}
		case c == '-' && strings.HasPrefix(sql[i:], "--"):
			if n := strings.IndexByte(sql[i:], '\n'); n >= 0 {
				end = i + n
			} else {
				end = len(sql)
			}
		case c == ':' && i+1 < len(sql) && isLetter(sql[i+1]):
			for end < len(sql) && (isLetter(sql[end]) || sql[end] == '_' || '0' <= sql[end] && sql[end] <= '9') {
				end++
			}
			name := sql[i+1 : end]
			n, seen := position[name]
			if !seen {
				value, ok := args[name]
				if !ok {
					return "", nil, bad
				}
				values = append(values, value)
				n = len(values)
				position[name] = n
			}
			out.WriteString("$" + strconv.Itoa(n))
			i = end
			continue
		}
		out.WriteString(sql[i:end])
		i = end
	}
	if len(position) != len(args) {
		return "", nil, bad
	}
	return out.String(), values, nil
}

func isLetter(c byte) bool { return 'a' <= c && c <= 'z' || 'A' <= c && c <= 'Z' }
