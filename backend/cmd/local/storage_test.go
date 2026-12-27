package main

// All that the end-to-end tests know about the database is in this file.

import (
	"context"
	"crypto/rand"
	"fmt"
	"io"
	"os"
	"strings"
	"testing"
	"time"

	"github.com/aws/aws-sdk-go-v2/service/dynamodb"
	"github.com/aws/aws-sdk-go-v2/service/dynamodb/types"

	"github.com/dodgymike/elastic-trainer/backend/internal/store"
)

// storage is one test's DynamoDB Local table.
type storage struct {
	t          *testing.T
	url, table string
	db         *dynamodb.Client
	store      *store.Store
}

// newStorage is new, empty storage with a service connected to it, removed after the test.
func newStorage(t *testing.T, clock func() time.Time, logs io.Writer) (*storage, *service) {
	t.Helper()
	url := os.Getenv("STORE_TEST_DYNAMODB_ENDPOINT")
	if url == "" {
		t.Skip("STORE_TEST_DYNAMODB_ENDPOINT is not set: no DynamoDB Local")
	}
	s := &storage{t: t, url: url, table: "local-test-" + rand.Text()}
	svc, err := s.connect(clock, logs)
	if err != nil {
		t.Fatal(err)
	}
	s.db, s.store = svc.db, store.New(svc.db, s.table, store.WithClock(clock))
	t.Cleanup(func() {
		if _, err := s.db.DeleteTable(context.Background(), &dynamodb.DeleteTableInput{TableName: &s.table}); err != nil {
			t.Errorf("delete table: %v", err)
		}
	})
	return s, svc
}

// connect builds a service over this storage.
func (s *storage) connect(clock func() time.Time, logs io.Writer) (*service, error) {
	return newService(s.t.Context(), s.url, s.table, clock, logs)
}

func (s *storage) revokeFamily(userID, familyID string) {
	s.t.Helper()
	if err := s.store.RevokeFamily(s.t.Context(), userID, familyID); err != nil {
		s.t.Fatal(err)
	}
}

func (s *storage) markDeleting(userID string) {
	s.t.Helper()
	if err := s.store.MarkUserDeleting(s.t.Context(), userID); err != nil {
		s.t.Fatal(err)
	}
}

// lastSeen is the day the user was last seen.
func (s *storage) lastSeen(userID string) string {
	s.t.Helper()
	u, err := s.store.GetUser(s.t.Context(), userID)
	if err != nil {
		s.t.Fatal(err)
	}
	return u.LastSeen.Format(time.DateOnly)
}

// records are texts that contents holds once users have signed in and uploaded resultID.
func (s *storage) records(resultID string, userIDs ...string) []string {
	records := []string{"GOOGLE#1.", " PROFILE ", " FAMILY#", " RATE#", "NONCE#", "RESULT#" + resultID}
	for _, id := range userIDs {
		records = append(records, "USER#"+id)
	}
	return records
}

func flatten(v types.AttributeValue) string {
	switch v := v.(type) {
	case *types.AttributeValueMemberS:
		return v.Value
	case *types.AttributeValueMemberN:
		return v.Value
	case *types.AttributeValueMemberBOOL:
		return fmt.Sprint(v.Value)
	case *types.AttributeValueMemberL:
		var parts []string
		for _, e := range v.Value {
			parts = append(parts, flatten(e))
		}
		return strings.Join(parts, " ")
	case *types.AttributeValueMemberM:
		var parts []string
		for name, e := range v.Value {
			parts = append(parts, name+" "+flatten(e))
		}
		return strings.Join(parts, " ")
	}
	// Binary and sets are not used; failing loudly keeps the privacy scan complete.
	panic(fmt.Sprintf("unscanned attribute type %T", v))
}

// contents is everything stored, one line of text per item.
func (s *storage) contents() []string {
	s.t.Helper()
	var items []string
	// A small page size, so that paging is exercised.
	pages := dynamodb.NewScanPaginator(s.db, &dynamodb.ScanInput{TableName: &s.table, ConsistentRead: new(true), Limit: new(int32(3))})
	for pages.HasMorePages() {
		page, err := pages.NextPage(s.t.Context())
		if err != nil {
			s.t.Fatal(err)
		}
		for _, item := range page.Items {
			line := flatten(item["pk"]) + " " + flatten(item["sk"])
			for name, v := range item {
				line += " " + name + "=" + flatten(v)
			}
			items = append(items, line)
		}
	}
	return items
}
