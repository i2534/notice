package handlers

import (
	"strings"
	"testing"
	"unicode/utf8"
)

func TestContainsPathTraversal(t *testing.T) {
	tests := []struct {
		s    string
		want bool
	}{
		{"a/b", false},
		{"..", true},
		{"a/../b", true},
		{"topic", false},
		{"\\windows", true},
		{"", false},
	}
	for _, tt := range tests {
		if got := ContainsPathTraversal(tt.s); got != tt.want {
			t.Errorf("ContainsPathTraversal(%q) = %v, want %v", tt.s, got, tt.want)
		}
	}
}

func TestValidateTopic(t *testing.T) {
	tests := []struct {
		topic  string
		maxLen int
		ok     bool
	}{
		{"notice", 256, true},
		{"notice/foo", 256, true},
		{"a-b_c/d", 256, true},
		{"", 256, true},
		{"..", 256, false},
		{"a/../b", 256, false},
		{"a\x00b", 256, false},
		{"<script>", 256, false},
		{"a+b", 256, false}, // + 不允许（MQTT 通配符）
	}
	for _, tt := range tests {
		_, ok := ValidateTopic(tt.topic, tt.maxLen)
		if ok != tt.ok {
			t.Errorf("ValidateTopic(%q, %d) ok = %v, want %v", tt.topic, tt.maxLen, ok, tt.ok)
		}
	}
}

func TestSanitizeString(t *testing.T) {
	if got := SanitizeString("a\x00b\nc", 10); got != "abc" {
		t.Errorf("SanitizeString = %q, want abc", got)
	}
	if got := SanitizeString("hello世界", 3); len([]rune(got)) != 3 {
		t.Errorf("SanitizeString length = %d, want 3", len([]rune(got)))
	}
	// 长度按字符（rune）而非字节：纯汉字前缀必须取满 3 个。
	// 旧实现用 range 的字节偏移计数，这里会得到 "世"，导致 50 字标题只剩 17 个汉字。
	if got := SanitizeString("世界世界世界", 3); got != "世界世" {
		t.Errorf("SanitizeString 必须按字符截断 = %q, want 世界世", got)
	}
	// 被剔除的控制字符不占长度额度（与 SanitizeContent 同口径）。
	if got := SanitizeString("a\x00b世界", 3); got != "ab世" {
		t.Errorf("SanitizeString 控制字符不应占额度 = %q, want ab世", got)
	}
}

func TestTruncateToken(t *testing.T) {
	if got := TruncateToken("abc", 5); got != "abc" {
		t.Errorf("TruncateToken = %q, want abc", got)
	}
	// 按字符截断，且不得把多字节字符切成半个（旧实现 s[:2] 会得到非法 UTF-8）。
	got := TruncateToken("世界世界", 2)
	if got != "世界" {
		t.Errorf("TruncateToken = %q, want 世界", got)
	}
	if !utf8.ValidString(got) {
		t.Errorf("TruncateToken 产生了非法 UTF-8: %q", got)
	}
	if def := TruncateToken(strings.Repeat("x", MaxTokenLength+10), 0); len(def) != MaxTokenLength {
		t.Errorf("maxLen<=0 应回落到 MaxTokenLength, len=%d", len(def))
	}
}

func TestSanitizeString_MaxLenZeroNoTruncate(t *testing.T) {
	long := strings.Repeat("x", 500) + "世"
	got := SanitizeString(long, 0)
	if got != long {
		t.Errorf("SanitizeString(..., 0) len=%d, want %d", len(got), len(long))
	}
}

func TestSanitizeContent_MaxLenZeroNoTruncate(t *testing.T) {
	long := strings.Repeat("a\n", 300)
	got := SanitizeContent(long, 0)
	if got != long {
		t.Errorf("SanitizeContent(..., 0) len=%d, want %d", len(got), len(long))
	}
}

func TestSanitizeContent_PreservesMarkdownNewlines(t *testing.T) {
	// Markdown 依赖 \n \t，应保留
	input := "# 标题\n\n- 列表\n\t代码"
	got := SanitizeContent(input, 100)
	if got != input {
		t.Errorf("SanitizeContent = %q, want %q", got, input)
	}
	// NUL 仍应去除，\n 保留
	got2 := SanitizeContent("a\x00b\nc", 10)
	if got2 != "ab\nc" {
		t.Errorf("SanitizeContent with NUL = %q, want ab\\nc", got2)
	}
}

func TestValidatePageSize(t *testing.T) {
	if got := ValidatePageSize(0); got != 1 {
		t.Errorf("ValidatePageSize(0) = %d, want 1", got)
	}
	if got := ValidatePageSize(200); got != MaxPageSize {
		t.Errorf("ValidatePageSize(200) = %d, want %d", got, MaxPageSize)
	}
	if got := ValidatePageSize(50); got != 50 {
		t.Errorf("ValidatePageSize(50) = %d, want 50", got)
	}
}

func TestParseUintParam(t *testing.T) {
	if v, ok := ParseUintParam("123"); !ok || v != 123 {
		t.Errorf("ParseUintParam(123) = %v, %v", v, ok)
	}
	if _, ok := ParseUintParam("-1"); ok {
		t.Error("ParseUintParam(-1) should be invalid")
	}
	if _, ok := ParseUintParam("abc"); ok {
		t.Error("ParseUintParam(abc) should be invalid")
	}
}
