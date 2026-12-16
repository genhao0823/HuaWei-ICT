package observation

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync/atomic"
	"testing"
	"time"
	"unicode/utf8"
)

var collectorTestUUID = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$`)

func collectorTestTarget() Target {
	return Target{ProjectID: 7, Environment: "prod", Service: "orders-api"}
}

func collectorTestManifest(targets ...Target) *Manifest {
	return &Manifest{IntervalSeconds: 5, MaxBufferedItems: 50, Targets: targets}
}

func collectorTestWriteJSON(t *testing.T, path string, value any) {
	t.Helper()
	raw, err := json.Marshal(value)
	if err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatal(err)
	}
}

// TestCollectorReadsFilePercentAndBacklog 验证点路径、契约字段和 RFC3339 UTC 时间。
func TestCollectorReadsFilePercentAndBacklog(t *testing.T) {
	dir := t.TempDir()
	errorPath := filepath.Join(dir, "error.json")
	backlogPath := filepath.Join(dir, "backlog.json")
	collectorTestWriteJSON(t, errorPath, map[string]any{"http": map[string]any{"error_rate_percent": 2.5}})
	collectorTestWriteJSON(t, backlogPath, map[string]any{"queue": map[string]any{"depth": 42}})
	target := collectorTestTarget()
	target.ErrorRate = &MetricSource{File: errorPath, JSONField: "http.error_rate_percent"}
	target.Backlog = &MetricSource{File: backlogPath, JSONField: "queue.depth"}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	collector.now = func() time.Time { return time.Date(2026, 12, 16, 8, 0, 0, 987, time.FixedZone("test", 8*3600)) }
	items, err := collector.Collect(context.Background())
	if err != nil || len(items) != 2 {
		t.Fatalf("Collect() items=%d err=%v, want 2 and nil", len(items), err)
	}
	byKind := make(map[string]Observation, len(items))
	for _, item := range items {
		byKind[item.Kind] = item
		if !collectorTestUUID.MatchString(item.ObservationID) {
			t.Fatalf("observationId %q 不是 RFC 4122 UUIDv4", item.ObservationID)
		}
		if item.ProjectID != 7 || item.Environment != "prod" || item.Service != "orders-api" ||
			item.ObservedAt != "2026-12-16T00:00:00Z" || item.Text != nil {
			t.Fatalf("unexpected observation envelope: %+v", item)
		}
	}
	if items[0].ObservationID == items[1].ObservationID {
		t.Fatal("同一轮不同观测必须使用不同 observationId")
	}
	if byKind["error_rate"].Value == nil || byKind["error_rate"].Value.String() != "2.5" ||
		byKind["backlog"].Value == nil || byKind["backlog"].Value.String() != "42" {
		t.Fatalf("unexpected numeric values: error=%v backlog=%v", byKind["error_rate"].Value, byKind["backlog"].Value)
	}
}

// TestCollectorCalculatesPercentFromCounts 验证根对象/嵌套对象两种计数布局与四舍五入。
func TestCollectorCalculatesPercentFromCounts(t *testing.T) {
	tests := []struct {
		name      string
		body      map[string]any
		jsonField string
		want      string
	}{
		{"根对象循环小数", map[string]any{"error_count": 1, "total_count": 6}, "", "16.6667"},
		{"嵌套对象五入边界", map[string]any{"http": map[string]any{"error_count": 1, "total_count": 2_000_000}}, "http", "0.0001"},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "counts.json")
			collectorTestWriteJSON(t, path, tt.body)
			target := collectorTestTarget()
			target.ErrorRate = &MetricSource{File: path, JSONField: tt.jsonField}
			collector, err := NewCollector(collectorTestManifest(target))
			if err != nil {
				t.Fatal(err)
			}
			items, err := collector.Collect(context.Background())
			if err != nil || len(items) != 1 || items[0].Value == nil || items[0].Value.String() != tt.want {
				t.Fatalf("Collect() items=%v err=%v, want value %s", items, err, tt.want)
			}
		})
	}
}

// TestCollectorRejectsOutOfContractNumbers 验证应用数据不合法时不生成毒丸观测。
func TestCollectorRejectsOutOfContractNumbers(t *testing.T) {
	tests := []struct {
		name  string
		kind  string
		field string
		body  any
	}{
		{"错误率超过六位小数", "error_rate", "value", map[string]any{"value": 1.2345678}},
		{"错误率为负", "error_rate", "value", map[string]any{"value": -0.1}},
		{"错误率超过一百", "error_rate", "value", map[string]any{"value": 100.1}},
		{"积压为小数", "backlog", "value", map[string]any{"value": 1.5}},
		{"积压为负", "backlog", "value", map[string]any{"value": -1}},
		{"积压超过上限", "backlog", "value", map[string]any{"value": 1_000_000_001}},
		{"积压为非数值", "backlog", "value", map[string]any{"value": "42"}},
		{"总计数为零", "error_rate", "", map[string]any{"error_count": 1, "total_count": 0}},
		{"错误数大于总数", "error_rate", "", map[string]any{"error_count": 2, "total_count": 1}},
	}
	for _, tt := range tests {
		t.Run(tt.name, func(t *testing.T) {
			path := filepath.Join(t.TempDir(), "invalid.json")
			collectorTestWriteJSON(t, path, tt.body)
			target := collectorTestTarget()
			source := &MetricSource{File: path, JSONField: tt.field}
			if tt.kind == "error_rate" {
				target.ErrorRate = source
			} else {
				target.Backlog = source
			}
			collector, err := NewCollector(collectorTestManifest(target))
			if err != nil {
				t.Fatal(err)
			}
			items, err := collector.Collect(context.Background())
			if err == nil || len(items) != 0 {
				t.Fatalf("Collect() items=%v err=%v, want no item and validation error", items, err)
			}
		})
	}
}

// TestCollectorReadsLoopbackHTTP 验证本机回环 HTTP 能采集两种数值。
func TestCollectorReadsLoopbackHTTP(t *testing.T) {
	server := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		writer.Header().Set("Content-Type", "application/json")
		switch request.URL.Path {
		case "/error":
			fmt.Fprint(writer, `{"http":{"error_rate_percent":2.75}}`)
		case "/backlog":
			fmt.Fprint(writer, `{"queue":{"depth":123}}`)
		default:
			http.NotFound(writer, request)
		}
	}))
	t.Cleanup(server.Close)
	target := collectorTestTarget()
	target.ErrorRate = &MetricSource{HTTPURL: server.URL + "/error", JSONField: "http.error_rate_percent"}
	target.Backlog = &MetricSource{HTTPURL: server.URL + "/backlog", JSONField: "queue.depth"}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	items, err := collector.Collect(context.Background())
	if err != nil || len(items) != 2 || items[0].Value.String() != "2.75" || items[1].Value.String() != "123" {
		t.Fatalf("Collect() items=%v err=%v", items, err)
	}
}

// TestCollectorDoesNotFollowMetricRedirect 验证本机采集源也不能借重定向扩大到其他端点。
func TestCollectorDoesNotFollowMetricRedirect(t *testing.T) {
	var redirectedCalls atomic.Int32
	destination := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, _ *http.Request) {
		redirectedCalls.Add(1)
		fmt.Fprint(writer, `{"value":1}`)
	}))
	t.Cleanup(destination.Close)
	origin := httptest.NewServer(http.HandlerFunc(func(writer http.ResponseWriter, request *http.Request) {
		http.Redirect(writer, request, destination.URL, http.StatusFound)
	}))
	t.Cleanup(origin.Close)
	target := collectorTestTarget()
	target.ErrorRate = &MetricSource{HTTPURL: origin.URL, JSONField: "value"}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	items, err := collector.Collect(context.Background())
	if err == nil || len(items) != 0 || redirectedCalls.Load() != 0 {
		t.Fatalf("重定向应被拒绝: items=%v err=%v redirectedCalls=%d", items, err, redirectedCalls.Load())
	}
}

// TestCollectorReadsLogIncrementallyAcrossTruncateAndRotation 验证 offset、半截行与文件身份变化。
func TestCollectorReadsLogIncrementallyAcrossTruncateAndRotation(t *testing.T) {
	path := filepath.Join(t.TempDir(), "orders.log")
	initial := "INFO boot\nERROR first password=hunter2\n" +
		`ERROR json {"password":"json-secret","token":"abc\"def"}` + "\nException initial\n"
	if err := os.WriteFile(path, []byte(initial), 0o600); err != nil {
		t.Fatal(err)
	}
	target := collectorTestTarget()
	target.NodeLog = &LogSource{LogPath: path, MaxChars: DefaultMaxLogChars}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	collectText := func() []string {
		t.Helper()
		items, collectErr := collector.Collect(context.Background())
		if collectErr != nil {
			t.Fatalf("Collect() error = %v", collectErr)
		}
		texts := make([]string, 0, len(items))
		for _, item := range items {
			if item.Kind != "node_log" || item.Value != nil || item.Text == nil {
				t.Fatalf("unexpected log observation: %+v", item)
			}
			texts = append(texts, *item.Text)
		}
		return texts
	}
	first := collectText()
	if len(first) != 1 || !strings.Contains(first[0], "ERROR first password=[secret]") ||
		!strings.Contains(first[0], `"password":"[secret]"`) || !strings.Contains(first[0], "Exception initial") ||
		strings.Contains(first[0], "INFO") || strings.Contains(first[0], "hunter2") ||
		strings.Contains(first[0], "json-secret") || strings.Contains(first[0], "abc") {
		t.Fatalf("首次日志采集 = %v", first)
	}
	if items := collectText(); len(items) != 0 {
		t.Fatalf("无新增日志不应重复上报: %v", items)
	}
	file, err := os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = file.WriteString("INFO quiet\nFATAL second\n"); err != nil {
		file.Close()
		t.Fatal(err)
	}
	if err = file.Close(); err != nil {
		t.Fatal(err)
	}
	second := collectText()
	if len(second) != 1 || second[0] != "FATAL second" {
		t.Fatalf("增量日志 = %v, want only FATAL second", second)
	}
	if err = os.Truncate(path, 0); err != nil {
		t.Fatal(err)
	}
	if items := collectText(); len(items) != 0 {
		t.Fatalf("空文件不应产生观测: %v", items)
	}
	if err = os.WriteFile(path, []byte("PANIC after-truncate\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if items := collectText(); len(items) != 1 || items[0] != "PANIC after-truncate" {
		t.Fatalf("截断后日志 = %v", items)
	}
	if err = os.Rename(path, path+".1"); err != nil {
		t.Fatal(err)
	}
	if err = os.WriteFile(path, []byte("ERROR after-rotate\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	if items := collectText(); len(items) != 1 || items[0] != "ERROR after-rotate" {
		t.Fatalf("轮转后日志 = %v", items)
	}
	file, err = os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = file.WriteString("ERROR partial"); err != nil {
		file.Close()
		t.Fatal(err)
	}
	if err = file.Close(); err != nil {
		t.Fatal(err)
	}
	if items := collectText(); len(items) != 0 {
		t.Fatalf("未完整行应等待下一回合: %v", items)
	}
	file, err = os.OpenFile(path, os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = file.WriteString(" complete\n"); err != nil {
		file.Close()
		t.Fatal(err)
	}
	if err = file.Close(); err != nil {
		t.Fatal(err)
	}
	if items := collectText(); len(items) != 1 || items[0] != "ERROR partial complete" {
		t.Fatalf("半截行续读 = %v", items)
	}
}

// TestCollectorDetectsCopyTruncateAfterRegrowth 验证两轮间截断并写得更长时仍读取新前缀。
func TestCollectorDetectsCopyTruncateAfterRegrowth(t *testing.T) {
	path := filepath.Join(t.TempDir(), "copytruncate.log")
	if err := os.WriteFile(path, []byte("ERROR original-prefix-0123456789\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	target := collectorTestTarget()
	target.NodeLog = &LogSource{LogPath: path, MaxChars: DefaultMaxLogChars}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	if items, err := collector.Collect(context.Background()); err != nil || len(items) != 1 {
		t.Fatalf("初始采集 items=%v err=%v", items, err)
	}
	if err = os.Truncate(path, 0); err != nil {
		t.Fatal(err)
	}
	// 中间不 Collect，且新内容更长；仅凭 inode 与 size 会跳掉新前缀。
	replacement := "FATAL replacement-with-a-much-longer-new-body-abcdefghijklmnopqrstuvwxyz\n"
	if err = os.WriteFile(path, []byte(replacement), 0o600); err != nil {
		t.Fatal(err)
	}
	items, err := collector.Collect(context.Background())
	if err != nil || len(items) != 1 || items[0].Text == nil ||
		*items[0].Text != "FATAL replacement-with-a-much-longer-new-body-abcdefghijklmnopqrstuvwxyz" {
		t.Fatalf("copytruncate 后 items=%v err=%v，期望完整新日志", items, err)
	}
}

// TestCollectorCustomLogFilterAndRuneLimit 验证自定义过滤器与中文截断边界。
func TestCollectorCustomLogFilterAndRuneLimit(t *testing.T) {
	path := filepath.Join(t.TempDir(), "custom.log")
	if err := os.WriteFile(path, []byte("ERROR skip\ndatabase down 鸭鸭鸭鸭\n"), 0o600); err != nil {
		t.Fatal(err)
	}
	target := collectorTestTarget()
	target.NodeLog = &LogSource{LogPath: path, FilterRegex: "database down", MaxChars: 10}
	collector, err := NewCollector(collectorTestManifest(target))
	if err != nil {
		t.Fatal(err)
	}
	items, err := collector.Collect(context.Background())
	if err != nil || len(items) != 1 || items[0].Text == nil {
		t.Fatalf("Collect() items=%v err=%v", items, err)
	}
	text := *items[0].Text
	if strings.Contains(text, "ERROR") || !strings.Contains(text, "鸭") || utf8.RuneCountInString(text) != 10 || !utf8.ValidString(text) {
		t.Fatalf("自定义过滤/rune 截断结果 = %q", text)
	}
}
