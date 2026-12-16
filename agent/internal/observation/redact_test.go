package observation

import (
	"strings"
	"testing"
	"unicode/utf8"
)

// TestRedactMatchesServerRules 验证与服务端一致的替换顺序和占位符。
func TestRedactMatchesServerRules(t *testing.T) {
	input := "磁盘写满 password=s3cret token:abc Bearer super-token " +
		"https://user:s3cret-url@example.test/path 11111111-1111-1111-1111-111111111111 " + strings.Repeat("f", 40)
	want := "磁盘写满 password=[secret] token=[secret] Bearer [secret] " +
		"https://[secret]@example.test/path [id] [commit]"
	if got := Redact(input, MaxLogChars); got != want {
		t.Fatalf("Redact() = %q, want %q", got, want)
	}
}

// TestRedactSecretVariantsAndBearerOrder 防止先做键值替换导致 Bearer 后半段泄漏。
func TestRedactSecretVariantsAndBearerOrder(t *testing.T) {
	input := "PassWd : hunter2 API_KEY:abc api-key=def apikey:ghi secret=xyz"
	want := "PassWd=[secret] API_KEY=[secret] api-key=[secret] apikey=[secret] secret=[secret]"
	if got := Redact(input, MaxLogChars); got != want {
		t.Fatalf("Redact() variants = %q, want %q", got, want)
	}
	if got := Redact("token=Bearer abc", MaxLogChars); got != "token=[secret] [secret]" || strings.Contains(got, "abc") {
		t.Fatalf("Redact() Bearer order = %q", got)
	}
}

// TestRedactQuotedJSONSecrets 额外保护常见结构化日志，不依赖服务端再次命中秘密。
func TestRedactQuotedJSONSecrets(t *testing.T) {
	input := `ERROR {"password":"hunter2","token":"abc","api_key" : "left\" right","secret":42,"ok":"visible"}`
	want := `ERROR {"password":"[secret]","token":"[secret]","api_key" : "[secret]","secret":"[secret]","ok":"visible"}`
	got := Redact(input, MaxLogChars)
	if got != want || strings.Contains(got, "hunter2") || strings.Contains(got, "left") {
		t.Fatalf("Redact() JSON = %q, want %q", got, want)
	}
	if twice := Redact(got, MaxLogChars); twice != got {
		t.Fatalf("Redact() JSON 二次脱敏不幂等: first=%q second=%q", got, twice)
	}
}

// TestRedactControlCharacters 验证换行保留、其他控制字符清洗以及连续空格归一化。
func TestRedactControlCharacters(t *testing.T) {
	if got := Redact("\tA\x00\x7f  B\r\nC\nD", MaxLogChars); got != "A B\nC\nD" {
		t.Fatalf("Redact() controls = %q", got)
	}
	if got := Redact("\x00\t\r\n", MaxLogChars); got != "" {
		t.Fatalf("Redact() blank = %q, want empty", got)
	}
}

// TestRedactPEMPrivateKeys 使用虚构私钥文本验证完整、多块和未闭合块均不会离站。
func TestRedactPEMPrivateKeys(t *testing.T) {
	input := "before\n-----BEGIN RSA PRIVATE KEY-----\nNOT-A-REAL-KEY\n-----END RSA PRIVATE KEY-----\n" +
		"middle\n-----BEGIN PRIVATE KEY-----\nALSO-FAKE\n-----END PRIVATE KEY-----\nafter"
	want := "before\n[private-key-redacted]\nmiddle\n[private-key-redacted]\nafter"
	got := Redact(input, MaxLogChars)
	if got != want || strings.Contains(got, "NOT-A-REAL-KEY") {
		t.Fatalf("Redact() PEM = %q, want %q", got, want)
	}
	unterminated := "start\n-----BEGIN OPENSSH PRIVATE KEY-----\nUNTERMINATED-FAKE-KEY"
	if got = Redact(unterminated, MaxLogChars); got != "start\n[private-key-redacted]" || strings.Contains(got, "FAKE-KEY") {
		t.Fatalf("Redact() unterminated PEM = %q", got)
	}
}

// TestRedactTruncatesAfterSecretsAtRuneBoundary 验证先脱敏后按 rune 保留尾部。
func TestRedactTruncatesAfterSecretsAtRuneBoundary(t *testing.T) {
	secretInput := "prefix password=" + strings.Repeat("s", 500)
	if got := Redact(secretInput, 400); got != "prefix password=[secret]" {
		t.Fatalf("Redact() long secret = %q", got)
	}
	exact := strings.Repeat("界", 400)
	if got := Redact(exact, 400); got != exact {
		t.Fatal("400 个 rune/UTF-16 代码单元的中文文本不应被截断")
	}
	mixedExact := strings.Repeat("界", 398) + "🙂"
	if got := Redact(mixedExact, 400); got != mixedExact {
		t.Fatal("399 个 rune、400 个 UTF-16 代码单元的混合文本不应被截断")
	}
	over := strings.Repeat("a", 400) + "🙂"
	want := strings.Repeat("a", 398) + "🙂"
	got := Redact(over, 400)
	if got != want || utf8.RuneCountInString(got) != 399 || !utf8.ValidString(got) {
		t.Fatalf("Redact() rune/UTF-16 边界错误: runes=%d equal=%v valid=%v",
			utf8.RuneCountInString(got), got == want, utf8.ValidString(got))
	}
	// Java 对 emoji 计两个 UTF-16 代码单元；节点必须在不切开 rune 的前提下再缩短到契约内。
	got = Redact(strings.Repeat("🙂", MaxLogChars), MaxLogChars)
	if utf8.RuneCountInString(got) != MaxLogChars/2 || !utf8.ValidString(got) {
		t.Fatalf("Redact() emoji UTF-16 上限不符合服务端契约: runes=%d", utf8.RuneCountInString(got))
	}
}

// TestRedactSHAAndUUIDBoundaries 固定 40 位 SHA 的单词边界，并验证二次脱敏不泄露。
func TestRedactSHAAndUUIDBoundaries(t *testing.T) {
	sha := strings.Repeat("a", 40)
	if got := Redact("("+sha+")", MaxLogChars); got != "([commit])" {
		t.Fatalf("Redact() SHA = %q", got)
	}
	for _, untouched := range []string{strings.Repeat("a", 41), "x" + sha, sha + "_"} {
		if got := Redact(untouched, MaxLogChars); got != untouched {
			t.Fatalf("Redact() 不应替换 SHA 边界外文本 %q，得到 %q", untouched, got)
		}
	}
	combined := "ERROR token=abc https://u:p@example.test 123e4567-e89b-12d3-a456-426614174000"
	once := Redact(combined, MaxLogChars)
	if twice := Redact(once, MaxLogChars); twice != once || strings.Contains(twice, "abc") {
		t.Fatalf("Redact() 二次结果 = %q，首次 = %q", twice, once)
	}
}
