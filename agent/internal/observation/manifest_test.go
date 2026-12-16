package observation

import (
	"context"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"reflect"
	"strings"
	"testing"
	"time"
)

// TestManifestLoadDefaultsAndOverrides 验证可选字段的默认值及显式覆盖。
func TestManifestLoadDefaultsAndOverrides(t *testing.T) {
	newDocument := func(t *testing.T) (map[string]any, string, string) {
		t.Helper()
		dir := t.TempDir()
		metricPath := filepath.Join(dir, "metrics.json")
		logPath := filepath.Join(dir, "service.log")
		return manifestTestValidDocument(metricPath, logPath), metricPath, logPath
	}

	t.Run("省略可选字段时使用默认值", func(t *testing.T) {
		document, metricPath, logPath := newDocument(t)
		got := manifestTestRequireValid(t, document)
		want := &Manifest{
			IntervalSeconds:  DefaultIntervalSeconds,
			MaxBufferedItems: DefaultMaxBufferedItems,
			Targets: []Target{{
				ProjectID:   7,
				Environment: "dev",
				Service:     "order-api",
				ErrorRate: &MetricSource{
					File:      metricPath,
					JSONField: "rolling.error_rate",
				},
				Backlog: &MetricSource{
					File:      metricPath,
					JSONField: "queue.depth",
				},
				NodeLog: &LogSource{
					LogPath:     logPath,
					FilterRegex: "ERROR|WARN",
					MaxChars:    DefaultMaxLogChars,
				},
			}},
		}
		if !reflect.DeepEqual(got, want) {
			t.Fatalf("默认清单不符合预期\n实际：%#v\n期望：%#v", got, want)
		}
	})

	t.Run("显式配置覆盖默认值", func(t *testing.T) {
		document, _, _ := newDocument(t)
		document["interval_seconds"] = 60
		document["max_buffered_items"] = 321
		manifestTestTarget(document)["node_log"].(map[string]any)["max_chars"] = 1234

		got := manifestTestRequireValid(t, document)
		if got.IntervalSeconds != 60 {
			t.Errorf("采集间隔 = %d，期望 60", got.IntervalSeconds)
		}
		if got.MaxBufferedItems != 321 {
			t.Errorf("缓冲上限 = %d，期望 321", got.MaxBufferedItems)
		}
		if got.Targets[0].NodeLog.MaxChars != 1234 {
			t.Errorf("日志长度上限 = %d，期望 1234", got.Targets[0].NodeLog.MaxChars)
		}
	})
}

// TestManifestLoadRejectsMissingInputs 验证文件、targets 和目标必要字段不能缺失。
func TestManifestLoadRejectsMissingInputs(t *testing.T) {
	t.Run("清单文件不存在", func(t *testing.T) {
		path := filepath.Join(t.TempDir(), "missing.json")
		manifest, err := LoadManifest(path)
		if manifest != nil {
			t.Fatalf("文件缺失时返回了清单：%#v", manifest)
		}
		if !errors.Is(err, os.ErrNotExist) {
			t.Fatalf("错误 = %v，期望包含 os.ErrNotExist", err)
		}
	})

	for _, test := range []struct {
		name     string
		document map[string]any
	}{
		{name: "缺少 targets 字段", document: map[string]any{"interval_seconds": 30}},
		{name: "targets 为 null", document: map[string]any{"targets": nil}},
		{name: "targets 为空数组", document: map[string]any{"targets": []any{}}},
	} {
		t.Run(test.name, func(t *testing.T) {
			manifestTestRequireLoadError(t, test.document, "targets must contain at least one target")
		})
	}

	for _, field := range []string{"project_id", "environment", "service"} {
		t.Run("缺少目标必要字段 "+field, func(t *testing.T) {
			dir := t.TempDir()
			document := manifestTestValidDocument(filepath.Join(dir, "metrics.json"), filepath.Join(dir, "service.log"))
			delete(manifestTestTarget(document), field)
			manifestTestRequireLoadError(t, document, field)
		})
	}

	t.Run("日志源缺少 log_path", func(t *testing.T) {
		dir := t.TempDir()
		document := manifestTestValidDocument(filepath.Join(dir, "metrics.json"), filepath.Join(dir, "service.log"))
		delete(manifestTestTarget(document)["node_log"].(map[string]any), "log_path")
		manifestTestRequireLoadError(t, document, "node_log.log_path")
	})
}

// TestManifestLoadRejectsInvalidTargetIdentity 验证项目、环境和空目标源的约束。
// TestManifestLoadRejectsNonRegularFile 确保目录等对象不会被当成清单读取。
func TestManifestLoadRejectsNonRegularFile(t *testing.T) {
	if _, err := LoadManifest(t.TempDir()); err == nil || !strings.Contains(err.Error(), "not a regular file") {
		t.Fatalf("目录应被 fd 类型校验拒绝，err=%v", err)
	}
}

func TestManifestLoadRejectsInvalidTargetIdentity(t *testing.T) {
	for _, projectID := range []int64{0, -1} {
		t.Run("非法 project_id", func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			manifestTestTarget(document)["project_id"] = projectID
			manifestTestRequireLoadError(t, document, "project_id must be positive")
		})
	}

	for _, environment := range []string{"", "staging", "PROD"} {
		t.Run("非法 environment", func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			manifestTestTarget(document)["environment"] = environment
			manifestTestRequireLoadError(t, document, "environment must be dev, test or prod")
		})
	}

	t.Run("目标没有任何采集源", func(t *testing.T) {
		document := map[string]any{
			"targets": []map[string]any{{
				"project_id":  int64(1),
				"environment": "dev",
				"service":     "order-api",
			}},
		}
		manifestTestRequireLoadError(t, document, "at least one of error_rate, backlog or node_log is required")
	})
}

// TestManifestLoadAcceptsSupportedEnvironments 验证三种受支持环境逐字可用。
func TestManifestLoadAcceptsSupportedEnvironments(t *testing.T) {
	for _, environment := range []string{"dev", "test", "prod"} {
		t.Run(environment, func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			manifestTestTarget(document)["environment"] = environment
			manifest := manifestTestRequireValid(t, document)
			if got := manifest.Targets[0].Environment; got != environment {
				t.Fatalf("环境 = %q，期望 %q", got, environment)
			}
		})
	}
}

// TestManifestLoadServiceValidation 验证空白、控制字符及 UTF-16 长度边界。
func TestManifestLoadServiceValidation(t *testing.T) {
	for _, test := range []struct {
		name    string
		service string
		wantErr string
	}{
		{name: "空服务名", service: "", wantErr: "service must not be blank"},
		{name: "仅空白服务名", service: " \t\r\n", wantErr: "service must not be blank"},
		{name: "服务名含换行控制字符", service: "order\napi", wantErr: "service must not contain control characters"},
		{name: "服务名含 NUL 控制字符", service: "order\x00api", wantErr: "service must not contain control characters"},
		{name: "65 个 ASCII 字符超长", service: strings.Repeat("s", 65), wantErr: "service must not exceed 64 UTF-16 code units"},
		{name: "33 个 emoji 为 66 个 UTF-16 代码单元", service: strings.Repeat("😀", 33), wantErr: "service must not exceed 64 UTF-16 code units"},
	} {
		t.Run(test.name, func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			manifestTestTarget(document)["service"] = test.service
			manifestTestRequireLoadError(t, document, test.wantErr)
		})
	}

	for _, test := range []struct {
		name    string
		service string
	}{
		{name: "64 个 ASCII 字符合法", service: strings.Repeat("s", 64)},
		{name: "32 个 emoji 恰好 64 个 UTF-16 代码单元", service: strings.Repeat("😀", 32)},
	} {
		t.Run(test.name, func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			manifestTestTarget(document)["service"] = test.service
			manifest := manifestTestRequireValid(t, document)
			if got := manifest.Targets[0].Service; got != test.service {
				t.Fatalf("服务名被改变：%q", got)
			}
		})
	}
}

// TestManifestLoadMetricSourceRequirements 验证指标源二选一和 json_field 路径。
func TestManifestLoadMetricSourceRequirements(t *testing.T) {
	t.Run("file 与 http_url 都缺失", func(t *testing.T) {
		document := manifestTestMetricOnlyDocument(t, "value")
		manifestTestTarget(document)["error_rate"] = map[string]any{"json_field": "value"}
		manifestTestRequireLoadError(t, document, "exactly one of file or http_url is required")
	})

	t.Run("file 与 http_url 同时配置", func(t *testing.T) {
		document := manifestTestMetricOnlyDocument(t, "value")
		metric := manifestTestTarget(document)["error_rate"].(map[string]any)
		metric["http_url"] = "http://127.0.0.1:8080/metrics"
		manifestTestRequireLoadError(t, document, "exactly one of file or http_url is required")
	})

	for _, field := range []string{".value", "value.", "queue..depth"} {
		t.Run("json_field 含空路径段", func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, field)
			manifestTestRequireLoadError(t, document, "contains an empty path segment")
		})
	}
}

// TestManifestLoadRejectsBacklogWithoutJSONField 验证积压指标必须明确选择字段。
func TestManifestLoadRejectsBacklogWithoutJSONField(t *testing.T) {
	for _, test := range []struct {
		name   string
		source func(string) map[string]any
	}{
		{
			name: "省略 json_field",
			source: func(path string) map[string]any {
				return map[string]any{"file": path}
			},
		},
		{
			name: "json_field 为空字符串",
			source: func(path string) map[string]any {
				return map[string]any{"file": path, "json_field": ""}
			},
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			path := filepath.Join(dir, "metrics.json")
			document := map[string]any{
				"targets": []map[string]any{{
					"project_id":  int64(1),
					"environment": "dev",
					"service":     "order-api",
					"backlog":     test.source(path),
				}},
			}
			manifestTestRequireLoadError(t, document, "json_field is required for backlog")
		})
	}
}

// TestManifestLoadErrorRateEmptyJSONFieldUsesRootCounts 验证空 json_field 会选择根对象计数模式。
func TestManifestLoadErrorRateEmptyJSONFieldUsesRootCounts(t *testing.T) {
	for _, test := range []struct {
		name         string
		explicitZero bool
	}{
		{name: "省略 json_field", explicitZero: false},
		{name: "显式空 json_field", explicitZero: true},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			metricPath := filepath.Join(dir, "counts.json")
			raw, err := json.Marshal(map[string]any{"error_count": 1, "total_count": 8})
			if err != nil {
				t.Fatalf("序列化根计数夹具失败：%v", err)
			}
			if err = os.WriteFile(metricPath, raw, 0o600); err != nil {
				t.Fatalf("写入根计数夹具失败：%v", err)
			}

			metric := map[string]any{"file": metricPath}
			if test.explicitZero {
				metric["json_field"] = ""
			}
			document := map[string]any{
				"targets": []map[string]any{{
					"project_id":  int64(9),
					"environment": "prod",
					"service":     "order-api",
					"error_rate":  metric,
				}},
			}
			manifest := manifestTestRequireValid(t, document)
			collector, err := NewCollector(manifest)
			if err != nil {
				t.Fatalf("构造采集器失败：%v", err)
			}
			// 固定时间和 ID，让测试结果只取决于本地 JSON 内容。
			collector.now = func() time.Time {
				return time.Date(2026, time.December, 16, 1, 2, 3, 0, time.UTC)
			}
			collector.newUUID = func() (string, error) {
				return "00000000-0000-4000-8000-000000000001", nil
			}
			observations, err := collector.Collect(context.Background())
			if err != nil {
				t.Fatalf("根计数采集失败：%v", err)
			}
			value := json.Number("12.5")
			want := []Observation{{
				ObservationID: "00000000-0000-4000-8000-000000000001",
				ProjectID:     9,
				Environment:   "prod",
				Service:       "order-api",
				Kind:          "error_rate",
				Value:         &value,
				ObservedAt:    "2026-12-16T01:02:03Z",
			}}
			if !reflect.DeepEqual(observations, want) {
				t.Fatalf("根计数观测不符合预期\n实际：%#v\n期望：%#v", observations, want)
			}
		})
	}
}

// TestManifestLoadRejectsInvalidSourcePaths 验证指标文件和日志路径必须干净且绝对。
func TestManifestLoadRejectsInvalidSourcePaths(t *testing.T) {
	for _, test := range []struct {
		name   string
		mutate func(map[string]any, string, string)
	}{
		{
			name: "指标 file 为相对路径",
			mutate: func(document map[string]any, _, _ string) {
				manifestTestTarget(document)["error_rate"].(map[string]any)["file"] = "metrics.json"
			},
		},
		{
			name: "指标 file 含父目录跳转",
			mutate: func(document map[string]any, metricPath, _ string) {
				manifestTestTarget(document)["error_rate"].(map[string]any)["file"] = manifestTestUncleanPath(metricPath)
			},
		},
		{
			name: "日志 log_path 为相对路径",
			mutate: func(document map[string]any, _, _ string) {
				manifestTestTarget(document)["node_log"].(map[string]any)["log_path"] = "service.log"
			},
		},
		{
			name: "日志 log_path 含父目录跳转",
			mutate: func(document map[string]any, _, logPath string) {
				manifestTestTarget(document)["node_log"].(map[string]any)["log_path"] = manifestTestUncleanPath(logPath)
			},
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			metricPath := filepath.Join(dir, "metrics.json")
			logPath := filepath.Join(dir, "service.log")
			document := manifestTestValidDocument(metricPath, logPath)
			test.mutate(document, metricPath, logPath)
			manifestTestRequireLoadError(t, document, "path must be non-empty, clean and absolute")
		})
	}
}

// TestManifestLoadLogValidation 验证日志正则和 max_chars 的默认值边界。
func TestManifestLoadLogValidation(t *testing.T) {
	for _, test := range []struct {
		name        string
		filterRegex string
		maxChars    int
		wantErr     string
	}{
		{name: "max_chars 最小值合法", maxChars: 1},
		{name: "max_chars 最大值及自定义正则合法", filterRegex: "(?i)error|fatal", maxChars: MaxLogChars},
		{name: "非法 filter_regex", filterRegex: "[", maxChars: 100, wantErr: "node_log.filter_regex is invalid"},
		{name: "max_chars 显式零非法", maxChars: 0, wantErr: "node_log.max_chars must be between"},
		{name: "max_chars 负数非法", maxChars: -1, wantErr: "node_log.max_chars must be between"},
		{name: "max_chars 超过上限", maxChars: MaxLogChars + 1, wantErr: "node_log.max_chars must be between"},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			document := manifestTestValidDocument(filepath.Join(dir, "metrics.json"), filepath.Join(dir, "service.log"))
			logSource := manifestTestTarget(document)["node_log"].(map[string]any)
			logSource["filter_regex"] = test.filterRegex
			logSource["max_chars"] = test.maxChars
			if test.wantErr != "" {
				manifestTestRequireLoadError(t, document, test.wantErr)
				return
			}
			manifest := manifestTestRequireValid(t, document)
			if got := manifest.Targets[0].NodeLog.MaxChars; got != test.maxChars {
				t.Fatalf("max_chars = %d，期望 %d", got, test.maxChars)
			}
		})
	}
}

// TestManifestLoadIntervalAndBufferBoundaries 验证显式零不会变成默认值，且上下界均正确。
func TestManifestLoadIntervalAndBufferBoundaries(t *testing.T) {
	for _, test := range []struct {
		name    string
		field   string
		value   int
		wantErr string
	}{
		{name: "间隔下限合法", field: "interval_seconds", value: 5},
		{name: "间隔上限合法", field: "interval_seconds", value: 3600},
		{name: "间隔显式零非法", field: "interval_seconds", value: 0, wantErr: "observation interval_seconds must be between 5 and 3600"},
		{name: "间隔低于下限", field: "interval_seconds", value: 4, wantErr: "observation interval_seconds must be between 5 and 3600"},
		{name: "间隔高于上限", field: "interval_seconds", value: 3601, wantErr: "observation interval_seconds must be between 5 and 3600"},
		{name: "缓冲下限合法", field: "max_buffered_items", value: 50},
		{name: "缓冲上限合法", field: "max_buffered_items", value: 5000},
		{name: "缓冲显式零非法", field: "max_buffered_items", value: 0, wantErr: "observation max_buffered_items must be between 50 and 5000"},
		{name: "缓冲低于下限", field: "max_buffered_items", value: 49, wantErr: "observation max_buffered_items must be between 50 and 5000"},
		{name: "缓冲高于上限", field: "max_buffered_items", value: 5001, wantErr: "observation max_buffered_items must be between 50 and 5000"},
	} {
		t.Run(test.name, func(t *testing.T) {
			document := manifestTestMetricOnlyDocument(t, "value")
			document[test.field] = test.value
			if test.wantErr != "" {
				manifestTestRequireLoadError(t, document, test.wantErr)
				return
			}
			manifest := manifestTestRequireValid(t, document)
			var got int
			if test.field == "interval_seconds" {
				got = manifest.IntervalSeconds
			} else {
				got = manifest.MaxBufferedItems
			}
			if got != test.value {
				t.Fatalf("%s = %d，期望 %d", test.field, got, test.value)
			}
		})
	}
}

// TestManifestLoadAcceptsLoopbackHTTPURLs 仅解析配置，不启动服务也不访问网络。
func TestManifestLoadAcceptsLoopbackHTTPURLs(t *testing.T) {
	for _, test := range []struct {
		name string
		url  string
	}{
		{name: "localhost", url: "http://localhost:8080/metrics"},
		{name: "IPv4 回环", url: "http://127.0.0.1:8080/metrics?window=1m"},
		{name: "IPv6 回环", url: "http://[::1]:8080/metrics"},
		{name: "回环 HTTPS", url: "https://localhost/metrics"},
	} {
		t.Run(test.name, func(t *testing.T) {
			document := manifestTestHTTPDocument(test.url)
			manifest := manifestTestRequireValid(t, document)
			if got := manifest.Targets[0].ErrorRate.HTTPURL; got != test.url {
				t.Fatalf("http_url = %q，期望 %q", got, test.url)
			}
		})
	}
}

// TestManifestLoadRejectsNonLoopbackHTTPURL 验证真实公网地址在配置阶段被拒绝。
func TestManifestLoadRejectsNonLoopbackHTTPURL(t *testing.T) {
	// 此处只调用 LoadManifest 做配置解析，绝不调用 Collect，因此不会访问公网。
	document := manifestTestHTTPDocument("https://8.8.8.8/observation/metrics")
	manifestTestRequireLoadError(t, document, "is not an allowed loopback host")
}

// TestManifestLoadRejectsUnsafeHTTPURLs 验证用户信息、片段及非 HTTP(S) 形式被拒绝。
func TestManifestLoadRejectsUnsafeHTTPURLs(t *testing.T) {
	for _, test := range []struct {
		name    string
		url     string
		wantErr string
	}{
		{name: "含 userinfo", url: "http://user:secret@localhost/metrics", wantErr: "must not contain userinfo, fragment or control characters"},
		{name: "含 fragment", url: "http://localhost/metrics#fragment", wantErr: "must not contain userinfo, fragment or control characters"},
		{name: "FTP scheme", url: "ftp://localhost/metrics", wantErr: "must be an absolute HTTP(S) URL"},
		{name: "缺少 scheme", url: "//localhost/metrics", wantErr: "must be an absolute HTTP(S) URL"},
		{name: "不透明 HTTP URL", url: "http:localhost/metrics", wantErr: "must be an absolute HTTP(S) URL"},
	} {
		t.Run(test.name, func(t *testing.T) {
			manifestTestRequireLoadError(t, manifestTestHTTPDocument(test.url), test.wantErr)
		})
	}
}

// TestManifestLoadRejectsUnknownFields 验证所有嵌套层级均启用未知字段检查。
func TestManifestLoadRejectsUnknownFields(t *testing.T) {
	for _, test := range []struct {
		name   string
		mutate func(map[string]any)
	}{
		{
			name: "根对象未知字段",
			mutate: func(document map[string]any) {
				document["unknown"] = true
			},
		},
		{
			name: "目标未知字段",
			mutate: func(document map[string]any) {
				manifestTestTarget(document)["unknown"] = true
			},
		},
		{
			name: "指标源未知字段",
			mutate: func(document map[string]any) {
				manifestTestTarget(document)["error_rate"].(map[string]any)["unknown"] = true
			},
		},
		{
			name: "日志源未知字段",
			mutate: func(document map[string]any) {
				manifestTestTarget(document)["node_log"].(map[string]any)["unknown"] = true
			},
		},
	} {
		t.Run(test.name, func(t *testing.T) {
			dir := t.TempDir()
			document := manifestTestValidDocument(filepath.Join(dir, "metrics.json"), filepath.Join(dir, "service.log"))
			test.mutate(document)
			manifestTestRequireLoadError(t, document, "unknown field")
		})
	}
}

// TestManifestLoadRejectsTrailingOrMalformedJSON 验证完整读取后必须到达 JSON EOF。
func TestManifestLoadRejectsTrailingOrMalformedJSON(t *testing.T) {
	t.Run("合法清单后尾随第二个 JSON", func(t *testing.T) {
		document := manifestTestMetricOnlyDocument(t, "value")
		raw, err := json.Marshal(document)
		if err != nil {
			t.Fatalf("序列化清单失败：%v", err)
		}
		raw = append(raw, '\n', '{', '}')
		path := manifestTestWriteRawManifest(t, raw)
		manifest, err := LoadManifest(path)
		if manifest != nil {
			t.Fatalf("尾随 JSON 时返回了清单：%#v", manifest)
		}
		if err == nil || !strings.Contains(err.Error(), "multiple JSON values are not allowed") {
			t.Fatalf("错误 = %v，期望拒绝多个 JSON 值", err)
		}
	})

	for _, test := range []struct {
		name string
		raw  string
	}{
		{name: "空文件", raw: ""},
		{name: "不完整 JSON", raw: `{"targets":[`},
		{name: "合法清单后尾随非法字符", raw: `{"targets":[]} trailing`},
	} {
		t.Run(test.name, func(t *testing.T) {
			path := manifestTestWriteRawManifest(t, []byte(test.raw))
			manifest, err := LoadManifest(path)
			if manifest != nil || err == nil {
				t.Fatalf("清单 = %#v，错误 = %v；期望严格解析失败", manifest, err)
			}
		})
	}
}

// manifestTestValidDocument 返回包含三类采集源的合法清单。
func manifestTestValidDocument(metricPath, logPath string) map[string]any {
	return map[string]any{
		"targets": []map[string]any{{
			"project_id":  int64(7),
			"environment": "dev",
			"service":     "order-api",
			"error_rate": map[string]any{
				"file":       metricPath,
				"json_field": "rolling.error_rate",
			},
			"backlog": map[string]any{
				"file":       metricPath,
				"json_field": "queue.depth",
			},
			"node_log": map[string]any{
				"log_path":     logPath,
				"filter_regex": "ERROR|WARN",
			},
		}},
	}
}

// manifestTestMetricOnlyDocument 返回仅含本地文件错误率源的合法清单。
func manifestTestMetricOnlyDocument(t *testing.T, jsonField string) map[string]any {
	t.Helper()
	return map[string]any{
		"targets": []map[string]any{{
			"project_id":  int64(1),
			"environment": "dev",
			"service":     "order-api",
			"error_rate": map[string]any{
				"file":       filepath.Join(t.TempDir(), "metrics.json"),
				"json_field": jsonField,
			},
		}},
	}
}

// manifestTestHTTPDocument 返回仅含回环候选地址的指标清单；helper 本身不访问该地址。
func manifestTestHTTPDocument(httpURL string) map[string]any {
	return map[string]any{
		"targets": []map[string]any{{
			"project_id":  int64(1),
			"environment": "dev",
			"service":     "order-api",
			"error_rate": map[string]any{
				"http_url":   httpURL,
				"json_field": "value",
			},
		}},
	}
}

// manifestTestTarget 取测试清单中的首个目标。
func manifestTestTarget(document map[string]any) map[string]any {
	return document["targets"].([]map[string]any)[0]
}

// manifestTestUncleanPath 显式保留父目录跳段，避免 filepath.Join 自动清理测试输入。
func manifestTestUncleanPath(path string) string {
	separator := string(filepath.Separator)
	return filepath.Dir(path) + separator + "child" + separator + ".." + separator + filepath.Base(path)
}

// manifestTestRequireValid 写入清单并要求严格解析成功。
func manifestTestRequireValid(t *testing.T, document map[string]any) *Manifest {
	t.Helper()
	path := manifestTestWriteManifest(t, document)
	manifest, err := LoadManifest(path)
	if err != nil {
		t.Fatalf("合法清单加载失败：%v", err)
	}
	if manifest == nil {
		t.Fatal("合法清单加载后返回 nil")
	}
	return manifest
}

// manifestTestRequireLoadError 写入清单并要求错误包含稳定的可观测诊断。
func manifestTestRequireLoadError(t *testing.T, document map[string]any, wantSubstring string) {
	t.Helper()
	path := manifestTestWriteManifest(t, document)
	manifest, err := LoadManifest(path)
	if manifest != nil {
		t.Fatalf("非法清单加载成功：%#v", manifest)
	}
	if err == nil {
		t.Fatal("非法清单加载成功，期望错误")
	}
	if !strings.Contains(err.Error(), wantSubstring) {
		t.Fatalf("错误 = %q，期望包含 %q", err, wantSubstring)
	}
}

// manifestTestWriteManifest 使用 encoding/json 转义 Windows 路径，再实际写入临时清单。
func manifestTestWriteManifest(t *testing.T, document map[string]any) string {
	t.Helper()
	raw, err := json.Marshal(document)
	if err != nil {
		t.Fatalf("序列化测试清单失败：%v", err)
	}
	return manifestTestWriteRawManifest(t, raw)
}

// manifestTestWriteRawManifest 在独立临时目录写入原始 JSON。
func manifestTestWriteRawManifest(t *testing.T, raw []byte) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "manifest.json")
	if err := os.WriteFile(path, raw, 0o600); err != nil {
		t.Fatalf("写入临时清单失败：%v", err)
	}
	return path
}
