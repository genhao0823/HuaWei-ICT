package middleware

import (
	"context"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func TestExecutorAuthCheckRejectsUnregisteredInstance(t *testing.T) {
	root := t.TempDir()
	registered := filepath.Join(root, "orders-pg")
	if err := os.Mkdir(registered, 0700); err != nil {
		t.Fatal(err)
	}
	exec := NewExecutor("", []Instance{{Kind: "postgres", InstancePath: registered}})
	req := AuthRequest{ID: testOperationID, Project: 50, Kind: "postgres",
		InstancePath: filepath.Join(root, "other-pg"),
		Deadline:     time.Now().UTC().Add(time.Minute).Format(time.RFC3339)}
	result := exec.AuthCheck(context.Background(), req)
	if result.Authenticated || result.Detail != "instance is not registered on this node" {
		t.Fatalf("unexpected rejection %+v", result)
	}
}

func TestExecutorAuthCheckRunsInstanceTool(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("executor invokes python3 from PATH; covered on CI Linux")
	}
	root := t.TempDir()
	tools := filepath.Join(root, "tools")
	if err := os.Mkdir(tools, 0700); err != nil {
		t.Fatal(err)
	}
	script := `#!/usr/bin/env python3
import pathlib, sys
assert sys.argv[1] == "auth-check", sys.argv
marker = pathlib.Path(sys.argv[2]) / "auth-ok"
if marker.exists():
    raise SystemExit(0)
print("应用账号认证失败", file=sys.stderr)
raise SystemExit(1)
`
	for _, name := range []string{"instance.py", "postgres_pitr.py"} {
		if err := os.WriteFile(filepath.Join(tools, name), []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	instance := filepath.Join(root, "orders-pg")
	if err := os.Mkdir(instance, 0700); err != nil {
		t.Fatal(err)
	}
	exec := NewExecutor(tools, []Instance{{Kind: "postgres", InstancePath: instance}})
	req := AuthRequest{ID: testOperationID, Project: 50, Kind: "postgres", InstancePath: instance,
		Deadline: time.Now().UTC().Add(time.Minute).Format(time.RFC3339)}
	failed := exec.AuthCheck(context.Background(), req)
	if failed.Authenticated || failed.Detail == "" {
		t.Fatalf("failed auth = %+v", failed)
	}
	if err := os.WriteFile(filepath.Join(instance, "auth-ok"), []byte("ok"), 0600); err != nil {
		t.Fatal(err)
	}
	success := exec.AuthCheck(context.Background(), req)
	if !success.Authenticated || success.Detail != "" {
		t.Fatalf("successful auth = %+v", success)
	}
}
