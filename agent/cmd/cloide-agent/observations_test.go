package main

import (
	"context"
	"encoding/json"
	"io"
	"log/slog"
	"os"
	"path/filepath"
	"testing"
	"time"

	"cloide/agent/internal/config"
)

func observationTestLogger() *slog.Logger {
	return slog.New(slog.NewTextHandler(io.Discard, nil))
}

// TestStartObservationsDisabled 验证默认无清单时不启动任何后台任务。
func TestStartObservationsDisabled(t *testing.T) {
	worker, err := startObservations(context.Background(), &config.Config{}, observationTestLogger())
	if err != nil || worker != nil {
		t.Fatalf("startObservations() worker=%v err=%v, want disabled", worker, err)
	}
}

// TestStartObservationsRejectsInvalidManifest 验证配置错误在连接主链路之前 fail-fast。
func TestStartObservationsRejectsInvalidManifest(t *testing.T) {
	path := filepath.Join(t.TempDir(), "observation.json")
	if err := os.WriteFile(path, []byte(`{"targets":[]}`), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{ObservationManifest: path, ObservationIntervalSeconds: 30,
		BackendURL: "ws://127.0.0.1:18080", ServerID: 1, AgentToken: "test-agent-token"}
	worker, err := startObservations(context.Background(), cfg, observationTestLogger())
	if err == nil || worker != nil {
		t.Fatalf("startObservations() worker=%v err=%v, want manifest error", worker, err)
	}
}

// TestObservationWorkerStopsWithContext 验证取消信号能让后台任务在有界时间内退出。
func TestObservationWorkerStopsWithContext(t *testing.T) {
	dir := t.TempDir()
	logPath := filepath.Join(dir, "application.log")
	if err := os.WriteFile(logPath, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	manifestPath := filepath.Join(dir, "observation.json")
	manifest := map[string]any{"interval_seconds": 5, "targets": []any{map[string]any{
		"project_id": 1, "environment": "test", "service": "orders-api",
		"node_log": map[string]any{"log_path": logPath},
	}}}
	raw, err := json.Marshal(manifest)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(manifestPath, raw, 0o600); err != nil {
		t.Fatal(err)
	}
	cfg := &config.Config{ObservationManifest: manifestPath, ObservationIntervalSeconds: 30,
		BackendURL: "ws://127.0.0.1:18080", ServerID: 1, AgentToken: "test-agent-token"}
	t.Setenv("CLOIDE_OBSERVATION_INTERVAL_SECONDS", "")
	ctx, cancel := context.WithCancel(context.Background())
	worker, err := startObservations(ctx, cfg, observationTestLogger())
	if err != nil {
		cancel()
		t.Fatal(err)
	}
	cancel()
	// Close 在独立 goroutine 中只用于给“必须退出”的断言设置本地截止时间。
	closed := make(chan struct{})
	go func() {
		worker.Close()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(2 * time.Second):
		t.Fatal("观测后台任务未在取消后 2 秒内退出")
	}
}
