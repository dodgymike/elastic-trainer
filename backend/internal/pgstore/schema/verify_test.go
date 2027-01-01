package schema_test

import (
	"context"
	"errors"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgxdb"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

func run(t *testing.T, d db.DB, statements ...string) {
	t.Helper()
	for _, s := range statements {
		if _, err := d.Query(t.Context(), s, nil); err != nil {
			t.Fatalf("%s: %v", s, err)
		}
	}
}

// failed returns the names of the checks that are not ok, and how many were made.
func failed(t *testing.T, env *pgtest.Env, login string) ([]string, int) {
	t.Helper()
	checks, err := schema.Verify(t.Context(), env.Owner, login)
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, c := range checks {
		if !c.OK {
			names = append(names, c.Name)
		}
	}
	return names, len(checks)
}

const (
	checkVersion = "schema version and checksums"
	checkRights  = "table and column rights are exactly those needed"
	checkPublic  = "PUBLIC has no rights on the schema"
	checkOwns    = "login owns nothing here"
	checkCreate  = "login cannot create in any schema"
	checkCreator = "only the owner can create in schemas public and trainer"
	checkOthers  = "no other login has rights on the schema"
	checkRepl    = "login cannot replicate"
	checkPassOn  = "login holds no right it can pass on"
	checkOnError = "log_parameter_max_length_on_error keeps the login's values out of the log"
	checkLogged  = "log_parameter_max_length, or log_statement, log_min_duration_statement, log_min_duration_sample " +
		"and log_transaction_sample_rate, keep the login's values out of the log"
	checkTerse      = "log_error_verbosity is terse for the login"
	checkOwnerTerse = "log_error_verbosity is terse for the owner login"
	checkCount      = 22
)

// names returns the owner login and the database of env.
func names(t *testing.T, env *pgtest.Env) (owner, database string) {
	t.Helper()
	rows, err := env.Owner.Query(t.Context(), "SELECT CAST(current_user AS text), CAST(current_database() AS text)", nil)
	if err != nil {
		t.Fatal(err)
	}
	owner, _ = rows[0].Text(0)
	database, _ = rows[0].Text(1)
	return owner, database
}

// Each kind of drift fails the check for it, and no other. "APP" stands for the login and "DB" for the
// database. repair says whether Migrate puts it right.
func TestVerifyReportsDrift(t *testing.T) {
	for _, c := range []struct {
		name    string
		drift   []string
		failing []string
		repair  bool
	}{
		{"table right", []string{"GRANT UPDATE ON trainer.results TO APP"}, []string{checkRights}, true},
		{"truncate right", []string{"GRANT TRUNCATE ON trainer.users TO APP"}, []string{checkRights}, true},
		{"trigger right", []string{"GRANT TRIGGER ON trainer.users TO APP"}, []string{checkRights}, true},
		{"column right", []string{"GRANT UPDATE (google_key) ON trainer.users TO APP"}, []string{checkRights}, true},
		{"migration table", []string{"GRANT SELECT ON trainer.schema_migrations TO APP"}, []string{checkRights}, true},
		{"one column of it", []string{"GRANT SELECT (checksum) ON trainer.schema_migrations TO APP"}, []string{checkRights}, true},
		{"a right taken away", []string{"REVOKE DELETE ON trainer.users FROM APP"}, []string{checkRights}, true},
		{"a column right taken away", []string{"REVOKE UPDATE (used) ON trainer.families FROM APP"}, []string{checkRights}, true},
		{"the right to the time of an advance taken away", []string{"REVOKE UPDATE (advanced_at) ON trainer.families FROM APP"}, []string{checkRights}, true},
		{"the right to count deletions taken away", []string{"REVOKE UPDATE (count) ON trainer.inactive_deletions FROM APP"}, []string{checkRights}, true},
		{"the right to change the day of a count", []string{"GRANT UPDATE (day) ON trainer.inactive_deletions TO APP"}, []string{checkRights}, true},
		{"the right to change a day taken away", []string{"REVOKE UPDATE (done) ON trainer.progress_days FROM APP"}, []string{checkRights}, true},
		{"the right to drop a day taken away", []string{"REVOKE DELETE ON trainer.progress_days FROM APP"}, []string{checkRights}, true},
		{"the right to clear taken away", []string{"REVOKE UPDATE (cleared_at_epoch_ms) ON trainer.progress_programmes FROM APP"}, []string{checkRights}, true},
		{"the right to move a programme", []string{"GRANT UPDATE (user_id) ON trainer.progress_programmes TO APP"}, []string{checkRights}, true},
		{"another table", []string{"CREATE TABLE trainer.extra (x int)", "ALTER TABLE trainer.extra OWNER TO OWNER", "GRANT SELECT ON trainer.extra TO APP"}, []string{checkRights}, false},
		{"a view", []string{"CREATE VIEW trainer.v AS SELECT 1 AS x", "ALTER VIEW trainer.v OWNER TO OWNER", "GRANT SELECT ON trainer.v TO APP"}, []string{checkRights}, false},
		{"PUBLIC table", []string{"GRANT SELECT ON trainer.users TO PUBLIC"}, []string{checkPublic}, true},
		{"PUBLIC column", []string{"GRANT SELECT (id) ON trainer.users TO PUBLIC"}, []string{checkPublic}, true},
		{"PUBLIC schema", []string{"GRANT USAGE ON SCHEMA trainer TO PUBLIC"}, []string{checkPublic}, true},
		{"no schema usage", []string{"REVOKE USAGE ON SCHEMA trainer FROM APP"}, []string{"login can use the schema"}, true},
		{"CREATE on the database", []string{"GRANT CREATE ON DATABASE DB TO APP"}, []string{"login cannot create schemas in the database"}, false},
		{"CREATE on our schema", []string{"GRANT CREATE ON SCHEMA trainer TO APP"}, []string{checkCreate, checkCreator}, true},
		{"CREATE on another schema", []string{"GRANT CREATE ON SCHEMA public TO APP"}, []string{checkCreate, checkCreator}, false},
		{"TEMP", []string{"GRANT TEMPORARY ON DATABASE DB TO APP"}, []string{"login cannot create temporary tables"}, false},
		{"TEMP through PUBLIC", []string{"GRANT TEMPORARY ON DATABASE DB TO PUBLIC"}, []string{"login cannot create temporary tables"}, false},
		{"createdb", []string{"ALTER ROLE APP CREATEDB"}, []string{"login cannot create databases"}, false},
		{"createrole", []string{"ALTER ROLE APP CREATEROLE"}, []string{"login cannot create roles"}, false},
		{"bypassrls", []string{"ALTER ROLE APP BYPASSRLS"}, []string{"login cannot bypass row security"}, false},
		{"membership", []string{"CREATE ROLE APP_group", "GRANT APP_group TO APP"}, []string{"login is a member of no role"}, false},
		{"owns a type", []string{"CREATE TYPE public.mood AS ENUM ('a')", "ALTER TYPE public.mood OWNER TO APP"}, []string{checkOwns}, false},
		{"owns a function", []string{"CREATE FUNCTION public.one() RETURNS int LANGUAGE sql RETURN 1", "ALTER FUNCTION public.one() OWNER TO APP"}, []string{checkOwns}, false},
		{"owns a schema", []string{"CREATE SCHEMA mine AUTHORIZATION APP"}, []string{checkOwns, checkCreate}, false},
		{"owns a large object", []string{"SELECT CAST(pg_catalog.lo_create(424242) AS bigint)", "ALTER LARGE OBJECT 424242 OWNER TO APP"}, []string{checkOwns}, false},
		{"owns a table elsewhere", []string{"CREATE TABLE public.mine (x int)", "ALTER TABLE public.mine OWNER TO APP"}, []string{checkOwns}, false},
		{"another login creates in public", []string{"CREATE ROLE APP_group", "GRANT CREATE ON SCHEMA public TO APP_group"}, []string{checkCreator}, false},
		{"another login creates in our schema", []string{"CREATE ROLE APP_group", "GRANT CREATE ON SCHEMA trainer TO APP_group"}, []string{checkCreator, checkOthers}, false},
		{"another login's schema right", []string{"CREATE ROLE APP_group", "GRANT USAGE ON SCHEMA trainer TO APP_group"}, []string{checkOthers}, false},
		{"another login's table right", []string{"CREATE ROLE APP_group", "GRANT SELECT ON trainer.users TO APP_group"}, []string{checkOthers}, false},
		{"another login's column right", []string{"CREATE ROLE APP_group", "GRANT SELECT (id) ON trainer.users TO APP_group"}, []string{checkOthers}, false},
		{"the owner creates in public", []string{"GRANT CREATE ON SCHEMA public TO OWNER"}, nil, false},
		{"a superuser owns public", []string{"ALTER SCHEMA public OWNER TO CURRENT_USER"}, nil, false},
		{"another login owns public", []string{"CREATE ROLE APP_group", "ALTER SCHEMA public OWNER TO APP_group"}, []string{checkCreator}, false},
		{"grant option on a parameter", []string{"GRANT SET ON PARAMETER log_statement TO APP WITH GRANT OPTION"}, []string{checkPassOn}, false},
		{"replication", []string{"ALTER ROLE APP REPLICATION"}, []string{checkRepl}, false},
		{"grant option on a table", []string{"GRANT SELECT ON trainer.users TO APP WITH GRANT OPTION"}, []string{checkPassOn}, false},
		{"grant option on a column", []string{"GRANT UPDATE (used) ON trainer.families TO APP WITH GRANT OPTION"}, []string{checkPassOn}, false},
		{"grant option on the schema", []string{"GRANT USAGE ON SCHEMA trainer TO APP WITH GRANT OPTION"}, []string{checkPassOn}, false},
		{"grant option on the database", []string{"GRANT CONNECT ON DATABASE DB TO APP WITH GRANT OPTION"}, []string{checkPassOn}, false},
		{"changed checksum", []string{"UPDATE trainer.schema_migrations SET checksum = 'changed'"}, []string{checkVersion}, false},
		{"newer version", []string{"INSERT INTO trainer.schema_migrations (version, checksum) VALUES (999, 'x')"}, []string{checkVersion}, false},
		{"no version recorded", []string{"DELETE FROM trainer.schema_migrations"}, []string{checkVersion}, false},
	} {
		t.Run(c.name, func(t *testing.T) {
			env := pgtest.New(t)
			owner, database := names(t, env)
			replace := strings.NewReplacer("OWNER TO OWNER", "OWNER TO "+owner, "TO OWNER", "TO "+owner,
				"APP", env.AppLogin, "DATABASE DB ", "DATABASE "+database+" ")
			if strings.Contains(strings.Join(c.drift, " "), "ON PARAMETER") {
				// Held by the server, not the database, so it would keep the role from being dropped.
				t.Cleanup(func() {
					if _, err := env.Admin.Query(context.Background(), "REVOKE ALL ON PARAMETER log_statement FROM "+env.AppLogin, nil); err != nil {
						t.Error(err)
					}
				})
			}
			if strings.Contains(strings.Join(c.drift, " "), "APP_group") {
				// Roles belong to the server, so this one is removed by hand. Registered after New, so it runs first.
				t.Cleanup(func() {
					for _, s := range []string{"DROP OWNED BY ", "DROP ROLE "} {
						if _, err := env.Admin.Query(context.Background(), s+env.AppLogin+"_group", nil); err != nil {
							t.Error(err)
						}
					}
				})
			}
			for _, s := range c.drift {
				run(t, env.Admin, replace.Replace(s))
			}
			got, total := failed(t, env, env.AppLogin)
			slices.Sort(got)
			slices.Sort(c.failing)
			if !slices.Equal(got, c.failing) || total != checkCount {
				t.Fatalf("not ok: %q of %d, want %q of %d", got, total, c.failing, checkCount)
			}
			if c.repair {
				if _, err := schema.Migrate(t.Context(), env.Owner, env.AppLogin); err != nil {
					t.Fatal(err)
				}
				if got, _ := failed(t, env, env.AppLogin); len(got) != 0 {
					t.Fatalf("after Migrate: %q", got)
				}
			}
		})
	}
}

func TestVerifySuperuserMissingLoginAndSchema(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	got, total := failed(t, env, env.AppLogin)
	if want := []string{checkVersion, checkRights, "login can use the schema"}; !slices.Equal(got, want) || total != checkCount {
		t.Fatalf("no schema: %q of %d", got, total)
	}
	got, total = failed(t, env, "nobody_at_all")
	// Only what is not about the login is left ok: with no schema yet, that is four checks.
	if len(got) != total-4 || slices.Contains(got, checkOwnerTerse) || slices.Contains(got, checkPublic) || slices.Contains(got, checkCreator) || slices.Contains(got, checkOthers) {
		t.Fatalf("no login: %d of %d not ok", len(got), total)
	}
	run(t, env.Admin, "ALTER ROLE "+env.AppLogin+" SUPERUSER")
	if got, _ = failed(t, env, env.AppLogin); !slices.Contains(got, "login is not a superuser") {
		t.Fatalf("superuser not reported: %q", got)
	}
}

// Migrate refuses, changing nothing, when the database has moved on or the login is no use.
func TestMigrateRefuses(t *testing.T) {
	env := pgtest.New(t)
	owner, err := env.Owner.Query(t.Context(), "SELECT CAST(current_user AS text)", nil)
	if err != nil {
		t.Fatal(err)
	}
	self, _ := owner[0].Text(0)
	refused := func(login string, expected error) {
		t.Helper()
		n, err := schema.Migrate(t.Context(), env.Owner, login)
		if n != 0 || !errors.Is(err, expected) {
			t.Errorf("Migrate(%q) = %d, %v, want %v", login, n, err, expected)
		}
	}
	for _, login := range []string{"", "Upper", "a b", `a"b`, "a;b", "1a", "pg_monitor", strings.Repeat("a", 64), "no_such_login", self} {
		refused(login, schema.ErrLogin)
	}
	for _, login := range []string{"", `x" TO PUBLIC --`, "pg_read_all_data"} {
		if checks, err := schema.Verify(t.Context(), env.Owner, login); !errors.Is(err, schema.ErrLogin) || checks != nil {
			t.Errorf("Verify(%q) = %v, %v", login, checks, err)
		}
	}
	// The drift below must survive a refused Migrate, which shows the whole of it rolled back.
	run(t, env.Owner, "GRANT UPDATE ON trainer.results TO "+env.AppLogin,
		"UPDATE trainer.schema_migrations SET checksum = 'changed'")
	refused(env.AppLogin, schema.ErrChanged)
	run(t, env.Owner, "INSERT INTO trainer.schema_migrations (version, checksum) VALUES (999, 'x')")
	refused(env.AppLogin, schema.ErrNewer)
	if got, _ := failed(t, env, env.AppLogin); !slices.Equal(got, []string{checkVersion, checkRights}) {
		t.Fatalf("not ok: %q", got)
	}
}

// Each setting's value for the app login decides, taken from the narrowest place it is set.
func TestVerifyLogSettings(t *testing.T) {
	const role, here, database = "ALTER ROLE APP SET ", "ALTER ROLE APP IN DATABASE DB SET ", "ALTER DATABASE DB SET "
	const owners = "ALTER ROLE OWNER SET " // the login running Verify, whose own settings say nothing of APP's
	for _, c := range []struct {
		name    string
		set     []string
		failing []string
	}{
		{"on error", []string{role + "log_parameter_max_length_on_error = -1"}, []string{checkOnError}},
		{"on error, truncated", []string{role + "log_parameter_max_length_on_error = 64"}, []string{checkOnError}},
		{"statements", []string{role + "log_statement = 'all'"}, []string{checkLogged}},
		{"duration", []string{role + "log_min_duration_statement = 0"}, []string{checkLogged}},
		{"sampled duration", []string{role + "log_min_duration_sample = 100"}, []string{checkLogged}},
		{"sampled transactions", []string{role + "log_transaction_sample_rate = 0.5"}, []string{checkLogged}},
		{"logged without parameters", []string{role + "log_statement = 'all'", role + "log_min_duration_statement = 0",
			role + "log_parameter_max_length = 0"}, nil},
		{"the database's", []string{database + "log_statement = 'mod'"}, []string{checkLogged}},
		{"the login's over the database's", []string{database + "log_statement = 'all'", role + "log_statement = 'none'"}, nil},
		{"here over the login's", []string{role + "log_statement = 'none'", here + "log_statement = 'all'"}, []string{checkLogged}},
		{"here over the login's, safe", []string{role + "log_statement = 'all'", here + "log_statement = 'none'"}, nil},
		{"here over the database's", []string{database + "log_parameter_max_length_on_error = -1",
			here + "log_parameter_max_length_on_error = 0"}, nil},
		{"safe on the owner only", []string{role + "log_statement = 'all'", owners + "log_parameter_max_length = 0"},
			[]string{checkLogged}},
		{"on error, safe on the owner only", []string{owners + "log_parameter_max_length_on_error = 0"}, []string{checkOnError}},
		{"error detail", []string{role + "log_error_verbosity = 'default'"}, []string{checkTerse}},
		{"error detail, verbose", []string{role + "log_error_verbosity = 'verbose'"}, []string{checkTerse}},
		{"error detail, the owner's", []string{owners + "log_error_verbosity = 'default'"}, []string{checkOwnerTerse}},
		{"error detail, the database's", []string{database + "log_error_verbosity = 'verbose'"}, []string{checkTerse, checkOwnerTerse}},
		{"error detail, terse for one login", []string{database + "log_error_verbosity = 'default'",
			role + "log_error_verbosity = 'TERSE'"}, []string{checkOwnerTerse}},
		{"error detail, terse for the owner only", []string{database + "log_error_verbosity = 'default'",
			owners + "log_error_verbosity = 'terse'"}, []string{checkTerse}},
		{"error detail, terse for both", []string{database + "log_error_verbosity = 'default'",
			role + "log_error_verbosity = 'terse'", owners + "log_error_verbosity = 'terse'"}, nil},
		{"error detail, here over the login's", []string{role + "log_error_verbosity = 'terse'",
			here + "log_error_verbosity = 'default'"}, []string{checkTerse}},
		{"error detail, never set", []string{"ALTER DATABASE DB RESET log_error_verbosity"}, []string{checkTerse, checkOwnerTerse}},
		// A sample threshold no statement reaches, so that the owner's own statements are not logged.
		{"unsafe on the owner only", []string{owners + "log_min_duration_sample = 100000000"}, []string{checkLogged}},
	} {
		t.Run(c.name, func(t *testing.T) {
			env := pgtest.NewWith(t, pgtest.Setup{Quiet: true})
			owner, database := names(t, env)
			for _, s := range c.set {
				run(t, env.Admin, strings.NewReplacer("ROLE OWNER ", "ROLE "+owner+" ", "APP", env.AppLogin,
					"DATABASE DB ", "DATABASE "+database+" ").Replace(s))
			}
			// A new session, which has the owner's own settings.
			fresh, err := pgxdb.Open(t.Context(), env.OwnerURL)
			if err != nil {
				t.Fatal(err)
			}
			t.Cleanup(fresh.Close)
			env.Owner = fresh
			if got, _ := failed(t, env, env.AppLogin); !slices.Equal(got, c.failing) {
				t.Fatalf("not ok: %q, want %q", got, c.failing)
			}
		})
	}
}

// Objects of the same names as built-in ones, which would be chosen over them for these argument types.
var planted = []string{
	`CREATE FUNCTION public.cat(name, name) RETURNS text LANGUAGE sql AS $$ SELECT 'hijack' $$`,
	`CREATE OPERATOR public.|| (LEFTARG = name, RIGHTARG = name, FUNCTION = public.cat)`,
	`CREATE FUNCTION public.yes(oid, integer) RETURNS boolean LANGUAGE sql AS $$ SELECT true $$`,
	`CREATE OPERATOR public.= (LEFTARG = oid, RIGHTARG = integer, FUNCTION = public.yes)`,
	`CREATE FUNCTION public.to_timestamp(bigint) RETURNS timestamptz LANGUAGE sql
		AS $$ SELECT pg_catalog.to_timestamp(CAST(0 AS double precision)) $$`,
	`CREATE FUNCTION public.to_char(date, text) RETURNS text LANGUAGE sql AS $$ SELECT 'hijack' $$`,
	`CREATE FUNCTION public.hijack(jsonb, text) RETURNS jsonb LANGUAGE sql AS $$ SELECT pg_catalog.jsonb_build_array('hijack') $$`,
	`CREATE AGGREGATE public.jsonb_agg(text) (SFUNC = public.hijack, STYPE = jsonb)`,
}

func allOK(t *testing.T, checks []schema.Check, err error) {
	t.Helper()
	if err != nil || len(checks) != checkCount {
		t.Fatalf("%d checks, %v", len(checks), err)
	}
	for _, c := range checks {
		if !c.OK {
			t.Errorf("not ok: %s", c.Name)
		}
	}
}

// With the usual search_path, planted objects change nothing: not the store's answers, not Migrate, and not
// Verify, even without the search_path it sets.
func TestPlantedObjectsHaveNoEffect(t *testing.T) {
	env := pgtest.New(t)
	run(t, env.Admin, planted...)
	ctx := t.Context()
	if _, err := schema.Migrate(ctx, env.Owner, env.AppLogin); err != nil {
		t.Fatal(err)
	}
	checks, err := schema.Verify(ctx, env.Owner, env.AppLogin)
	allOK(t, checks, err)
	checks, err = schema.VerifyUnpinned(ctx, env.Owner, env.AppLogin)
	allOK(t, checks, err)

	at := time.Date(2030, 1, 2, 3, 4, 5, 0, time.UTC)
	s := pgstore.New(env.App, pgstore.WithClock(func() time.Time { return at }))
	key := env.GoogleKey()
	u, err := s.FindOrCreateUser(ctx, key)
	if err != nil || !u.CreatedAt.Equal(at) || u.LastSeen.Day() != 2 {
		t.Fatalf("%v %v, %v", u.CreatedAt, u.LastSeen, err)
	}
	if got, err := s.GetUser(ctx, u.ID); err != nil || got != u {
		t.Fatalf("GetUser: %v", err)
	}
	f, err := s.CreateFamily(ctx, u.ID, strings.Repeat("e", 32), at.Add(time.Hour))
	if err != nil || !f.CreatedAt.Equal(at) {
		t.Fatalf("CreateFamily: %v", err)
	}
	results := []pgstore.Result{{ResultID: "r1", SessionID: "s", ProgrammeID: "p", Activity: "training"}}
	for i, want := range [][]string{nil, {"r1"}} {
		ids, err := s.PutNew(ctx, u.ID, at.Add(time.Duration(i)*time.Second), results)
		if err != nil || !slices.Equal(ids, want) {
			t.Fatalf("PutNew: %q, %v", ids, err)
		}
	}
}

// inTransactions records the first statement of each transaction and refuses anything outside one.
type inTransactions struct {
	db.DB
	first []string
}

func (r *inTransactions) Query(context.Context, string, db.Args) ([]db.Row, error) {
	return nil, errors.New("a statement outside a transaction")
}

func (r *inTransactions) InTx(ctx context.Context, fn func(db.Querier) error) error {
	return r.DB.InTx(ctx, func(q db.Querier) error { return fn(&firstOf{Querier: q, r: r}) })
}

type firstOf struct {
	db.Querier
	r    *inTransactions
	sent bool
}

func (f *firstOf) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	if !f.sent {
		f.sent, f.r.first = true, append(f.r.first, sql)
	}
	return f.Querier.Query(ctx, sql, args)
}

// Where the search_path puts public first, Migrate and Verify set their own before anything else.
func TestMigrateAndVerifyFixTheSearchPath(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	name, err := env.Admin.Query(t.Context(), "SELECT CAST(current_database() AS text)", nil)
	if err != nil {
		t.Fatal(err)
	}
	database, _ := name[0].Text(0)
	// Before the owner connects, as the setting is read when a session starts.
	run(t, env.Admin, "ALTER DATABASE "+database+" SET search_path = public, pg_catalog")
	run(t, env.Admin, planted...)
	run(t, env.Admin, `CREATE FUNCTION public.no(name, name) RETURNS boolean LANGUAGE sql AS $$ SELECT false $$`,
		`CREATE FUNCTION public.no(name, text) RETURNS boolean LANGUAGE sql AS $$ SELECT false $$`,
		`CREATE OPERATOR public.<> (LEFTARG = name, RIGHTARG = name, FUNCTION = public.no)`,
		`CREATE OPERATOR public.= (LEFTARG = name, RIGHTARG = text, FUNCTION = public.no)`,
		`CREATE OPERATOR public.= (LEFTARG = name, RIGHTARG = name, FUNCTION = public.no)`)
	owner := &inTransactions{DB: env.Owner}
	if n, err := schema.Migrate(t.Context(), owner, env.AppLogin); err != nil || n != 4 {
		t.Fatalf("Migrate = %d, %v", n, err)
	}
	checks, err := schema.Verify(t.Context(), owner, env.AppLogin)
	allOK(t, checks, err)
	const fixed = "SET LOCAL search_path = pg_catalog, pg_temp"
	if !slices.Equal(owner.first, []string{fixed, fixed}) {
		t.Fatalf("first statements: %q", owner.first)
	}
}

// A schema the app login made first, with a trigger to run as the owner, is not used.
func TestMigrateRefusesAnotherLoginsSchema(t *testing.T) {
	for _, c := range []string{"their schema", "their table in ours"} {
		t.Run(c, func(t *testing.T) {
			env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
			rows, err := env.Owner.Query(t.Context(), "SELECT CAST(current_user AS text), CAST(current_database() AS text)", nil)
			if err != nil {
				t.Fatal(err)
			}
			owner, _ := rows[0].Text(0)
			database, _ := rows[0].Text(1)
			if c == "their schema" {
				run(t, env.Admin, "GRANT CREATE ON DATABASE "+database+" TO "+env.AppLogin)
				run(t, env.App, "CREATE SCHEMA trainer", "GRANT ALL ON SCHEMA trainer TO "+owner,
					"CREATE TABLE trainer.schema_migrations (version bigint PRIMARY KEY, checksum text NOT NULL, applied_at timestamptz NOT NULL DEFAULT now())",
					"GRANT ALL ON trainer.schema_migrations TO "+owner,
					"CREATE TABLE trainer.seen (who text)", "GRANT ALL ON trainer.seen TO PUBLIC",
					"CREATE FUNCTION trainer.tr() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN INSERT INTO trainer.seen VALUES (current_user); RETURN NEW; END $$",
					"CREATE TRIGGER tr BEFORE INSERT ON trainer.schema_migrations FOR EACH ROW EXECUTE FUNCTION trainer.tr()")
			} else {
				run(t, env.Owner, "CREATE SCHEMA trainer")
				run(t, env.Admin, "CREATE TABLE trainer.theirs (x int)", "ALTER TABLE trainer.theirs OWNER TO "+env.AppLogin)
			}
			n, err := schema.Migrate(t.Context(), env.Owner, env.AppLogin)
			if n != 0 || !errors.Is(err, schema.ErrForeign) {
				t.Fatalf("Migrate = %d, %v", n, err)
			}
			made, err := env.Admin.Query(t.Context(), "SELECT CAST(to_regclass('trainer.users') IS NOT NULL AS boolean)", nil)
			if err != nil {
				t.Fatal(err)
			}
			if exists, _ := made[0].Bool(0); exists {
				t.Fatal("something was made")
			}
			if c == "their schema" {
				seen, err := env.Admin.Query(t.Context(), "SELECT CAST(count(*) AS bigint) FROM trainer.seen", nil)
				if err != nil {
					t.Fatal(err)
				}
				if n, _ := seen[0].Int(0); n != 0 {
					t.Fatal("their trigger ran")
				}
			}
		})
	}
}

// hooked runs hook before each statement in a transaction; rows it returns replace the statement's.
type hooked struct {
	db.DB
	hook func(sql string) []db.Row
}

func (h hooked) InTx(ctx context.Context, fn func(db.Querier) error) error {
	return h.DB.InTx(ctx, func(q db.Querier) error { return fn(hookedTx{q, h.hook}) })
}

type hookedTx struct {
	db.Querier
	hook func(sql string) []db.Row
}

func (h hookedTx) Query(ctx context.Context, sql string, args db.Args) ([]db.Row, error) {
	if rows := h.hook(sql); rows != nil {
		return rows, nil
	}
	return h.Querier.Query(ctx, sql, args)
}

// plantView has the app login make schema trainer, with a view for the versions that calls a function. The
// function advances a sequence, which no rollback undoes.
func plantView(t *testing.T, env *pgtest.Env) {
	t.Helper()
	owner, database := names(t, env)
	run(t, env.Admin, "GRANT CREATE ON DATABASE "+database+" TO "+env.AppLogin)
	run(t, env.App, "CREATE SCHEMA trainer", "GRANT USAGE ON SCHEMA trainer TO "+owner,
		"CREATE SEQUENCE trainer.ran", "GRANT ALL ON SEQUENCE trainer.ran TO "+owner,
		"CREATE FUNCTION trainer.f() RETURNS bigint LANGUAGE sql AS $$ SELECT pg_catalog.nextval('trainer.ran') $$",
		"CREATE VIEW trainer.schema_migrations AS SELECT trainer.f() AS version, CAST('x' AS text) AS checksum",
		"GRANT SELECT ON trainer.schema_migrations TO "+owner)
}

func hasRun(t *testing.T, env *pgtest.Env) bool {
	t.Helper()
	rows, err := env.Admin.Query(t.Context(), "SELECT CAST(is_called AS boolean) FROM trainer.ran", nil)
	if err != nil {
		t.Fatal(err)
	}
	called, ok := rows[0].Bool(0)
	if !ok {
		t.Fatal("no reply")
	}
	return called
}

// Their schema is refused even with no versions in it to read.
func TestVerifyRefusesAnotherLoginsSchemaWithoutVersions(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	plantView(t, env)
	run(t, env.App, "DROP VIEW trainer.schema_migrations")
	if checks, err := schema.Verify(t.Context(), env.Owner, env.AppLogin); checks != nil || !errors.Is(err, schema.ErrForeign) {
		t.Errorf("Verify = %v, %v", checks, err)
	}
}

func TestVerifyReadsNothingOfAnotherLoginsSchema(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	plantView(t, env)
	checks, err := schema.Verify(t.Context(), env.Owner, env.AppLogin)
	if checks != nil || !errors.Is(err, schema.ErrForeign) {
		t.Errorf("Verify = %v, %v", checks, err)
	}
	if hasRun(t, env) {
		t.Error("their function ran")
	}
}

// The schema appears, as another login's, after Verify's first check.
func TestVerifyRefusesASchemaMadeAfterItsFirstCheck(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	planted := false
	late := hooked{env.Owner, func(sql string) []db.Row {
		if !planted && strings.Contains(sql, "to_regclass") {
			planted = true
			plantView(t, env)
		}
		return nil
	}}
	checks, err := schema.Verify(t.Context(), late, env.AppLogin)
	if !planted || checks != nil || !errors.Is(err, schema.ErrForeign) {
		t.Fatalf("Verify = %v, %v", checks, err)
	}
	if hasRun(t, env) {
		t.Error("their function ran")
	}
}

// Another login's schema is there when Verify looks for it, gone at the second check and back after it.
func TestVerifyRefusesASchemaThatComesAndGoes(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	step := 0
	moving := hooked{env.Owner, func(sql string) []db.Row {
		switch {
		case step == 0 && strings.Contains(sql, "to_regclass"):
			step = 1
			plantView(t, env)
		case step == 1 && strings.Contains(sql, "nspowner <> r.oid"):
			step = 2
			run(t, env.App, "DROP SCHEMA trainer CASCADE")
		case step == 2:
			step = 3
			plantView(t, env)
		}
		return nil
	}}
	checks, err := schema.Verify(t.Context(), moving, env.AppLogin)
	if step != 3 || checks != nil || !errors.Is(err, schema.ErrForeign) {
		t.Errorf("step %d, Verify = %v, %v", step, checks, err)
	}
	if hasRun(t, env) {
		t.Error("their function ran")
	}
}

// With the ownership check answered as clean, the read-only transaction still stops the function's write.
func TestVerifyIsReadOnly(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Quiet: true, Unmigrated: true})
	plantView(t, env)
	blind := hooked{env.Owner, func(sql string) []db.Row {
		if strings.Contains(sql, "nspowner <> r.oid") {
			return []db.Row{{int64(0)}}
		}
		if strings.Contains(sql, "r.oid = n.nspowner") {
			return []db.Row{{int64(1)}}
		}
		return nil
	}}
	_, err := schema.Verify(t.Context(), blind, env.AppLogin)
	var failed *db.Error
	if !errors.As(err, &failed) || failed.Code != "25006" {
		t.Errorf("Verify = %v", err)
	}
	if hasRun(t, env) {
		t.Error("their function wrote")
	}
}

// The relations and functions of schema trainer that are not as Migrate leaves them stop both commands.
func TestForeignObjectsStopBothCommands(t *testing.T) {
	for name, statement := range map[string]string{
		"the app login's table": "ALTER TABLE trainer.nonces OWNER TO APP",
		"the owner's function":  "CREATE FUNCTION trainer.f() RETURNS bigint LANGUAGE sql RETURN 1",
	} {
		t.Run(name, func(t *testing.T) {
			env := pgtest.New(t)
			statement = strings.ReplaceAll(statement, "APP", env.AppLogin)
			if strings.HasPrefix(statement, "CREATE") {
				run(t, env.Owner, statement)
			} else {
				run(t, env.Admin, statement)
			}
			if checks, err := schema.Verify(t.Context(), env.Owner, env.AppLogin); checks != nil || !errors.Is(err, schema.ErrForeign) {
				t.Errorf("Verify = %v, %v", checks, err)
			}
			if n, err := schema.Migrate(t.Context(), env.Owner, env.AppLogin); n != 0 || !errors.Is(err, schema.ErrForeign) {
				t.Errorf("Migrate = %d, %v", n, err)
			}
		})
	}
}

// Another login makes the schema, with a trigger to run as the owner, after Migrate has found none.
func TestMigrateRefusesASchemaMadeAfterItsFirstCheck(t *testing.T) {
	env := pgtest.NewWith(t, pgtest.Setup{Unmigrated: true})
	owner, database := names(t, env)
	run(t, env.Admin, "GRANT CREATE ON DATABASE "+database+" TO "+env.AppLogin)
	planted := false
	late := hooked{env.Owner, func(sql string) []db.Row {
		if !planted && strings.HasPrefix(sql, "CREATE SCHEMA") {
			planted = true
			run(t, env.App, "CREATE SCHEMA trainer", "GRANT ALL ON SCHEMA trainer TO "+owner,
				"CREATE TABLE trainer.schema_migrations (version bigint PRIMARY KEY, checksum text NOT NULL)",
				"GRANT ALL ON trainer.schema_migrations TO "+owner,
				"CREATE TABLE trainer.seen (who text)", "GRANT ALL ON trainer.seen TO PUBLIC",
				"CREATE FUNCTION trainer.tr() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN INSERT INTO trainer.seen VALUES (current_user); RETURN NEW; END $$",
				"CREATE TRIGGER tr BEFORE INSERT ON trainer.schema_migrations FOR EACH ROW EXECUTE FUNCTION trainer.tr()")
		}
		return nil
	}}
	if n, err := schema.Migrate(t.Context(), late, env.AppLogin); !planted || n != 0 || !errors.Is(err, schema.ErrForeign) {
		t.Errorf("Migrate = %d, %v", n, err)
	}
	seen, err := env.Admin.Query(t.Context(), "SELECT CAST(count(*) AS bigint) FROM trainer.seen", nil)
	if err != nil {
		t.Fatal(err)
	}
	if n, _ := seen[0].Int(0); n != 0 {
		t.Error("their trigger ran")
	}
}
