package middleware

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
)

func TestExecutorRejectsUnregisteredInstance(t *testing.T) {
	root := t.TempDir()
	exec := NewExecutor("", []Instance{{Kind: "postgres", InstancePath: filepath.Join(root, "orders-pg")}})
	result := exec.Execute(context.Background(), Request{
		ID: testOperationID, Project: 50, Action: "backup", Kind: "postgres", Mode: "logical",
		InstancePath: filepath.Join(root, "other-pg"), ArchivePath: filepath.Join(root, "backup", "x"),
		Deadline: "2026-12-01T11:00:00Z",
	})
	if result.Status != "failed" || result.Output != "instance is not registered on this node" {
		t.Fatalf("unexpected rejection %+v", result)
	}
}

func TestExecutorBackupReadsManifestAndRestoreUsesEvidenceFile(t *testing.T) {
	root := t.TempDir()
	tools := filepath.Join(root, "tools")
	if err := os.Mkdir(tools, 0700); err != nil {
		t.Fatal(err)
	}
	script := `#!/usr/bin/env python3
import json, pathlib, sys
cmd, directory = sys.argv[1], pathlib.Path(sys.argv[2])
if cmd == "backup":
    dest = pathlib.Path(sys.argv[3])
    dest.mkdir(parents=True, exist_ok=True)
    (dest / "manifest.json").write_text(json.dumps({"sha256": "a"*64, "bytes": 2048}))
elif cmd == "restore-new":
    pathlib.Path(directory).mkdir(parents=True, exist_ok=True)
    (pathlib.Path(directory) / "restore-evidence.json").write_text(json.dumps({
        "sourceWritable": True, "sourceOrders": [301, 302], "restoredOrders": [301],
        "excludedOrders": [302], "pointName": "after_payment", "replayedLsn": "0/40071E0"
    }))
`
	for _, name := range []string{"instance.py", "postgres_pitr.py"} {
		path := filepath.Join(tools, name)
		if err := os.WriteFile(path, []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	instance := filepath.Join(root, "orders-pg")
	archive := filepath.Join(root, "archive")
	target := filepath.Join(root, "verify")
	if err := os.Mkdir(instance, 0700); err != nil {
		t.Fatal(err)
	}
	exec := NewExecutor(tools, []Instance{{Kind: "postgres", InstancePath: instance}})
	backup := exec.Execute(context.Background(), Request{
		ID: testOperationID, Project: 50, Action: "backup", Kind: "postgres", Mode: "logical",
		InstancePath: instance, ArchivePath: archive, Deadline: "2026-12-01T11:00:00Z",
	})
	if backup.Status != "succeeded" {
		t.Fatalf("backup failed: %+v", backup)
	}
	var evidence map[string]any
	if err := json.Unmarshal(backup.Evidence, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence["bytes"] != float64(2048) {
		t.Fatalf("backup evidence = %v", evidence)
	}
	if _, present := evidence["productImage"]; present {
		t.Fatalf("old manifest must not invent an image: %v", evidence)
	}
	restore := exec.Execute(context.Background(), Request{
		ID: "8aff7ee7-b9b1-44b0-89a3-a4e4a1a080cc", Project: 50, Action: "restore", Kind: "postgres", Mode: "logical",
		InstancePath: instance, ArchivePath: archive, TargetPath: target, Deadline: "2026-12-01T11:00:00Z",
	})
	if restore.Status != "succeeded" {
		t.Fatalf("restore failed: %+v", restore)
	}
	if err := json.Unmarshal(restore.Evidence, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence["sourceWritable"] != true {
		t.Fatalf("restore evidence = %v", evidence)
	}
}

func TestExecutorBackupCopiesTheManifestImage(t *testing.T) {
	root := t.TempDir()
	tools := filepath.Join(root, "tools")
	if err := os.Mkdir(tools, 0700); err != nil {
		t.Fatal(err)
	}
	script := `#!/usr/bin/env python3
import json, pathlib, sys
dest = pathlib.Path(sys.argv[3])
dest.mkdir(parents=True, exist_ok=True)
(dest / "manifest.json").write_text(json.dumps({
    "sha256": "b"*64, "bytes": 11, "image": "postgres:18.6-alpine3.23"}))
`
	for _, name := range []string{"instance.py", "postgres_pitr.py"} {
		if err := os.WriteFile(filepath.Join(tools, name), []byte(script), 0700); err != nil {
			t.Fatal(err)
		}
	}
	instance := filepath.Join(root, "orders-pg")
	archive := filepath.Join(root, "archive")
	if err := os.Mkdir(instance, 0700); err != nil {
		t.Fatal(err)
	}
	compose := `{"services":{"service":{"ports":[
		{"target":15672,"published":"15672","host_ip":"127.0.0.1"},
		{"target":5432,"published":"5432","host_ip":"10.8.0.4"}]}}}`
	if err := os.WriteFile(filepath.Join(instance, "compose.json"), []byte(compose), 0600); err != nil {
		t.Fatal(err)
	}
	exec := NewExecutor(tools, []Instance{{Kind: "postgres", InstancePath: instance}})
	backup := exec.Execute(context.Background(), Request{
		ID: testOperationID, Project: 50, Action: "backup", Kind: "postgres", Mode: "logical",
		InstancePath: instance, ArchivePath: archive, Deadline: "2026-12-01T11:00:00Z",
	})
	if backup.Status != "succeeded" {
		t.Fatalf("backup failed: %+v", backup)
	}
	var evidence map[string]any
	if err := json.Unmarshal(backup.Evidence, &evidence); err != nil {
		t.Fatal(err)
	}
	if evidence["productImage"] != "postgres:18.6-alpine3.23" || evidence["bytes"] != float64(11) {
		t.Fatalf("backup evidence = %v", evidence)
	}
	if evidence["listenHost"] != "10.8.0.4" || evidence["listenPort"] != float64(5432) {
		t.Fatalf("listen evidence = %v", evidence)
	}
}

func TestListenFromComposeAcceptsHostnameAndRejectsPublicAddress(t *testing.T) {
	root := t.TempDir()
	compose := `{"services":{"service":{"ports":[
		{"target":5432,"published":"15432","host_ip":"8.8.8.8"},
		{"target":6379,"published":"16379","host_ip":"orders-db.internal"}]}}}`
	if err := os.WriteFile(filepath.Join(root, "compose.json"), []byte(compose), 0600); err != nil {
		t.Fatal(err)
	}
	host, port, ok := listenFromCompose(root)
	if !ok || host != "orders-db.internal" || port != 16379 {
		t.Fatalf("hostname listen = %q %d %v", host, port, ok)
	}
	public := t.TempDir()
	compose = `{"services":{"service":{"ports":[
		{"target":5432,"published":"15432","host_ip":"8.8.8.8"}]}}}`
	if err := os.WriteFile(filepath.Join(public, "compose.json"), []byte(compose), 0600); err != nil {
		t.Fatal(err)
	}
	if host, port, ok := listenFromCompose(public); ok {
		t.Fatalf("public listen should be skipped: %q %d", host, port)
	}
}
