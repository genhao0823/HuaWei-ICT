package middleware

import (
	"context"
	"path/filepath"
	"testing"
	"time"
)

func TestAuthCheckEmitsAcceptedAndBoundedResult(t *testing.T) {
	var kinds []string
	var result AuthResult
	done := make(chan struct{})
	m := openTest(t, t.TempDir(), nil, func(ctx context.Context, kind string, body any) error {
		kinds = append(kinds, kind)
		if got, ok := body.(AuthResult); ok {
			result = got
			close(done)
		}
		return nil
	})
	defer m.Close()
	m.SetAuthExecutor(func(ctx context.Context, req AuthRequest) AuthResult {
		return AuthResult{CheckID: req.ID, Authenticated: false,
			Detail: "password\nrejected\tfor   " + string(make([]byte, 90)) + "orders_app"}
	})
	req := AuthRequest{ID: testOperationID, Project: 50, Kind: "postgres",
		InstancePath: filepath.Join(t.TempDir(), "orders-pg"),
		Deadline:     time.Now().UTC().Add(time.Minute).Format(time.RFC3339)}
	if err := m.AuthCheck(req); err != nil {
		t.Fatal(err)
	}
	select {
	case <-done:
	case <-time.After(2 * time.Second):
		t.Fatal("auth result not delivered")
	}
	if len(kinds) != 2 || kinds[0] != "middleware.auth_accepted" || kinds[1] != "middleware.auth_result" {
		t.Fatalf("frames = %v", kinds)
	}
	if result.Authenticated || result.CheckID != req.ID || len(result.Detail) > 64 || result.Detail == "" {
		t.Fatalf("unexpected auth result %+v", result)
	}
	if len(kinds) != 2 {
		t.Fatalf("duplicate frames = %v", kinds)
	}
}

func TestAuthCheckRejectsInvalidAndClearsSuccessDetail(t *testing.T) {
	results := make(chan AuthResult, 2)
	m := openTest(t, t.TempDir(), nil, func(ctx context.Context, kind string, body any) error {
		if got, ok := body.(AuthResult); ok {
			results <- got
		}
		return nil
	})
	defer m.Close()
	m.SetAuthExecutor(func(ctx context.Context, req AuthRequest) AuthResult {
		return AuthResult{CheckID: req.ID, Authenticated: true, Detail: "must be cleared"}
	})
	dir := t.TempDir()
	valid := AuthRequest{ID: testOperationID, Project: 50, Kind: "redis-cache",
		InstancePath: filepath.Join(dir, "orders-redis"),
		Deadline:     time.Now().UTC().Add(time.Minute).Format(time.RFC3339)}
	if err := m.AuthCheck(AuthRequest{ID: "not-a-uuid", Project: 50, Kind: "postgres", InstancePath: dir,
		Deadline: valid.Deadline}); err == nil {
		t.Fatal("invalid check ID accepted")
	}
	if err := m.AuthCheck(AuthRequest{ID: valid.ID, Project: 50, Kind: "mysql", InstancePath: valid.InstancePath,
		Deadline: valid.Deadline}); err == nil {
		t.Fatal("unsupported kind accepted")
	}
	if err := m.AuthCheck(valid); err != nil {
		t.Fatal(err)
	}
	select {
	case result := <-results:
		if !result.Authenticated || result.Detail != "" {
			t.Fatalf("unexpected success result %+v", result)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("success result not delivered")
	}
}
