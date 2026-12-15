package jobs

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

type Execute func(context.Context, Request, func(string)) Result
type Send func(context.Context, string, any) error

// ErrLedgerCorrupt 标记账本的记录级损坏（异物文件名、单条解析或补写失败）。
// 调用方应停用作业执行器但保持 Agent 主体运行；目录级错误（锁、目录不可读）不是它的实例。
var ErrLedgerCorrupt = errors.New("job ledger corrupted")

type Manager struct {
	dir      string
	lock     *os.File
	logger   *slog.Logger
	execute  Execute
	send     Send
	timeout  time.Duration
	ctx      context.Context
	stop     context.CancelFunc
	wake     chan struct{}
	wg       sync.WaitGroup
	mu       sync.Mutex
	active   string
	cancel   context.CancelFunc
	pending  map[string]record
	unsaved  *record
	deferred *Request
	save     func(dir string, r record) error
}

func Open(ctx context.Context, base, backend string, server int64, timeout time.Duration, execute Execute, send Send, logger *slog.Logger) (*Manager, error) {
	dir := recordDirectory(base, backend, server)
	if err := os.MkdirAll(dir, 0700); err != nil {
		return nil, err
	}
	lock, err := lockLedger(dir)
	if err != nil {
		return nil, fmt.Errorf("lock node job ledger: %w", err)
	}
	child, stop := context.WithCancel(ctx)
	m := &Manager{dir: dir, lock: lock, ctx: child, stop: stop, logger: logger, execute: execute, send: send, timeout: timeout, wake: make(chan struct{}, 1), pending: make(map[string]record), save: saveRecord}
	if err = m.recover(); err != nil {
		stop()
		lock.Close()
		return nil, err
	}
	return m, nil
}

func (m *Manager) recover() error {
	entries, err := os.ReadDir(m.dir)
	if err != nil {
		return err
	}
	// 记录级损坏降级：异物文件名、单条解析失败或补写失败只停用执行器（Open 返回
	// ErrLedgerCorrupt，调用方记日志后继续运行），采集与告警不受影响；已收集的
	// pending 随降级一并作废，不从可能损坏的账本做部分重放。
	corrupt := false
	for _, entry := range entries {
		if filepath.Ext(entry.Name()) != ".json" {
			continue
		}
		id := strings.TrimSuffix(entry.Name(), ".json")
		if !jobID.MatchString(id) {
			m.logger.Error("job ledger corrupt entry skipped", "file", entry.Name())
			corrupt = true
			continue
		}
		r, err := readRecord(m.dir, id)
		if err != nil {
			m.logger.Error("job ledger corrupt record skipped", "job_id", id, "error", err)
			corrupt = true
			continue
		}
		if r.Result == nil {
			r.Result = &Result{id, "uncertain", -1, "agent restarted before the test result was durably recorded"}
			if err = m.save(m.dir, r); err != nil {
				m.logger.Error("job ledger uncertain rewrite failed", "job_id", id, "error", err)
				corrupt = true
				continue
			}
		}
		if !r.Acked {
			m.pending[id] = r
		}
	}
	if corrupt {
		return fmt.Errorf("%w: %s", ErrLedgerCorrupt, m.dir)
	}
	return nil
}

func (m *Manager) Start() {
	m.wg.Add(1)
	go func() {
		defer m.wg.Done()
		ticker := time.NewTicker(5 * time.Second)
		defer ticker.Stop()
		for {
			select {
			case <-m.ctx.Done():
				return
			case <-m.wake:
			case <-ticker.C:
			}
			m.poll()
		}
	}()
}

func (m *Manager) Wake() {
	select {
	case m.wake <- struct{}{}:
	default:
	}
}

func (m *Manager) Close() {
	m.mu.Lock()
	m.stop()
	m.mu.Unlock()
	m.wg.Wait()
	m.lock.Close()
}

func (m *Manager) emit(kind string, payload any) error {
	ctx, cancel := context.WithTimeout(m.ctx, 2*time.Second)
	defer cancel()
	return m.send(ctx, kind, payload)
}

func (m *Manager) poll() {
	m.mu.Lock()
	if r := m.unsaved; r != nil {
		if err := m.save(m.dir, *r); err != nil {
			m.mu.Unlock()
			m.logger.Error("job ledger write failed", "error", err)
			return
		}
		m.pending[r.Request.ID] = *r
		m.unsaved = nil
	}
	if m.deferred != nil {
		req := *m.deferred
		m.mu.Unlock()
		if err := m.recordStep(req.ID, Step{Key: "run", Phase: "started", Detail: ""}); err != nil {
			m.logger.Error("job start pending disk retry", "job_id", req.ID, "error", err)
			return
		}
		m.mu.Lock()
		if m.deferred == nil || m.deferred.ID != req.ID {
			m.mu.Unlock()
			return
		}
		m.deferred = nil
		if deadline, err := time.Parse(time.RFC3339, req.Deadline); err == nil && !time.Now().Before(deadline) {
			m.mu.Unlock()
			m.persist(record{Request: req, Result: &Result{req.ID, "cancelled", -1, "dispatch deadline expired"}})
			return
		}
		m.arm(req)
		m.mu.Unlock()
		return
	}
	results := make([]record, 0, len(m.pending))
	for _, r := range m.pending {
		results = append(results, r)
	}
	m.mu.Unlock()
	// Negotiate on every connection before replay. Polling while active lets
	// the control plane deliver cancellation after a disconnect.
	if err := m.emit("job.ready", map[string]int{"protocol_version": 1}); err != nil {
		m.logger.Debug("job poll deferred", "error", err)
		return
	}
	// 连接检查走独立帧。发送失败不挡住已经协商好的作业回放。
	if err := m.emit("link.ready", map[string]int{"protocol_version": 1}); err != nil {
		m.logger.Debug("link poll deferred", "error", err)
	}
	for _, saved := range results {
		if m.replaySteps(saved) != nil || m.emit("job.result", *saved.Result) != nil {
			return
		}
	}
}

func (m *Manager) Accept(req Request) error {
	if !jobID.MatchString(req.ID) || req.Project <= 0 || !slug.MatchString(req.Repository) || !fullSHA.MatchString(req.Commit) {
		return errors.New("invalid repository test request")
	}
	deadline, err := time.Parse(time.RFC3339, req.Deadline)
	if err != nil {
		return fmt.Errorf("invalid job deadline: %w", err)
	}
	m.mu.Lock()
	if err := m.ctx.Err(); err != nil {
		m.mu.Unlock()
		return err
	}
	r, err := readRecord(m.dir, req.ID)
	switch {
	case err == nil:
		m.mu.Unlock()
		if r.Request.Project != 0 && r.Request != req {
			return errors.New("job ID already bound to different inputs")
		}
		if r.Result != nil {
			if err = m.replaySteps(r); err != nil {
				return err
			}
			return m.emit("job.result", *r.Result)
		}
		if err = m.emit("job.accepted", map[string]string{"job_id": req.ID}); err != nil {
			return err
		}
		return m.replaySteps(r)
	case !errors.Is(err, os.ErrNotExist):
		m.mu.Unlock()
		return err
	case m.active != "" || m.unsaved != nil || m.deferred != nil:
		m.mu.Unlock()
		return errors.New("another job is running or awaiting durable result")
	}
	remaining := time.Until(deadline)
	if remaining <= 0 {
		r = record{Request: req, Result: &Result{req.ID, "cancelled", -1, "dispatch deadline expired"}}
		if err = m.save(m.dir, r); err == nil {
			m.pending[req.ID] = r
		}
		m.mu.Unlock()
		m.Wake()
		return err
	}
	if err = m.save(m.dir, record{Request: req}); err != nil {
		m.mu.Unlock()
		return err
	}
	m.arm(req)
	m.mu.Unlock()
	return nil
}

// arm 必须在持有 m.mu 时调用。它占住这个作业，避免解锁到开跑之间再接一笔。
func (m *Manager) arm(req Request) {
	deadline, err := time.Parse(time.RFC3339, req.Deadline)
	if err != nil {
		return
	}
	remaining := time.Until(deadline)
	ctx, cancel := context.WithTimeout(m.ctx, min(m.timeout, remaining))
	if existing, readErr := readRecord(m.dir, req.ID); readErr == nil && existing.Result != nil {
		cancel()
		return
	}
	m.active, m.cancel = req.ID, cancel
	m.wg.Add(1)
	go m.run(ctx, cancel, req)
}

func (m *Manager) run(ctx context.Context, cancel context.CancelFunc, req Request) {
	defer m.wg.Done()
	defer cancel()
	if err := m.recordStep(req.ID, Step{Key: "run", Phase: "started", Detail: ""}); err != nil {
		m.mu.Lock()
		stillOurs := m.active == req.ID && ctx.Err() == nil
		if m.active == req.ID {
			m.active, m.cancel = "", nil
		}
		if stillOurs {
			held := req
			m.deferred = &held
		}
		m.mu.Unlock()
		if !stillOurs {
			m.persist(record{Request: req, Result: &Result{req.ID, "cancelled", -1, "cancelled before execution"}})
			return
		}
		m.logger.Error("job start pending disk retry", "job_id", req.ID, "error", err)
		m.Wake()
		return
	}
	if err := m.emit("job.accepted", map[string]string{"job_id": req.ID}); err != nil {
		m.logger.Debug("job acceptance delivery deferred", "job_id", req.ID)
	}
	seq := 0
	var noted bool
	var missed *Step
	result := m.execute(ctx, req, func(s string) {
		if !noted {
			noted = true
			step := Step{Key: "test", Phase: "effect", Detail: "output"}
			if err := m.recordStep(req.ID, step); err != nil {
				missed = &step
				m.logger.Error("job effect step pending disk retry", "job_id", req.ID, "error", err)
			}
		}
		if seq >= 256 {
			return
		}
		seq++
		if err := m.emit("job.log", map[string]any{"job_id": req.ID, "seq": seq, "text": s}); err != nil {
			m.logger.Debug("live job log unavailable", "job_id", req.ID)
		}
	})
	m.mu.Lock()
	m.active, m.cancel = "", nil
	prior, readErr := readRecord(m.dir, req.ID)
	var steps []Step
	if readErr == nil {
		steps = prior.Steps
	}
	if missed != nil && !hasStep(steps, missed.Key) {
		steps = append(steps, *missed)
	}
	saved := record{Request: req, Result: &result, Steps: steps}
	if err := m.save(m.dir, saved); err != nil {
		m.unsaved = &saved
		m.logger.Error("test result pending disk retry", "job_id", req.ID, "error", err)
	} else {
		m.pending[req.ID] = saved
	}
	m.mu.Unlock()
	m.Wake()
}

func hasStep(steps []Step, key string) bool {
	for _, step := range steps {
		if step.Key == key {
			return true
		}
	}
	return false
}

func (m *Manager) persist(r record) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.unsaved != nil && m.unsaved.Request.ID == r.Request.ID {
		return
	}
	if existing, err := readRecord(m.dir, r.Request.ID); err == nil && existing.Result != nil {
		return
	} else if err == nil {
		r.Steps = existing.Steps
		r.Request = existing.Request
	}
	if err := m.save(m.dir, r); err != nil {
		m.unsaved = &r
		m.logger.Error("job ledger write failed", "job_id", r.Request.ID, "error", err)
	} else {
		m.pending[r.Request.ID] = r
	}
	m.Wake()
}

func (m *Manager) Cancel(id string) error {
	if !jobID.MatchString(id) {
		return errors.New("invalid job ID")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.active == id {
		m.cancel()
		return nil
	}
	if m.unsaved != nil && m.unsaved.Request.ID == id {
		// 终态已经在内存里，只是磁盘还没写上。取消不能改写成另一份结果。
		m.Wake()
		return nil
	}
	if m.deferred != nil && m.deferred.ID == id {
		m.deferred = nil
	}
	r, err := readRecord(m.dir, id)
	if errors.Is(err, os.ErrNotExist) {
		r = record{Request: Request{ID: id}, Result: &Result{id, "cancelled", -1, "cancelled before execution"}}
		if err = m.save(m.dir, r); err != nil {
			return err
		}
	} else if err != nil {
		return err
	} else if r.Result == nil {
		r.Result = &Result{id, "cancelled", -1, "cancelled before execution"}
		if err = m.save(m.dir, r); err != nil {
			m.unsaved = &r
			return err
		}
	}
	if r.Result != nil && !r.Acked {
		m.pending[id] = r
	}
	m.Wake()
	return nil
}

func (m *Manager) Acknowledge(id string) error {
	if !jobID.MatchString(id) {
		return errors.New("invalid acknowledgement job ID")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	r, ok := m.pending[id]
	if !ok {
		return nil
	}
	r.Acked = true
	if err := m.save(m.dir, r); err != nil {
		return err
	}
	delete(m.pending, id)
	return nil
}

func stepFrame(id string, step Step) map[string]string {
	return map[string]string{"job_id": id, "step_key": step.Key, "phase": step.Phase, "detail": step.Detail}
}

func (m *Manager) replaySteps(saved record) error {
	for _, step := range saved.Steps {
		if err := m.emit("job.step", stepFrame(saved.Request.ID, step)); err != nil {
			return err
		}
	}
	return nil
}

// recordStep 先把步骤写进节点账本。写盘失败时返回错误，调用方不能把它当成已经开始。
// 发给中控失败只留下日志，重连时会从账本再放一次。同一键已存在时不改内容。
func (m *Manager) recordStep(id string, step Step) error {
	m.mu.Lock()
	saved, err := readRecord(m.dir, id)
	if err != nil {
		m.mu.Unlock()
		return err
	}
	for _, existing := range saved.Steps {
		if existing.Key == step.Key {
			m.mu.Unlock()
			if existing.Phase != step.Phase || existing.Detail != step.Detail {
				return errors.New("job step already recorded with different contents")
			}
			if err = m.emit("job.step", stepFrame(id, existing)); err != nil {
				m.logger.Debug("job step delivery deferred", "job_id", id, "error", err)
			}
			return nil
		}
	}
	saved.Steps = append(saved.Steps, step)
	if err = m.save(m.dir, saved); err != nil {
		m.mu.Unlock()
		return err
	}
	if pending, ok := m.pending[id]; ok {
		pending.Steps = saved.Steps
		m.pending[id] = pending
	}
	m.mu.Unlock()
	if err = m.emit("job.step", stepFrame(id, step)); err != nil {
		m.logger.Debug("job step delivery deferred", "job_id", id, "error", err)
	}
	return nil
}
