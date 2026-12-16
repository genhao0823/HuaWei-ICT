// Package observation 采集节点本地应用运行观测，并以有界、幂等方式上报中控。
package observation

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/url"
	"path/filepath"
	"regexp"
	"strings"
	"unicode"
	"unicode/utf16"
)

const (
	// DefaultIntervalSeconds 是未配置采集间隔时的默认值。
	DefaultIntervalSeconds = 30
	// DefaultMaxBufferedItems 是默认的节点内存队列容量。
	DefaultMaxBufferedItems = 200
	// DefaultMaxLogChars 是单条节点日志观测的默认 rune 上限。
	DefaultMaxLogChars = 2000
	// MaxLogChars 与服务端 node_log 文本上限保持一致。
	MaxLogChars = 4000
	// defaultSourceBytes 同时限制本地 JSON 与回环 HTTP 响应，避免异常端点耗尽内存。
	defaultSourceBytes = 256 * 1024
	manifestBytes      = 1024 * 1024
)

// Manifest 描述一次节点级应用观测任务；所有字段已在启动时校验。
type Manifest struct {
	IntervalSeconds  int      `json:"interval_seconds"`
	MaxBufferedItems int      `json:"max_buffered_items"`
	Targets          []Target `json:"targets"`
}

// Target 是同一项目、环境、服务下的一组采集源，至少启用一种。
type Target struct {
	ProjectID   int64         `json:"project_id"`
	Environment string        `json:"environment"`
	Service     string        `json:"service"`
	ErrorRate   *MetricSource `json:"error_rate,omitempty"`
	Backlog     *MetricSource `json:"backlog,omitempty"`
	NodeLog     *LogSource    `json:"node_log,omitempty"`
}

// MetricSource 从本地 JSON 文件或本机回环 HTTP JSON 端点读取数值。
// ErrorRate 的 JSONField 为空时，从根对象的 error_count/total_count 计算百分比；
// 指向对象时，也可从该对象的这两个字段计算百分比。
type MetricSource struct {
	File      string `json:"file,omitempty"`
	HTTPURL   string `json:"http_url,omitempty"`
	JSONField string `json:"json_field,omitempty"`
}

// LogSource 增量读取一个干净绝对路径下的日志文件。
type LogSource struct {
	LogPath     string `json:"log_path"`
	FilterRegex string `json:"filter_regex,omitempty"`
	MaxChars    int    `json:"max_chars"`
}

type manifestWire struct {
	IntervalSeconds  *int         `json:"interval_seconds"`
	MaxBufferedItems *int         `json:"max_buffered_items"`
	Targets          []targetWire `json:"targets"`
}

type targetWire struct {
	ProjectID   int64          `json:"project_id"`
	Environment string         `json:"environment"`
	Service     string         `json:"service"`
	ErrorRate   *MetricSource  `json:"error_rate"`
	Backlog     *MetricSource  `json:"backlog"`
	NodeLog     *logSourceWire `json:"node_log"`
}

type logSourceWire struct {
	LogPath     string `json:"log_path"`
	FilterRegex string `json:"filter_regex"`
	MaxChars    *int   `json:"max_chars"`
}

// LoadManifest 严格解析本地清单；未知字段、尾随 JSON 和非法值均导致启动失败。
func LoadManifest(path string) (*Manifest, error) {
	if err := cleanAbsolutePath(path); err != nil {
		return nil, fmt.Errorf("observation manifest: %w", err)
	}
	raw, err := readFileAtMost(path, manifestBytes)
	if err != nil {
		return nil, fmt.Errorf("read observation manifest: %w", err)
	}
	var wire manifestWire
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.DisallowUnknownFields()
	if err = decoder.Decode(&wire); err != nil {
		return nil, fmt.Errorf("decode observation manifest: %w", err)
	}
	if err = requireJSONEOF(decoder); err != nil {
		return nil, fmt.Errorf("decode observation manifest: %w", err)
	}
	manifest := &Manifest{
		IntervalSeconds:  DefaultIntervalSeconds,
		MaxBufferedItems: DefaultMaxBufferedItems,
		Targets:          make([]Target, 0, len(wire.Targets)),
	}
	if wire.IntervalSeconds != nil {
		manifest.IntervalSeconds = *wire.IntervalSeconds
	}
	if wire.MaxBufferedItems != nil {
		manifest.MaxBufferedItems = *wire.MaxBufferedItems
	}
	for _, item := range wire.Targets {
		target := Target{
			ProjectID: item.ProjectID, Environment: item.Environment, Service: item.Service,
			ErrorRate: item.ErrorRate, Backlog: item.Backlog,
		}
		if item.NodeLog != nil {
			target.NodeLog = &LogSource{
				LogPath: item.NodeLog.LogPath, FilterRegex: item.NodeLog.FilterRegex,
				MaxChars: DefaultMaxLogChars,
			}
			if item.NodeLog.MaxChars != nil {
				target.NodeLog.MaxChars = *item.NodeLog.MaxChars
			}
		}
		manifest.Targets = append(manifest.Targets, target)
	}
	if err = manifest.validate(); err != nil {
		return nil, err
	}
	return manifest, nil
}

func (m *Manifest) validate() error {
	if m == nil {
		return errors.New("observation manifest is required")
	}
	if m.IntervalSeconds < 5 || m.IntervalSeconds > 3600 {
		return fmt.Errorf("observation interval_seconds must be between 5 and 3600, got %d", m.IntervalSeconds)
	}
	if m.MaxBufferedItems < 50 || m.MaxBufferedItems > 5000 {
		return fmt.Errorf("observation max_buffered_items must be between 50 and 5000, got %d", m.MaxBufferedItems)
	}
	if len(m.Targets) == 0 {
		return errors.New("observation targets must contain at least one target")
	}
	for index := range m.Targets {
		if err := validateTarget(&m.Targets[index]); err != nil {
			return fmt.Errorf("observation targets[%d]: %w", index, err)
		}
	}
	return nil
}

func validateTarget(target *Target) error {
	if target.ProjectID < 1 {
		return errors.New("project_id must be positive")
	}
	switch target.Environment {
	case "dev", "test", "prod":
	default:
		return fmt.Errorf("environment must be dev, test or prod, got %q", target.Environment)
	}
	if strings.TrimSpace(target.Service) == "" {
		return errors.New("service must not be blank")
	}
	for _, r := range target.Service {
		if unicode.IsControl(r) {
			return errors.New("service must not contain control characters")
		}
	}
	// Java String.length 按 UTF-16 代码单元计数；对齐服务端的 64 上限，避免 emoji 边界不一致。
	if len(utf16.Encode([]rune(target.Service))) > 64 {
		return errors.New("service must not exceed 64 UTF-16 code units")
	}
	if target.ErrorRate == nil && target.Backlog == nil && target.NodeLog == nil {
		return errors.New("at least one of error_rate, backlog or node_log is required")
	}
	if target.ErrorRate != nil {
		if err := validateMetricSource(target.ErrorRate, false); err != nil {
			return fmt.Errorf("error_rate: %w", err)
		}
	}
	if target.Backlog != nil {
		if err := validateMetricSource(target.Backlog, true); err != nil {
			return fmt.Errorf("backlog: %w", err)
		}
	}
	if target.NodeLog != nil {
		if err := cleanAbsolutePath(target.NodeLog.LogPath); err != nil {
			return fmt.Errorf("node_log.log_path: %w", err)
		}
		if target.NodeLog.MaxChars < 1 || target.NodeLog.MaxChars > MaxLogChars {
			return fmt.Errorf("node_log.max_chars must be between 1 and %d", MaxLogChars)
		}
		if target.NodeLog.FilterRegex != "" {
			if _, err := regexp.Compile(target.NodeLog.FilterRegex); err != nil {
				return fmt.Errorf("node_log.filter_regex is invalid: %w", err)
			}
		}
	}
	return nil
}

func validateMetricSource(source *MetricSource, fieldRequired bool) error {
	if (source.File == "") == (source.HTTPURL == "") {
		return errors.New("exactly one of file or http_url is required")
	}
	if fieldRequired && source.JSONField == "" {
		return errors.New("json_field is required for backlog")
	}
	if source.JSONField != "" {
		for _, part := range strings.Split(source.JSONField, ".") {
			if part == "" {
				return fmt.Errorf("json_field %q contains an empty path segment", source.JSONField)
			}
		}
	}
	if source.File != "" {
		if err := cleanAbsolutePath(source.File); err != nil {
			return fmt.Errorf("file: %w", err)
		}
		return nil
	}
	parsed, err := url.Parse(source.HTTPURL)
	if err != nil {
		return fmt.Errorf("http_url is invalid: %w", err)
	}
	if (parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Host == "" || parsed.Opaque != "" {
		return errors.New("http_url must be an absolute HTTP(S) URL")
	}
	if parsed.User != nil || parsed.Fragment != "" || strings.ContainsFunc(source.HTTPURL, unicode.IsControl) {
		return errors.New("http_url must not contain userinfo, fragment or control characters")
	}
	host := strings.ToLower(parsed.Hostname())
	if host != "127.0.0.1" && host != "::1" && host != "localhost" {
		return fmt.Errorf("http_url host %q is not an allowed loopback host", parsed.Hostname())
	}
	return nil
}

func cleanAbsolutePath(path string) error {
	if path == "" || !filepath.IsAbs(path) || filepath.Clean(path) != path {
		return errors.New("path must be non-empty, clean and absolute")
	}
	return nil
}

func readFileAtMost(path string, limit int64) ([]byte, error) {
	file, _, err := openRegularFile(path)
	if err != nil {
		return nil, err
	}
	defer file.Close()
	return readAtMost(file, limit)
}

func readAtMost(reader io.Reader, limit int64) ([]byte, error) {
	raw, err := io.ReadAll(io.LimitReader(reader, limit+1))
	if err != nil {
		return nil, err
	}
	if int64(len(raw)) > limit {
		return nil, fmt.Errorf("content exceeds %d bytes", limit)
	}
	return raw, nil
}

func requireJSONEOF(decoder *json.Decoder) error {
	var extra any
	if err := decoder.Decode(&extra); !errors.Is(err, io.EOF) {
		if err == nil {
			return errors.New("multiple JSON values are not allowed")
		}
		return err
	}
	return nil
}
