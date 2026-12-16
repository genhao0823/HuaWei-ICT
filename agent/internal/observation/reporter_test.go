package observation

import (
	"bytes"
	"context"
	"encoding/json"
	"fmt"
	"io"
	"log/slog"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"
)

const (
	reporterTestToken    = "reporter-test-token"
	reporterTestServerID = int64(73)
)

type reporterTestCapturedRequest struct {
	Method        string
	Path          string
	RawQuery      string
	Header        http.Header
	Body          []byte
	ReadBodyError error
}

type reporterTestRequestLog struct {
	mu       sync.Mutex
	requests []reporterTestCapturedRequest
}

// reporterTestRecord 在处理器返回响应前同步保存请求，避免测试依赖竞态或等待。
func reporterTestRecord(log *reporterTestRequestLog, request *http.Request) []byte {
	body, err := io.ReadAll(request.Body)
	captured := reporterTestCapturedRequest{
		Method:        request.Method,
		Path:          request.URL.Path,
		RawQuery:      request.URL.RawQuery,
		Header:        request.Header.Clone(),
		Body:          append([]byte(nil), body...),
		ReadBodyError: err,
	}
	log.mu.Lock()
	log.requests = append(log.requests, captured)
	log.mu.Unlock()
	return body
}

func reporterTestSnapshot(log *reporterTestRequestLog) []reporterTestCapturedRequest {
	log.mu.Lock()
	defer log.mu.Unlock()
	result := append([]reporterTestCapturedRequest(nil), log.requests...)
	for index := range result {
		result[index].Header = result[index].Header.Clone()
		result[index].Body = append([]byte(nil), result[index].Body...)
	}
	return result
}

func reporterTestServer(t *testing.T, handler http.Handler) *httptest.Server {
	t.Helper()
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	return server
}

func reporterTestRespond(writer http.ResponseWriter, status int, body string) {
	writer.Header().Set("Content-Type", "application/json")
	writer.WriteHeader(status)
	_, _ = io.WriteString(writer, body)
}

func reporterTestEnvelope(accepted, replayed int) string {
	return fmt.Sprintf(`{"code":0,"message":"ok","data":{"accepted":%d,"replayed":%d}}`, accepted, replayed)
}

// reporterTestSuccessHandler 按实际请求条数返回成功回执；请求体的严格断言由调用方完成。
func reporterTestSuccessHandler(log *reporterTestRequestLog) http.HandlerFunc {
	return func(writer http.ResponseWriter, request *http.Request) {
		body := reporterTestRecord(log, request)
		var payload struct {
			Observations []json.RawMessage `json:"observations"`
		}
		_ = json.Unmarshal(body, &payload)
		reporterTestRespond(writer, http.StatusOK, reporterTestEnvelope(len(payload.Observations), 0))
	}
}

func reporterTestNewReporter(t *testing.T, origin string, maxBufferedItems int) *Reporter {
	t.Helper()
	manifest := &Manifest{
		IntervalSeconds:  5,
		MaxBufferedItems: maxBufferedItems,
		Targets: []Target{{
			ProjectID:   1,
			Environment: "test",
			Service:     "reporter-test",
			Backlog: &MetricSource{
				File:      filepath.Join(t.TempDir(), "backlog.json"),
				JSONField: "value",
			},
		}},
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	reporter, err := NewReporter(origin, reporterTestToken, reporterTestServerID, manifest, logger)
	if err != nil {
		t.Fatalf("构造上报器失败：%v", err)
	}
	return reporter
}

func reporterTestObservationID(index int) string {
	return fmt.Sprintf("%08x-0000-4000-8000-%012x", index, index)
}

// reporterTestObservations 生成合法的固定 UUID、时间和数值，不使用随机数或墙钟时间。
func reporterTestObservations(start, count int) []Observation {
	items := make([]Observation, count)
	for offset := range items {
		index := start + offset
		value := json.Number(fmt.Sprintf("%d", index))
		items[offset] = Observation{
			ObservationID: reporterTestObservationID(index),
			ProjectID:     int64(1000 + index),
			Environment:   "test",
			Service:       "orders",
			Kind:          "backlog",
			Value:         &value,
			ObservedAt: time.Date(2026, time.January, 2, 3, 4, 5, 0, time.UTC).
				Add(time.Duration(index) * time.Second).Format(time.RFC3339),
		}
	}
	return items
}

// reporterTestDecodeBatch 同时限定根对象只能包含 observations 字段。
func reporterTestDecodeBatch(t *testing.T, body []byte) []map[string]json.RawMessage {
	t.Helper()
	var root map[string]json.RawMessage
	if err := json.Unmarshal(body, &root); err != nil {
		t.Fatalf("请求体不是合法 JSON：%v；原始内容：%s", err, body)
	}
	if len(root) != 1 {
		t.Fatalf("请求根字段数 = %d，want 仅包含 observations；原始内容：%s", len(root), body)
	}
	rawItems, ok := root["observations"]
	if !ok {
		t.Fatalf("请求缺少 observations 字段：%s", body)
	}
	var items []map[string]json.RawMessage
	if err := json.Unmarshal(rawItems, &items); err != nil {
		t.Fatalf("observations 不是对象数组：%v；原始内容：%s", err, rawItems)
	}
	return items
}

func reporterTestAssertBatch(t *testing.T, body []byte, start, count int) {
	t.Helper()
	items := reporterTestDecodeBatch(t, body)
	if len(items) != count {
		t.Fatalf("批内观测数 = %d，want %d", len(items), count)
	}
	for offset, item := range items {
		rawID, ok := item["observationId"]
		if !ok {
			t.Fatalf("批次第 %d 条缺少 observationId", offset)
		}
		var id string
		if err := json.Unmarshal(rawID, &id); err != nil {
			t.Fatalf("批次第 %d 条 observationId 不是字符串：%v", offset, err)
		}
		wantID := reporterTestObservationID(start + offset)
		if id != wantID {
			t.Fatalf("批次第 %d 条 observationId = %q，want %q", offset, id, wantID)
		}
	}
}

func reporterTestAssertExactItem(t *testing.T, got map[string]json.RawMessage, want map[string]any) {
	t.Helper()
	if len(got) != len(want) {
		t.Fatalf("观测字段数 = %d，want %d；实际 JSON：%v", len(got), len(want), got)
	}
	for field, wantValue := range want {
		raw, ok := got[field]
		if !ok {
			t.Errorf("观测缺少字段 %q", field)
			continue
		}
		wantRaw, err := json.Marshal(wantValue)
		if err != nil {
			t.Fatalf("序列化字段 %q 的期望值失败：%v", field, err)
		}
		if !bytes.Equal(raw, wantRaw) {
			t.Errorf("字段 %s = %s，want %s", field, raw, wantRaw)
		}
	}
}

func reporterTestOnlyRequest(t *testing.T, log *reporterTestRequestLog) reporterTestCapturedRequest {
	t.Helper()
	requests := reporterTestSnapshot(log)
	if len(requests) != 1 {
		t.Fatalf("请求数 = %d，want 1", len(requests))
	}
	if requests[0].ReadBodyError != nil {
		t.Fatalf("读取请求体失败：%v", requests[0].ReadBodyError)
	}
	return requests[0]
}

// TestReporterFlushExactProtocol 核验上报路径、查询参数、认证头及逐字段 JSON 契约。
func TestReporterFlushExactProtocol(t *testing.T) {
	log := &reporterTestRequestLog{}
	server := reporterTestServer(t, reporterTestSuccessHandler(log))
	reporter := reporterTestNewReporter(t, server.URL, 50)

	numericValue := json.Number("12.3400")
	logText := "ERROR order failed"
	reporter.Enqueue([]Observation{
		{
			ObservationID: "11111111-1111-4111-8111-111111111111",
			ProjectID:     42,
			Environment:   "prod",
			Service:       "orders-api",
			Kind:          "error_rate",
			Value:         &numericValue,
			Text:          nil,
			ObservedAt:    "2026-01-02T03:04:05Z",
		},
		{
			ObservationID: "22222222-2222-4222-8222-222222222222",
			ProjectID:     43,
			Environment:   "test",
			Service:       "worker",
			Kind:          "node_log",
			Value:         nil,
			Text:          &logText,
			ObservedAt:    "2026-01-02T03:04:06Z",
		},
	})
	if err := reporter.Flush(context.Background()); err != nil {
		t.Fatalf("Flush() 返回错误：%v", err)
	}

	request := reporterTestOnlyRequest(t, log)
	if request.Method != http.MethodPost {
		t.Errorf("请求方法 = %q，want POST", request.Method)
	}
	if request.Path != "/api/release-agent/observations" {
		t.Errorf("请求路径 = %q，want /api/release-agent/observations", request.Path)
	}
	if request.RawQuery != "serverId=73" {
		t.Errorf("RawQuery = %q，want serverId=73", request.RawQuery)
	}
	if values := request.Header.Values("X-Agent-Token"); len(values) != 1 || values[0] != reporterTestToken {
		t.Errorf("X-Agent-Token 请求头 = %v，want [%s]", values, reporterTestToken)
	}
	if values := request.Header.Values("Content-Type"); len(values) != 1 || values[0] != "application/json" {
		t.Errorf("Content-Type 请求头 = %v，want [application/json]", values)
	}

	items := reporterTestDecodeBatch(t, request.Body)
	if len(items) != 2 {
		t.Fatalf("观测数 = %d，want 2", len(items))
	}
	// 直接比较原始 JSON：number 不会被转换成字符串，缺省指针必须显式编码为 null。
	reporterTestAssertExactItem(t, items[0], map[string]any{
		"observationId": "11111111-1111-4111-8111-111111111111",
		"projectId":     int64(42),
		"environment":   "prod",
		"service":       "orders-api",
		"kind":          "error_rate",
		"value":         json.Number("12.3400"),
		"text":          nil,
		"observedAt":    "2026-01-02T03:04:05Z",
	})
	reporterTestAssertExactItem(t, items[1], map[string]any{
		"observationId": "22222222-2222-4222-8222-222222222222",
		"projectId":     int64(43),
		"environment":   "test",
		"service":       "worker",
		"kind":          "node_log",
		"value":         nil,
		"text":          "ERROR order failed",
		"observedAt":    "2026-01-02T03:04:06Z",
	})
	if stats := reporter.Stats(); stats.Pending != 0 {
		t.Errorf("成功后 Pending = %d，want 0", stats.Pending)
	}
}

// TestReporterFlushSplitsIntoFiftiesAndTwenty 验证 120 条观测按 FIFO 自动拆成 50/50/20。
func TestReporterFlushSplitsIntoFiftiesAndTwenty(t *testing.T) {
	log := &reporterTestRequestLog{}
	server := reporterTestServer(t, reporterTestSuccessHandler(log))
	reporter := reporterTestNewReporter(t, server.URL, 200)
	reporter.Enqueue(reporterTestObservations(0, 120))

	if err := reporter.Flush(context.Background()); err != nil {
		t.Fatalf("Flush() 返回错误：%v", err)
	}
	requests := reporterTestSnapshot(log)
	if len(requests) != 3 {
		t.Fatalf("请求数 = %d，want 3 个 50/50/20 批次", len(requests))
	}
	wantSizes := []int{50, 50, 20}
	start := 0
	for index, request := range requests {
		if request.ReadBodyError != nil {
			t.Fatalf("第 %d 批读取请求体失败：%v", index+1, request.ReadBodyError)
		}
		if len(reporterTestDecodeBatch(t, request.Body)) != wantSizes[index] {
			t.Errorf("第 %d 批大小不符合 %d", index+1, wantSizes[index])
		}
		reporterTestAssertBatch(t, request.Body, start, wantSizes[index])
		start += wantSizes[index]
	}
	if stats := reporter.Stats(); stats.Pending != 0 {
		t.Errorf("全部成功后 Pending = %d，want 0", stats.Pending)
	}
}

// TestReporterFlushRetriesOriginalBodyAfterServerError 验证 500 保留原批，重试逐字节复用原始请求体。
func TestReporterFlushRetriesOriginalBodyAfterServerError(t *testing.T) {
	log := &reporterTestRequestLog{}
	var calls atomic.Int32
	server := reporterTestServer(t, http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		reporterTestRecord(log, request)
		if calls.Add(1) == 1 {
			reporterTestRespond(writer, http.StatusInternalServerError, `{"code":50000}`)
			return
		}
		reporterTestRespond(writer, http.StatusOK, reporterTestEnvelope(1, 1))
	}))
	reporter := reporterTestNewReporter(t, server.URL, 50)
	items := reporterTestObservations(0, 2)
	text := "ERROR original text"
	items[1].Kind = "node_log"
	items[1].Value = nil
	items[1].Text = &text
	reporter.Enqueue(items)

	if err := reporter.Flush(context.Background()); err == nil {
		t.Fatal("首批收到 HTTP 500 时 Flush() 未返回错误")
	}
	if stats := reporter.Stats(); stats.Pending != 2 {
		t.Fatalf("HTTP 500 后 Pending = %d，want 保留原批 2 条", stats.Pending)
	}
	if err := reporter.Flush(context.Background()); err != nil {
		t.Fatalf("accepted/replayed 成功回执后 Flush() 返回错误：%v", err)
	}

	requests := reporterTestSnapshot(log)
	if len(requests) != 2 {
		t.Fatalf("请求数 = %d，want 首次上报和重试共 2 次", len(requests))
	}
	for index := range requests {
		if requests[index].ReadBodyError != nil {
			t.Fatalf("第 %d 次请求读取失败：%v", index+1, requests[index].ReadBodyError)
		}
	}
	// 原始字节完全一致，因此 observationId、observedAt、value、text 均未重新生成或改写。
	if !bytes.Equal(requests[0].Body, requests[1].Body) {
		t.Errorf("重试请求体与首批不同：\n首批：%s\n重试：%s", requests[0].Body, requests[1].Body)
	}
	if stats := reporter.Stats(); stats.Pending != 0 {
		t.Errorf("accepted/replayed 成功后 Pending = %d，want 0", stats.Pending)
	}
}

// TestReporterFlushDropsPoisonBatchAndContinues 验证 400/403/409 只丢弃队首毒丸批，不阻塞后续观测。
func TestReporterFlushDropsPoisonBatchAndContinues(t *testing.T) {
	for _, status := range []int{http.StatusBadRequest, http.StatusForbidden, http.StatusConflict} {
		t.Run(fmt.Sprintf("HTTP_%d", status), func(t *testing.T) {
			log := &reporterTestRequestLog{}
			var calls atomic.Int32
			success := reporterTestSuccessHandler(log)
			server := reporterTestServer(t, http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
				if calls.Add(1) == 1 {
					reporterTestRecord(log, request)
					reporterTestRespond(writer, status, `{"code":40000}`)
					return
				}
				success.ServeHTTP(writer, request)
			}))
			reporter := reporterTestNewReporter(t, server.URL, 200)
			reporter.Enqueue(reporterTestObservations(0, 120))

			if err := reporter.Flush(context.Background()); err != nil {
				t.Fatalf("毒丸批被丢弃且后续成功后，Flush() 返回错误：%v", err)
			}
			requests := reporterTestSnapshot(log)
			if len(requests) != 3 {
				t.Fatalf("请求数 = %d，want 3；毒丸批之后仍应发送 50/20 两批", len(requests))
			}
			reporterTestAssertBatch(t, requests[0].Body, 0, 50)
			reporterTestAssertBatch(t, requests[1].Body, 50, 50)
			reporterTestAssertBatch(t, requests[2].Body, 100, 20)
			for index, request := range requests {
				if request.ReadBodyError != nil {
					t.Errorf("第 %d 批读取请求体失败：%v", index+1, request.ReadBodyError)
				}
			}
			if stats := reporter.Stats(); stats.Pending != 0 {
				t.Errorf("处理完全部观测后 Pending = %d，want 0", stats.Pending)
			}
		})
	}
}

// TestReporterEnqueueEvictsOldestAndAccumulatesDropped 验证容量淘汰最旧条目，且丢弃计数跨入队与清队累计。
func TestReporterEnqueueEvictsOldestAndAccumulatesDropped(t *testing.T) {
	log := &reporterTestRequestLog{}
	server := reporterTestServer(t, reporterTestSuccessHandler(log))
	reporter := reporterTestNewReporter(t, server.URL, 50)
	items := reporterTestObservations(0, 70)

	reporter.Enqueue(items[:60])
	if stats := reporter.Stats(); stats.Pending != 50 || stats.Dropped != 10 {
		t.Fatalf("首次超限后 Stats = %+v，want Pending=50 Dropped=10", stats)
	}
	reporter.Enqueue(items[60:])
	if stats := reporter.Stats(); stats.Pending != 50 || stats.Dropped != 20 {
		t.Fatalf("再次超限后 Stats = %+v，want Pending=50 Dropped=20", stats)
	}

	if err := reporter.Flush(context.Background()); err != nil {
		t.Fatalf("Flush() 返回错误：%v", err)
	}
	request := reporterTestOnlyRequest(t, log)
	// 两次共淘汰索引 0 至 19 的 UUID，保留的队首必须是索引 20 的 UUID。
	reporterTestAssertBatch(t, request.Body, 20, 50)
	if stats := reporter.Stats(); stats.Pending != 0 || stats.Dropped != 20 {
		t.Errorf("清队后 Stats = %+v，want Pending=0 且累计 Dropped=20", stats)
	}
}

// TestReporterFlushDoesNotFollowRedirect 验证 302 不跟随，目标收不到任何请求和令牌，原队列保持。
func TestReporterFlushDoesNotFollowRedirect(t *testing.T) {
	redirectTargetLog := &reporterTestRequestLog{}
	redirectTarget := reporterTestServer(t, reporterTestSuccessHandler(redirectTargetLog))
	sourceLog := &reporterTestRequestLog{}
	source := reporterTestServer(t, http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		reporterTestRecord(sourceLog, request)
		writer.Header().Set("Location", redirectTarget.URL+"/must-not-receive-token")
		reporterTestRespond(writer, http.StatusFound, "")
	}))
	reporter := reporterTestNewReporter(t, source.URL, 50)
	reporter.Enqueue(reporterTestObservations(0, 1))

	if err := reporter.Flush(context.Background()); err == nil {
		t.Fatal("HTTP 302 时 Flush() 未返回错误")
	}
	reporterTestOnlyRequest(t, sourceLog)
	if requests := reporterTestSnapshot(redirectTargetLog); len(requests) != 0 {
		t.Errorf("重定向目标收到 %d 个请求，want 0；请求头：%v", len(requests), requests[0].Header)
	}
	if stats := reporter.Stats(); stats.Pending != 1 {
		t.Errorf("HTTP 302 后 Pending = %d，want 保留原批 1 条", stats.Pending)
	}
}

// TestReporterDisablesEnvironmentProxy 确保令牌请求由标准库直连 Origin，而非使用环境代理。
func TestReporterDisablesEnvironmentProxy(t *testing.T) {
	t.Setenv("HTTP_PROXY", "http://proxy.invalid:8080")
	t.Setenv("NO_PROXY", "")
	reporter := reporterTestNewReporter(t, "http://observation-backend.invalid", 50)
	transport, ok := reporter.client.Transport.(*http.Transport)
	if !ok || transport.Proxy != nil {
		t.Fatalf("上报 Transport 不应读取环境代理: %T proxy=%v", reporter.client.Transport, transport != nil && transport.Proxy != nil)
	}
}

// TestReporterFlushRetainsRetriableFailures 验证 401、429 和业务 code!=0 均保留原批等待重试。
func TestReporterFlushRetainsRetriableFailures(t *testing.T) {
	tests := []struct {
		name   string
		status int
		body   string
	}{
		{name: "未认证", status: http.StatusUnauthorized, body: `{"code":40100}`},
		{name: "请求限流", status: http.StatusTooManyRequests, body: `{"code":42900}`},
		{name: "业务响应失败", status: http.StatusOK, body: `{"code":40001,"message":"rejected","data":{"accepted":0,"replayed":0}}`},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			log := &reporterTestRequestLog{}
			server := reporterTestServer(t, http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
				reporterTestRecord(log, request)
				reporterTestRespond(writer, test.status, test.body)
			}))
			reporter := reporterTestNewReporter(t, server.URL, 50)
			reporter.Enqueue(reporterTestObservations(0, 1))

			if err := reporter.Flush(context.Background()); err == nil {
				t.Fatal("暂时性失败时 Flush() 未返回错误")
			}
			reporterTestOnlyRequest(t, log)
			if stats := reporter.Stats(); stats.Pending != 1 {
				t.Errorf("暂时性失败后 Pending = %d，want 保留原批 1 条", stats.Pending)
			}
		})
	}
}

// TestNextBackoffCapsAtFiveMinutes 直接验证纯函数的普通翻倍、跨界截断和上限幂等性。
func TestNextBackoffCapsAtFiveMinutes(t *testing.T) {
	const maximum = 5 * time.Minute
	tests := []struct {
		name    string
		current time.Duration
		want    time.Duration
	}{
		{name: "正常翻倍", current: time.Minute, want: 2 * time.Minute},
		{name: "恰好一半后达到上限", current: 150 * time.Second, want: maximum},
		{name: "翻倍跨界后截断", current: 4 * time.Minute, want: maximum},
		{name: "达到上限后保持不变", current: maximum, want: maximum},
		{name: "异常超过上限仍收敛", current: 6 * time.Minute, want: maximum},
	}
	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			if got := nextBackoff(test.current, maximum); got != test.want {
				t.Errorf("nextBackoff(%s, 5m) = %s，want %s", test.current, got, test.want)
			}
		})
	}
}
