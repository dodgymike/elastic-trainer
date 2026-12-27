package schema_test

import (
	"context"
	"testing"

	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/pgtest"
	"github.com/dodgymike/elastic-trainer/backend/internal/pgstore/schema"
)

// TestMigrateTwiceThenVerify migrates an already migrated database, which the harness made.
func TestMigrateTwiceThenVerify(t *testing.T) {
	env := pgtest.New(t)
	ctx := context.Background()
	applied, err := schema.Migrate(ctx, env.Owner, env.AppLogin)
	if err != nil || applied != 0 {
		t.Fatalf("second Migrate = %d, %v", applied, err)
	}
	checks, err := schema.Verify(ctx, env.Owner, env.AppLogin)
	if err != nil {
		t.Fatal(err)
	}
	for _, c := range checks {
		if !c.OK {
			t.Errorf("not ok: %s", c.Name)
		}
	}
}
