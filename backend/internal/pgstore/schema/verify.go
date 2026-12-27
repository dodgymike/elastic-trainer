package schema

import (
	"context"
	"slices"
	"strconv"
	"strings"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/db"
)

// Check is one thing Verify looked at.
type Check struct {
	Name string
	OK   bool
}

const (
	// Run second in Verify, so that nothing it reads can write.
	sqlReadOnly = `SET LOCAL transaction_read_only = on`

	sqlHasVersions = `SELECT CAST(pg_catalog.to_regclass('trainer.schema_migrations') IS NOT NULL AS boolean)`

	sqlRole = `SELECT CAST(NOT r.rolsuper AS boolean), CAST(NOT r.rolcreatedb AS boolean),
    CAST(NOT r.rolcreaterole AS boolean), CAST(NOT r.rolbypassrls AS boolean),
    CAST(NOT EXISTS (SELECT 1 FROM pg_catalog.pg_auth_members m WHERE m.member = r.oid) AS boolean),
    CAST(NOT EXISTS (SELECT 1 FROM pg_catalog.pg_database d WHERE d.datdba = r.oid AND d.datname = pg_catalog.current_database())
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspowner = r.oid)
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_class c WHERE c.relowner = r.oid)
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_proc p WHERE p.proowner = r.oid)
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_type t WHERE t.typowner = r.oid)
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_largeobject_metadata l WHERE l.lomowner = r.oid) AS boolean),
    CAST(NOT pg_catalog.has_database_privilege(r.oid, pg_catalog.current_database(), 'CREATE') AS boolean),
    CAST(NOT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE pg_catalog.has_schema_privilege(r.oid, n.oid, 'CREATE')) AS boolean),
    CAST(NOT pg_catalog.has_database_privilege(r.oid, pg_catalog.current_database(), 'TEMP') AS boolean),
    CAST(NOT r.rolreplication AS boolean),
    CAST(NOT EXISTS (SELECT 1 FROM (
        SELECT datacl AS acl FROM pg_catalog.pg_database
        UNION ALL SELECT nspacl FROM pg_catalog.pg_namespace
        UNION ALL SELECT relacl FROM pg_catalog.pg_class
        UNION ALL SELECT attacl FROM pg_catalog.pg_attribute
        UNION ALL SELECT proacl FROM pg_catalog.pg_proc
        UNION ALL SELECT typacl FROM pg_catalog.pg_type
        UNION ALL SELECT lanacl FROM pg_catalog.pg_language
        UNION ALL SELECT fdwacl FROM pg_catalog.pg_foreign_data_wrapper
        UNION ALL SELECT srvacl FROM pg_catalog.pg_foreign_server
        UNION ALL SELECT spcacl FROM pg_catalog.pg_tablespace
        UNION ALL SELECT paracl FROM pg_catalog.pg_parameter_acl
    ) o CROSS JOIN LATERAL pg_catalog.aclexplode(o.acl) x
        WHERE x.grantee = r.oid AND x.is_grantable) AS boolean)
FROM pg_catalog.pg_roles r WHERE r.rolname = CAST(:login AS text)`

	// Every effective right on a relation in our schema: a table right as "table RIGHT", and a right
	// held only on a column as "table RIGHT(column)".
	sqlRights = `SELECT CAST(CAST(c.relname AS text) || ' ' || p.name AS text)
FROM pg_catalog.pg_roles r
JOIN pg_catalog.pg_namespace n ON n.nspname = 'trainer'
JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
CROSS JOIN (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('DELETE'), ('TRUNCATE'), ('REFERENCES'), ('TRIGGER')) AS p(name)
WHERE r.rolname = CAST(:login AS text) AND pg_catalog.has_table_privilege(r.oid, c.oid, p.name)
UNION ALL
SELECT CAST(CAST(c.relname AS text) || ' ' || p.name || '(' || CAST(a.attname AS text) || ')' AS text)
FROM pg_catalog.pg_roles r
JOIN pg_catalog.pg_namespace n ON n.nspname = 'trainer'
JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid AND c.relkind IN ('r', 'p', 'v', 'm', 'f')
JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum > 0 AND NOT a.attisdropped
CROSS JOIN (VALUES ('SELECT'), ('INSERT'), ('UPDATE'), ('REFERENCES')) AS p(name)
WHERE r.rolname = CAST(:login AS text) AND pg_catalog.has_column_privilege(r.oid, c.oid, a.attnum, p.name)
    AND NOT pg_catalog.has_table_privilege(r.oid, c.oid, p.name)`

	sqlSchemaUsage = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM pg_catalog.pg_roles r
JOIN pg_catalog.pg_namespace n ON n.nspname = 'trainer'
WHERE r.rolname = CAST(:login AS text) AND pg_catalog.has_schema_privilege(r.oid, n.oid, 'USAGE')`

	// Grants to PUBLIC, which is grantee 0, on our schema, its relations and their columns.
	sqlPublicRights = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM (
    SELECT x.grantee FROM pg_catalog.pg_namespace n CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) x
    WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT x.grantee FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
    CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) x WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT x.grantee FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) x
    WHERE n.nspname = 'trainer'
) g WHERE g.grantee = CAST(0 AS oid)`

	// Rights and ownership on our schema, its relations and their columns held by any login but the one
	// running this and the app login. PUBLIC is counted apart.
	sqlOtherRights = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM (
    SELECT x.grantee FROM pg_catalog.pg_namespace n CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) x
    WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT n.nspowner FROM pg_catalog.pg_namespace n WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT x.grantee FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
    CROSS JOIN LATERAL pg_catalog.aclexplode(c.relacl) x WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT c.relowner FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
    WHERE n.nspname = 'trainer'
    UNION ALL
    SELECT x.grantee FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_class c ON c.relnamespace = n.oid
    JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid CROSS JOIN LATERAL pg_catalog.aclexplode(a.attacl) x
    WHERE n.nspname = 'trainer'
) g WHERE g.grantee <> CAST(0 AS oid) AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles r
    WHERE r.oid = g.grantee AND (r.rolname = current_user OR r.rolname = CAST(:login AS text)))`

	// CREATE on these two schemas held by anyone but the schema's owner and the login running this, and an
	// owner of public that is not that login, pg_database_owner or a superuser.
	sqlCreators = `SELECT CAST(pg_catalog.count(*) AS bigint) FROM (
    SELECT x.grantee FROM pg_catalog.pg_namespace n CROSS JOIN LATERAL pg_catalog.aclexplode(n.nspacl) x
    WHERE n.nspname IN ('public', 'trainer') AND x.privilege_type = 'CREATE' AND x.grantee <> n.nspowner
        AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_roles r WHERE r.oid = x.grantee AND r.rolname = current_user)
    UNION ALL
    SELECT n.nspowner FROM pg_catalog.pg_namespace n JOIN pg_catalog.pg_roles r ON r.oid = n.nspowner
    WHERE n.nspname = 'public' AND r.rolname <> current_user AND r.rolname <> 'pg_database_owner' AND NOT r.rolsuper
) g`

	// The value each logging setting has for the app login and for the one running this: the login's own for
	// this database, else its own, else the database's, else every login's. With none stored it is this
	// session's, unless that was set for this login or session: then it is empty, which counts as unknown.
	sqlLogging = `SELECT CAST(s.name AS text), CAST(coalesce((
    SELECT pg_catalog.split_part(i.item, '=', 2)
    FROM pg_catalog.pg_db_role_setting t CROSS JOIN LATERAL pg_catalog.unnest(t.setconfig) AS i(item)
    WHERE t.setrole IN (r.oid, CAST(0 AS oid)) AND t.setdatabase IN (d.oid, CAST(0 AS oid))
        AND pg_catalog.lower(pg_catalog.split_part(i.item, '=', 1)) = s.name
    ORDER BY t.setrole = r.oid DESC, t.setdatabase = d.oid DESC LIMIT 1
), CASE WHEN p.source IN ('user', 'database user', 'client', 'session') THEN ''
    ELSE pg_catalog.current_setting(s.name) END) AS text),
    CAST(r.rolname = CAST(:login AS text) AS boolean), CAST(r.rolname = current_user AS boolean)
FROM pg_catalog.pg_roles r
JOIN pg_catalog.pg_database d ON d.datname = pg_catalog.current_database()
CROSS JOIN (VALUES ('log_parameter_max_length_on_error'), ('log_parameter_max_length'), ('log_statement'),
    ('log_min_duration_statement'), ('log_min_duration_sample'), ('log_transaction_sample_rate'),
    ('log_error_verbosity')) AS s(name)
JOIN pg_catalog.pg_settings p ON p.name = s.name
WHERE r.rolname = CAST(:login AS text) OR r.rolname = current_user`
)

// roleChecks names the columns of sqlRole.
var roleChecks = []string{
	"login is not a superuser",
	"login cannot create databases",
	"login cannot create roles",
	"login cannot bypass row security",
	"login is a member of no role",
	"login owns nothing here",
	"login cannot create schemas in the database",
	"login cannot create in any schema",
	"login cannot create temporary tables",
	"login cannot replicate",
	"login holds no right it can pass on",
}

// Verify checks the schema version, the app login's rights and whether logging can record its values.
// It runs read only. An error means the checks could not be made; ErrForeign means schema trainer is not
// this login's alone, and nothing in it was read.
func Verify(ctx context.Context, database db.DB, appLogin string) ([]Check, error) {
	if !validLogin(appLogin) {
		return nil, ErrLogin
	}
	var checks []Check
	err := database.InTx(ctx, func(q db.Querier) error {
		if err := run(ctx, q, sqlSearchPath, sqlReadOnly); err != nil {
			return err
		}
		var err error
		checks, err = verify(ctx, q, appLogin)
		return err
	})
	if err != nil {
		return nil, err
	}
	return checks, nil
}

func verify(ctx context.Context, database db.Querier, appLogin string) ([]Check, error) {
	if err := checkForeign(ctx, database); err != nil {
		return nil, err
	}
	login := db.Args{"login": appLogin}
	wanted, err := migrations()
	if err != nil {
		return nil, err
	}

	rows, err := database.Query(ctx, sqlHasVersions, nil)
	if err != nil {
		return nil, err
	}
	current := false
	if len(rows) == 1 {
		if exists, _ := rows[0].Bool(0); exists {
			// Again: another login may have made it since the first check.
			if err := checkOwned(ctx, database); err != nil {
				return nil, err
			}
			have, err := versions(ctx, database)
			if err != nil {
				return nil, err
			}
			current = len(have) == len(wanted) && compare(wanted, have) == nil
		}
	}
	checks := []Check{{"schema version and checksums", current}}

	rows, err = database.Query(ctx, sqlRole, login)
	if err != nil {
		return nil, err
	}
	checks = append(checks, Check{"login exists", len(rows) == 1})
	for i, name := range roleChecks {
		ok := false
		if len(rows) == 1 {
			ok, _ = rows[0].Bool(i)
		}
		checks = append(checks, Check{name, ok})
	}

	rows, err = database.Query(ctx, sqlRights, login)
	if err != nil {
		return nil, err
	}
	have := make([]string, len(rows))
	for i, r := range rows {
		var ok bool
		if have[i], ok = r.Text(0); !ok {
			return nil, ErrReply
		}
	}
	var want []string
	for _, g := range appGrants {
		for _, p := range g.privileges {
			want = append(want, g.table+" "+p)
		}
	}
	slices.Sort(have)
	slices.Sort(want)
	checks = append(checks, Check{"table and column rights are exactly those needed", slices.Equal(have, want)})

	usage, err := count(ctx, database, sqlSchemaUsage, login)
	if err != nil {
		return nil, err
	}
	public, err := count(ctx, database, sqlPublicRights, nil)
	if err != nil {
		return nil, err
	}
	creators, err := count(ctx, database, sqlCreators, nil)
	if err != nil {
		return nil, err
	}
	others, err := count(ctx, database, sqlOtherRights, login)
	if err != nil {
		return nil, err
	}
	logs, err := logging(ctx, database, login)
	if err != nil {
		return nil, err
	}
	return append(checks,
		Check{"login can use the schema", usage == 1},
		Check{"PUBLIC has no rights on the schema", public == 0},
		Check{"only the owner can create in schemas public and trainer", creators == 0},
		Check{"no other login has rights on the schema", others == 0},
		Check{"log_parameter_max_length_on_error keeps the login's values out of the log", logs.onError},
		Check{"log_parameter_max_length, or log_statement, log_min_duration_statement, log_min_duration_sample " +
			"and log_transaction_sample_rate, keep the login's values out of the log", logs.statements},
		Check{"log_error_verbosity is terse for the login", logs.appTerse},
		Check{"log_error_verbosity is terse for the owner login", logs.ownerTerse}), nil
}

// logSettings says which logging settings are as they must be.
type logSettings struct {
	onError, statements  bool // a failed statement, and a logged one, leave the app login's parameters out
	appTerse, ownerTerse bool // an error's detail, which can quote a row, is left out
}

// logging reads the logging settings. A value in a form it does not know counts as one that records values.
func logging(ctx context.Context, q db.Querier, login db.Args) (logSettings, error) {
	rows, err := q.Query(ctx, sqlLogging, login)
	if err != nil {
		return logSettings{}, err
	}
	app, owner := map[string]string{}, map[string]string{}
	for _, r := range rows {
		name, ok1 := r.Text(0)
		v, ok2 := r.Text(1)
		isApp, ok3 := r.Bool(2)
		isOwner, ok4 := r.Bool(3)
		if !ok1 || !ok2 || !ok3 || !ok4 {
			return logSettings{}, ErrReply
		}
		if isApp {
			app[name] = v
		}
		if isOwner {
			owner[name] = v
		}
	}
	is := func(name string, want float64) bool {
		n, err := strconv.ParseFloat(app[name], 64)
		return err == nil && n == want
	}
	return logSettings{
		onError: is("log_parameter_max_length_on_error", 0),
		statements: is("log_parameter_max_length", 0) || strings.EqualFold(app["log_statement"], "none") &&
			is("log_min_duration_statement", -1) && is("log_min_duration_sample", -1) && is("log_transaction_sample_rate", 0),
		appTerse:   strings.EqualFold(app["log_error_verbosity"], "terse"),
		ownerTerse: strings.EqualFold(owner["log_error_verbosity"], "terse"),
	}, nil
}
