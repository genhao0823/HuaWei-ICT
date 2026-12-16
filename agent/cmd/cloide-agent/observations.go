package main

import (
	"context"
	"fmt"
	"log/slog"
	"os"

	"cloide/agent/internal/config"
	"cloide/agent/internal/observation"
)

// observationWorker 让主程序能取消并等待后台观测，而不是依赖进程退出回收 goroutine。
type observationWorker struct {
	cancel context.CancelFunc
	done   chan struct{}
}

// startObservations 仅在显式配置清单时启用；清单错误与 JobManifest 一样 fail-fast。
func startObservations(ctx context.Context, cfg *config.Config, logger *slog.Logger) (*observationWorker, error) {
	if cfg.ObservationManifest == "" {
		return nil, nil
	}
	manifest, err := observation.LoadManifest(cfg.ObservationManifest)
	if err != nil {
		return nil, fmt.Errorf("load application observations: %w", err)
	}
	// 未显式设置环境变量时保留清单的 interval_seconds，显式设置时环境变量优先。
	if os.Getenv("CLOIDE_OBSERVATION_INTERVAL_SECONDS") != "" {
		manifest.IntervalSeconds = cfg.ObservationIntervalSeconds
	}
	reporter, err := observation.NewReporter(httpOrigin(cfg.BackendURL), cfg.AgentToken, cfg.ServerID, manifest, logger)
	if err != nil {
		return nil, fmt.Errorf("initialize application observations: %w", err)
	}
	workerCtx, cancel := context.WithCancel(ctx)
	worker := &observationWorker{cancel: cancel, done: make(chan struct{})}
	go func() {
		defer close(worker.done)
		defer cancel()
		logger.Info("application observations started", "targets", len(manifest.Targets), "interval_seconds", manifest.IntervalSeconds)
		reporter.Run(workerCtx)
		logger.Info("application observations stopped")
	}()
	return worker, nil
}

// Close 可重复调用，并等待文件读取或 HTTP 请求通过上下文退出。
func (w *observationWorker) Close() {
	if w == nil {
		return
	}
	w.cancel()
	<-w.done
}
