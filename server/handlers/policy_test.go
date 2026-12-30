package handlers

import (
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"notice-server/logger"
)

func TestQueryTokenAllowedByDefault(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	if got := ExtractToken(req); got != "abc" {
		t.Fatalf("ExtractToken = %q, want abc", got)
	}
}

func TestQueryTokenDisabledByContext(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if got := ExtractToken(req); got != "" {
		t.Fatalf("开关关闭时应忽略查询参数, got %q", got)
	}
}

func TestBearerUnaffectedByDisabledQueryToken(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer xyz")
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if got := ExtractToken(req); got != "xyz" {
		t.Fatalf("Bearer 不应受影响, got %q", got)
	}
}

func TestValidateTokenHonorsSwitch(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	req = req.WithContext(WithAllowQueryToken(req.Context(), false))
	if ValidateToken(req, "abc") {
		t.Fatal("开关关闭时 ValidateToken 不应通过查询参数")
	}
}

// TestValidateTokenConstantTimeAndRejectsEmptyExpected 空期望 token 必须拒绝，
// 且相同/不同 token 的判定不受比较方式影响（常量时间比较语义）。
func TestValidateTokenConstantTimeAndRejectsEmptyExpected(t *testing.T) {
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer abc")
	if !ValidateToken(req, "abc") {
		t.Fatal("相同 token 应通过")
	}
	if ValidateToken(req, "abd") {
		t.Fatal("不同 token 应拒绝")
	}
	if ValidateToken(req, "") {
		t.Fatal("空期望 token 必须拒绝")
	}
	if ValidateToken(httptest.NewRequest("GET", "/messages", nil), "abc") {
		t.Fatal("请求未携带 token 时必须拒绝")
	}
}

// TestQueryTokenWarnOncePerRequest 验证同一请求内多次提取凭证只告警一次。
func TestQueryTokenWarnOncePerRequest(t *testing.T) {
	dir := t.TempDir()
	if _, err := logger.Init(logger.Config{
		ConsoleLevel: "off",
		FileLevel:    "info",
		FilePath:     filepath.Join(dir, "policy.log"),
	}); err != nil {
		t.Fatalf("logger.Init: %v", err)
	}

	req := httptest.NewRequest("GET", "/messages?token=abc", nil)
	req = req.WithContext(WithQueryTokenWarnOnce(req.Context()))
	for i := 0; i < 3; i++ {
		if got := ExtractToken(req); got != "abc" {
			t.Fatalf("ExtractToken 第 %d 次 = %q, want abc", i+1, got)
		}
	}
	if err := logger.Flush(); err != nil {
		t.Fatalf("logger.Flush: %v", err)
	}

	files, err := filepath.Glob(filepath.Join(dir, "policy-*.log"))
	if err != nil || len(files) != 1 {
		t.Fatalf("日志文件匹配失败: files=%v err=%v", files, err)
	}
	data, err := os.ReadFile(files[0])
	if err != nil {
		t.Fatalf("读取日志失败: %v", err)
	}
	if n := strings.Count(string(data), "查询参数鉴权"); n != 1 {
		t.Fatalf("告警次数 = %d, want 1; log=%s", n, data)
	}
}
