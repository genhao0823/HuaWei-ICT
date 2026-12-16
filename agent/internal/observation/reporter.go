package observation

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const (
	maxBatchSize        = 50
	reportResponseBytes = int64(64 * 1024)
)

// Stats 是上报内存队列的可观测状态，不包含日志正文或凭据。
type Stats struct {
	Pending int
	Dropped uint64
}

// Reporter 持有独立采集器、有界 FIFO 队列和禁用重定向的上报客户端。
type Reporter struct {
	origin    string
	token     string
	serverID  int64
	collector *Collector
	client    *http.Client
	logger    *slog.Logger

	mu       sync.Mutex
	queue    []Observation
	dropped  uint64
	maxItems int

	retryInitial time.Duration
	retryMax     time.Duration
}

// NewReporter 构造采集与上报器；origin 由既有 CLOIDE_BACKEND_URL 转换而来。
func NewReporter(origin, token string, serverID int64, manifest *Manifest, logger *slog.Logger) (*Reporter, error) {
	parsed, err := url.Parse(origin)
	if err != nil || parsed.Host == "" || (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.User != nil ||
		(parsed.Path != "" && parsed.Path != "/") || parsed.RawQuery != "" || parsed.Fragment != "" {
		return nil, errors.New("observation report origin must be a clean absolute HTTP(S) origin")
	}
	if token == "" || serverID < 1 {
		return nil, errors.New("observation reporter requires server ID and agent token")
	}
	collector, err := NewCollector(manifest)
	if err != nil {
		return nil, err
	}
	if logger == nil {
		logger = slog.Default()
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	// 默认 Transport 会读取 HTTP(S)_PROXY；直连显式 Origin，避免节点令牌进入环境代理。
	transport.Proxy = nil
	return &Reporter{
		origin: strings.TrimRight(origin, "/"), token: token, serverID: serverID,
		collector: collector, logger: logger, maxItems: manifest.MaxBufferedItems,
		client: &http.Client{
			Transport: transport,
			Timeout:   15 * time.Second,
			CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		retryInitial: time.Second,
		retryMax:     5 * time.Minute,
	}, nil
}

// Enqueue 追加不可变观测；容量不足时淘汰最旧条目并只记录数量告警。
func (r *Reporter) Enqueue(items []Observation) {
	if len(items) == 0 {
		return
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	combined := make([]Observation, 0, len(r.queue)+len(items))
	combined = append(combined, r.queue...)
	combined = append(combined, items...)
	dropped := 0
	if len(combined) > r.maxItems {
		dropped = len(combined) - r.maxItems
		combined = append([]Observation(nil), combined[dropped:]...)
	}
	r.queue = combined
	r.dropped += uint64(dropped)
	if dropped > 0 {
		r.logger.Warn("observation buffer dropped oldest entries", "dropped", dropped, "pending", len(r.queue))
	}
}

// Stats 返回当前队列长度与累计丢弃数，供确定性测试和后续本地诊断使用。
func (r *Reporter) Stats() Stats {
	r.mu.Lock()
	defer r.mu.Unlock()
	return Stats{Pending: len(r.queue), Dropped: r.dropped}
}

// Collect 执行一轮采集并将所有成功结果入队；错误只交给调用方记录，不阻断主链路。
func (r *Reporter) Collect(ctx context.Context) error {
	items, err := r.collector.Collect(ctx)
	r.Enqueue(items)
	return err
}

// Flush 按 FIFO 顺序刷队列；永久业务错误丢弃当前批并继续，暂时错误保留队头并停止本轮。
func (r *Reporter) Flush(ctx context.Context) error {
	for {
		r.mu.Lock()
		if len(r.queue) == 0 {
			r.mu.Unlock()
			return nil
		}
		size := len(r.queue)
		if size > maxBatchSize {
			size = maxBatchSize
		}
		batch := append([]Observation(nil), r.queue[:size]...)
		r.mu.Unlock()

		retain, err := r.sendBatch(ctx, batch)
		if retain {
			if err == nil {
				err = errors.New("observation batch deferred")
			}
			r.logger.Debug("observation batch retained for retry", "items", len(batch), "error", err)
			return err
		}
		r.removeBatch(batch)
		// err 非 nil 表示已被安全丢弃的永久业务错误；继续发送后续批次。
	}
}

func (r *Reporter) removeBatch(batch []Observation) {
	ids := make(map[string]struct{}, len(batch))
	for _, item := range batch {
		ids[item.ObservationID] = struct{}{}
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	kept := r.queue[:0]
	for _, item := range r.queue {
		if _, remove := ids[item.ObservationID]; !remove {
			kept = append(kept, item)
		}
	}
	// 清除底层数组中已删除值，避免脱敏日志正文在队列变短后仍被引用。
	for index := len(kept); index < len(r.queue); index++ {
		r.queue[index] = Observation{}
	}
	r.queue = kept
}

// sendBatch 的 retain=true 表示原批必须保留；同一批重试时结构体内容不重新生成。
func (r *Reporter) sendBatch(ctx context.Context, batch []Observation) (retain bool, result error) {
	payload, err := json.Marshal(struct {
		Observations []Observation `json:"observations"`
	}{Observations: batch})
	if err != nil {
		return true, fmt.Errorf("encode observation batch: %w", err)
	}
	endpoint := fmt.Sprintf("%s/api/release-agent/observations?serverId=%d", r.origin, r.serverID)
	request, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
	if err != nil {
		return true, err
	}
	request.Header.Set("Content-Type", "application/json")
	request.Header.Set("X-Agent-Token", r.token)
	response, err := r.client.Do(request)
	if err != nil {
		return true, err
	}
	defer response.Body.Close()
	if response.StatusCode == http.StatusBadRequest || response.StatusCode == http.StatusForbidden ||
		response.StatusCode == http.StatusConflict {
		r.logger.Warn("observation batch discarded after permanent server rejection",
			"status", response.StatusCode, "items", len(batch))
		return false, fmt.Errorf("permanent observation rejection: HTTP %d", response.StatusCode)
	}
	if response.StatusCode < 200 || response.StatusCode > 299 {
		return true, fmt.Errorf("observation endpoint returned HTTP %d", response.StatusCode)
	}
	raw, err := readAtMost(response.Body, reportResponseBytes)
	if err != nil {
		return true, fmt.Errorf("read observation response: %w", err)
	}
	var envelope struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
		Data    *struct {
			Accepted int `json:"accepted"`
			Replayed int `json:"replayed"`
		} `json:"data"`
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	if err = decoder.Decode(&envelope); err != nil {
		return true, fmt.Errorf("decode observation response: %w", err)
	}
	if err = requireJSONEOF(decoder); err != nil {
		return true, fmt.Errorf("decode observation response: %w", err)
	}
	if envelope.Code != 0 || envelope.Data == nil || envelope.Data.Accepted < 0 || envelope.Data.Replayed < 0 {
		return true, errors.New("observation endpoint returned an unsuccessful or malformed envelope")
	}
	r.logger.Debug("observation batch accepted", "items", len(batch),
		"accepted", envelope.Data.Accepted, "replayed", envelope.Data.Replayed)
	return false, nil
}

// Run 以主上下文为生命周期；失败退避期间仍可有界采集，成功上报后退避复位。
func (r *Reporter) Run(ctx context.Context) {
	defer r.client.CloseIdleConnections()
	defer r.collector.httpClient.CloseIdleConnections()
	collectTimer := time.NewTimer(0)
	defer collectTimer.Stop()
	var retryTimer *time.Timer
	var retryChannel <-chan time.Time
	defer func() {
		if retryTimer != nil {
			retryTimer.Stop()
		}
	}()
	backoff := r.retryInitial
	for {
		select {
		case <-ctx.Done():
			return
		case <-collectTimer.C:
			if err := r.Collect(ctx); err != nil && !errors.Is(err, context.Canceled) {
				r.logger.Warn("observation cycle collected partial results", "error", err)
			}
			if retryChannel == nil {
				if err := r.Flush(ctx); err != nil && !errors.Is(err, context.Canceled) {
					retryTimer = time.NewTimer(backoff)
					retryChannel = retryTimer.C
					backoff = nextBackoff(backoff, r.retryMax)
				}
			}
			collectTimer.Reset(time.Duration(r.collector.manifest.IntervalSeconds) * time.Second)
		case <-retryChannel:
			retryTimer = nil
			retryChannel = nil
			if err := r.Flush(ctx); err != nil && !errors.Is(err, context.Canceled) {
				retryTimer = time.NewTimer(backoff)
				retryChannel = retryTimer.C
				backoff = nextBackoff(backoff, r.retryMax)
			} else {
				backoff = r.retryInitial
			}
		}
	}
}

func nextBackoff(current, maximum time.Duration) time.Duration {
	if current >= maximum || current > maximum/2 {
		return maximum
	}
	return current * 2
}
