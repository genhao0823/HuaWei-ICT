package observation

import (
	"regexp"
	"strings"
)

var (
	pemKeyBlock = regexp.MustCompile(`(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?-----END [A-Z0-9 ]*PRIVATE KEY-----`)
	// 未闭合私钥同样不能离站；从块头到末尾整体折叠。
	unterminatedPEMKey = regexp.MustCompile(`(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*`)
	bearerSecret       = regexp.MustCompile(`(?i)bearer\s+\S+`)
	namedSecret        = regexp.MustCompile(`(?i)(password|passwd|token|api[_-]?key|secret)\s*[=:]\s*\S+`)
	// JSON 密钥额外覆盖带引号键名、转义字符串、数字等裸值及键值间空白。
	jsonSecret      = regexp.MustCompile(`(?i)("(?:password|passwd|token|api[_-]?key|secret)"\s*:\s*)(?:"(?:\\.|[^"\\])*"|[^\s,}\]]+)`)
	urlUserinfo     = regexp.MustCompile(`://[^/\s:]+:[^/\s@]+@`)
	uuidText        = regexp.MustCompile(`[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}`)
	shaText         = regexp.MustCompile(`\b[0-9a-fA-F]{40}\b`)
	controlExceptLF = regexp.MustCompile(`[\x00-\x09\x0B\x0C\x0E-\x1F\x7F]+`)
	repeatedSpaces  = regexp.MustCompile(` {2,}`)
)

// Redact 在节点日志离站前清理密钥与标识，并保留最新、至多 limit 个 Unicode 字符。
// 截断永远发生在全部替换之后，且按 rune 而非字节切片，避免残留半截口令或损坏中文。
// 同时限制 Java UTF-16 代码单元数，确保大量非 BMP 字符也不会超过服务端的 4000 长度上限。
func Redact(text string, limit int) string {
	if limit <= 0 {
		limit = DefaultMaxLogChars
	}
	if limit > MaxLogChars {
		limit = MaxLogChars
	}
	// 先统一换行，再清洗其余控制字符；换行保留用于关联连续错误片段。
	value := strings.ReplaceAll(text, "\r\n", "\n")
	value = strings.ReplaceAll(value, "\r", "\n")
	value = strings.ToValidUTF8(value, "�")
	value = controlExceptLF.ReplaceAllString(value, " ")
	value = pemKeyBlock.ReplaceAllString(value, "[private-key-redacted]")
	value = unterminatedPEMKey.ReplaceAllString(value, "[private-key-redacted]")
	value = bearerSecret.ReplaceAllString(value, "Bearer [secret]")
	value = namedSecret.ReplaceAllString(value, "$1=[secret]")
	value = jsonSecret.ReplaceAllString(value, `${1}"[secret]"`)
	value = urlUserinfo.ReplaceAllString(value, "://[secret]@")
	value = uuidText.ReplaceAllString(value, "[id]")
	value = shaText.ReplaceAllString(value, "[commit]")
	value = strings.TrimSpace(value)
	value = repeatedSpaces.ReplaceAllString(value, " ")
	runes := []rune(value)
	start := 0
	if len(runes) > limit {
		start = len(runes) - limit
	}
	utf16Units := 0
	for _, r := range runes[start:] {
		utf16Units++
		if r > 0xffff {
			utf16Units++
		}
	}
	for utf16Units > limit && start < len(runes) {
		r := runes[start]
		start++
		utf16Units--
		if r > 0xffff {
			utf16Units--
		}
	}
	return string(runes[start:])
}
