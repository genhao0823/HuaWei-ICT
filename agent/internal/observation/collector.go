package observation

import (
	"bytes"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"os"
	"regexp"
	"strings"
	"time"
)

const maxLogReadBytes = int64(64 * 1024)
const logAnchorBytes = int64(64)

var defaultLogFilter = regexp.MustCompile(`ERROR|FATAL|PANIC|Exception`)

// Observation 的 JSON 字段与 ProjectObservationService.Observation 逐字对齐。
type Observation struct {
	ObservationID string       `json:"observationId"`
	ProjectID     int64        `json:"projectId"`
	Environment   string       `json:"environment"`
	Service       string       `json:"service"`
	Kind          string       `json:"kind"`
	Value         *json.Number `json:"value"`
	Text          *string      `json:"text"`
	ObservedAt    string       `json:"observedAt"`
}

type logReadState struct {
	info    os.FileInfo
	offset  int64
	pending []byte
	anchor  []byte
}

// Collector 每次产生不可变观测快照；进入上报队列后不再修改其 ID、时间或内容。
type Collector struct {
	manifest   *Manifest
	httpClient *http.Client
	now        func() time.Time
	newUUID    func() (string, error)
	logStates  map[int]*logReadState
}

// NewCollector 构造本机采集器；回环 HTTP 不经过代理、不跟随重定向，并固定访问回环地址。
func NewCollector(manifest *Manifest) (*Collector, error) {
	if manifest == nil {
		return nil, errors.New("observation manifest is required")
	}
	// 通过公开结构体构造的测试/嵌入调用也享有默认值；文件清单的显式 0 已在 LoadManifest 拒绝。
	if manifest.IntervalSeconds == 0 {
		manifest.IntervalSeconds = DefaultIntervalSeconds
	}
	if manifest.MaxBufferedItems == 0 {
		manifest.MaxBufferedItems = DefaultMaxBufferedItems
	}
	for index := range manifest.Targets {
		if manifest.Targets[index].NodeLog != nil && manifest.Targets[index].NodeLog.MaxChars == 0 {
			manifest.Targets[index].NodeLog.MaxChars = DefaultMaxLogChars
		}
	}
	if err := manifest.validate(); err != nil {
		return nil, err
	}
	dialer := &net.Dialer{Timeout: 3 * time.Second}
	transport := &http.Transport{
		Proxy:                 nil,
		ResponseHeaderTimeout: 3 * time.Second,
		TLSHandshakeTimeout:   3 * time.Second,
		DialContext: func(ctx context.Context, network, address string) (net.Conn, error) {
			host, port, err := net.SplitHostPort(address)
			if err != nil {
				return nil, err
			}
			switch strings.ToLower(host) {
			case "localhost":
				// 不信任可配置的本机 hosts 解析结果，localhost 固定拨 IPv4 回环。
				host = "127.0.0.1"
			case "127.0.0.1", "::1":
			default:
				return nil, fmt.Errorf("collector refused non-loopback dial host %q", host)
			}
			return dialer.DialContext(ctx, network, net.JoinHostPort(host, port))
		},
	}
	return &Collector{
		manifest: manifest,
		httpClient: &http.Client{
			Transport: transport,
			Timeout:   3 * time.Second,
			CheckRedirect: func(_ *http.Request, _ []*http.Request) error {
				return http.ErrUseLastResponse
			},
		},
		now:       time.Now,
		newUUID:   randomUUIDv4,
		logStates: make(map[int]*logReadState),
	}, nil
}

// Collect 采集一轮所有目标；单源失败不会取消其他源，返回部分结果及聚合错误。
func (c *Collector) Collect(ctx context.Context) ([]Observation, error) {
	observedAt := c.now().UTC().Truncate(time.Second).Format(time.RFC3339)
	result := make([]Observation, 0)
	problems := make([]error, 0)
	for index := range c.manifest.Targets {
		target := &c.manifest.Targets[index]
		if err := ctx.Err(); err != nil {
			problems = append(problems, err)
			break
		}
		if target.ErrorRate != nil {
			value, err := c.collectMetric(ctx, target.ErrorRate, true)
			if err != nil {
				problems = append(problems, fmt.Errorf("target %d error_rate: %w", index, err))
			} else if item, err := c.newObservation(*target, "error_rate", &value, nil, observedAt); err != nil {
				problems = append(problems, err)
			} else {
				result = append(result, item)
			}
		}
		if target.Backlog != nil {
			value, err := c.collectMetric(ctx, target.Backlog, false)
			if err != nil {
				problems = append(problems, fmt.Errorf("target %d backlog: %w", index, err))
			} else if item, err := c.newObservation(*target, "backlog", &value, nil, observedAt); err != nil {
				problems = append(problems, err)
			} else {
				result = append(result, item)
			}
		}
		if target.NodeLog != nil {
			text, err := c.collectLog(index, target.NodeLog)
			if err != nil {
				problems = append(problems, fmt.Errorf("target %d node_log: %w", index, err))
			} else if text != "" {
				item, err := c.newObservation(*target, "node_log", nil, &text, observedAt)
				if err != nil {
					problems = append(problems, err)
				} else {
					result = append(result, item)
				}
			}
		}
	}
	return result, errors.Join(problems...)
}

func (c *Collector) newObservation(target Target, kind string, value *json.Number, text *string, observedAt string) (Observation, error) {
	id, err := c.newUUID()
	if err != nil {
		return Observation{}, fmt.Errorf("generate observation UUID: %w", err)
	}
	return Observation{
		ObservationID: id, ProjectID: target.ProjectID, Environment: target.Environment,
		Service: target.Service, Kind: kind, Value: value, Text: text, ObservedAt: observedAt,
	}, nil
}

// randomUUIDv4 按 RFC 4122 设置 version=4 与 variant=10，仅使用 crypto/rand。
func randomUUIDv4() (string, error) {
	var raw [16]byte
	if _, err := io.ReadFull(rand.Reader, raw[:]); err != nil {
		return "", err
	}
	raw[6] = (raw[6] & 0x0f) | 0x40
	raw[8] = (raw[8] & 0x3f) | 0x80
	encoded := hex.EncodeToString(raw[:])
	return encoded[0:8] + "-" + encoded[8:12] + "-" + encoded[12:16] + "-" +
		encoded[16:20] + "-" + encoded[20:32], nil
}

func (c *Collector) collectMetric(ctx context.Context, source *MetricSource, errorRate bool) (json.Number, error) {
	root, err := c.loadSourceJSON(ctx, source)
	if err != nil {
		return "", err
	}
	selected := root
	if source.JSONField != "" {
		selected, err = lookupJSONField(root, source.JSONField)
		if err != nil {
			return "", err
		}
	}
	if errorRate {
		if number, ok := selected.(json.Number); ok {
			return parseBoundedNumber(number, big.NewRat(100, 1), 6, false)
		}
		counts, ok := selected.(map[string]any)
		if !ok {
			return "", errors.New("error_rate source must be a number or an object with error_count/total_count")
		}
		errorCount, errorOK := counts["error_count"].(json.Number)
		totalCount, totalOK := counts["total_count"].(json.Number)
		if !errorOK || !totalOK {
			return "", errors.New("error_count and total_count must both be JSON numbers")
		}
		return percentageFromCounts(errorCount, totalCount)
	}
	number, ok := selected.(json.Number)
	if !ok {
		return "", errors.New("backlog json_field must select a JSON number")
	}
	return parseBoundedNumber(number, big.NewRat(1_000_000_000, 1), 0, true)
}

func lookupJSONField(root any, path string) (any, error) {
	current := root
	for _, part := range strings.Split(path, ".") {
		object, ok := current.(map[string]any)
		if !ok {
			return nil, fmt.Errorf("json_field %q traverses a non-object at %q", path, part)
		}
		current, ok = object[part]
		if !ok {
			return nil, fmt.Errorf("json_field %q is missing at %q", path, part)
		}
	}
	return current, nil
}

func (c *Collector) loadSourceJSON(ctx context.Context, source *MetricSource) (any, error) {
	var raw []byte
	var err error
	if source.File != "" {
		raw, err = readFileAtMost(source.File, defaultSourceBytes)
	} else {
		request, requestErr := http.NewRequestWithContext(ctx, http.MethodGet, source.HTTPURL, nil)
		if requestErr != nil {
			return nil, requestErr
		}
		request.Header.Set("Accept", "application/json")
		response, requestErr := c.httpClient.Do(request)
		if requestErr != nil {
			return nil, requestErr
		}
		defer response.Body.Close()
		if response.StatusCode < 200 || response.StatusCode > 299 {
			return nil, fmt.Errorf("metric endpoint returned HTTP %d", response.StatusCode)
		}
		raw, err = readAtMost(response.Body, defaultSourceBytes)
	}
	if err != nil {
		return nil, err
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	decoder.UseNumber()
	var value any
	if err = decoder.Decode(&value); err != nil {
		return nil, err
	}
	if err = requireJSONEOF(decoder); err != nil {
		return nil, err
	}
	return value, nil
}

func (c *Collector) collectLog(index int, source *LogSource) (string, error) {
	file, info, err := openRegularFile(source.LogPath)
	if err != nil {
		return "", err
	}
	defer file.Close()
	previous := c.logStates[index]
	start := int64(0)
	var pending []byte
	continuing := previous != nil && os.SameFile(previous.info, info) && info.Size() >= previous.offset &&
		logAnchorMatches(file, previous)
	if continuing {
		start = previous.offset
		pending = previous.pending
	}
	// 单次只读最新有界字节；跳到大文件尾部时丢弃首个不完整行。
	truncatedBeginning := false
	if info.Size()-start > maxLogReadBytes {
		start = info.Size() - maxLogReadBytes
		pending = nil
		truncatedBeginning = true
	}
	if start == info.Size() {
		// 即使当前没有完整新增内容，也记录 truncate 到 0 或轮转后的新文件身份。
		state := &logReadState{info: info, offset: info.Size(), pending: pending}
		if continuing {
			state.anchor = previous.anchor
		}
		c.logStates[index] = state
		return "", nil
	}
	if _, err = file.Seek(start, io.SeekStart); err != nil {
		return "", err
	}
	data, err := readAtMost(file, info.Size()-start)
	if err != nil {
		return "", err
	}
	anchor, err := readLogAnchor(file, info.Size())
	if err != nil {
		return "", err
	}
	state := &logReadState{info: info, offset: info.Size(), anchor: anchor}
	if truncatedBeginning {
		if newline := bytes.IndexByte(data, '\n'); newline >= 0 {
			data = data[newline+1:]
		} else {
			data = nil
		}
	}
	combined := make([]byte, 0, len(pending)+len(data))
	combined = append(combined, pending...)
	combined = append(combined, data...)
	lines := bytes.Split(combined, []byte{'\n'})
	state.pending = append([]byte(nil), lines[len(lines)-1]...)
	if int64(len(state.pending)) > maxLogReadBytes {
		state.pending = state.pending[len(state.pending)-int(maxLogReadBytes):]
	}
	c.logStates[index] = state
	filter := defaultLogFilter
	if source.FilterRegex != "" {
		filter, err = regexp.Compile(source.FilterRegex)
		if err != nil {
			return "", err
		}
	}
	matched := make([]string, 0)
	for _, rawLine := range lines[:len(lines)-1] {
		line := string(rawLine)
		if filter.MatchString(line) {
			matched = append(matched, line)
		}
	}
	if len(matched) == 0 {
		return "", nil
	}
	return Redact(strings.Join(matched, "\n"), source.MaxChars), nil
}

// logAnchorMatches 用上次 EOF 前的内容识别“同 inode 截断后已重新写长”的 copytruncate。
func logAnchorMatches(file *os.File, previous *logReadState) bool {
	if len(previous.anchor) == 0 {
		return true
	}
	current := make([]byte, len(previous.anchor))
	if _, err := file.ReadAt(current, previous.offset-int64(len(current))); err != nil {
		return false
	}
	return bytes.Equal(current, previous.anchor)
}

// readLogAnchor 只保留 EOF 邻域的有界内容，不在内存中扫描或缓存完整历史日志。
func readLogAnchor(file *os.File, offset int64) ([]byte, error) {
	length := offset
	if length > logAnchorBytes {
		length = logAnchorBytes
	}
	anchor := make([]byte, int(length))
	if length == 0 {
		return anchor, nil
	}
	_, err := file.ReadAt(anchor, offset-length)
	return anchor, err
}
