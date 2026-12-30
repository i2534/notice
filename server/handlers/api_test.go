package handlers

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
	"notice-server/broker"
	"notice-server/config"
	"notice-server/ratelimit"
	"notice-server/store"
)

func TestStatusHandler(t *testing.T) {
	bp := badgeropts.Params{}.Normalized()
	storeManager := store.NewManager(t.TempDir(), true, bp)
	if storeManager == nil {
		t.Fatal("storeManager is nil")
	}
	defer storeManager.Close()

	br := broker.New("notice", broker.Config{
		SessionExpiry:  60,
		MessageExpiry:  60,
		AuthToken:      "test-token",
		StorageEnabled: false,
		Badger:         bp,
	}, storeManager)
	if err := br.Start("127.0.0.1:0", "127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	defer br.Close()

	handler := StatusHandler(br, storeManager, "v1.2.3", "2026-06-13T10:00:00Z")

	req := httptest.NewRequest(http.MethodGet, "/status", nil)
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Errorf("status code: got %d, want %d", rec.Code, http.StatusOK)
	}

	var resp map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}

	if resp["status"] != "ok" {
		t.Errorf("status: got %v, want 'ok'", resp["status"])
	}
	if resp["version"] != "v1.2.3" {
		t.Errorf("version: got %v, want 'v1.2.3'", resp["version"])
	}
	if resp["build_time"] != "2026-06-13T10:00:00Z" {
		t.Errorf("build_time: got %v, want '2026-06-13T10:00:00Z'", resp["build_time"])
	}
}

func TestMessagesHandler(t *testing.T) {
	bp := badgeropts.Params{}.Normalized()
	storeManager := store.NewManager(t.TempDir(), true, bp)
	if storeManager == nil {
		t.Fatal("storeManager is nil")
	}
	defer storeManager.Close()

	cfg := &config.Config{
		Auth: config.AuthConfig{Token: "test-token"},
		Message: config.MessageConfig{
			MaxTitleLength:   50,
			MaxContentLength: 1024,
		},
	}

	handler := MessagesHandler(storeManager, cfg, nil)

	// 先插入一些测试消息
	for i := 0; i < 3; i++ {
		_, err := storeManager.Save("test-token", "notice", "Test", "Content", nil, "crons")
		if err != nil {
			t.Fatal(err)
		}
	}

	// 等待写入完成
	time.Sleep(50 * time.Millisecond)

	req := httptest.NewRequest(http.MethodGet, "/messages?page_size=10", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Errorf("status code: got %d, want %d", rec.Code, http.StatusOK)
	}

	var resp map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatalf("unmarshal: %v", err)
	}

	if resp["success"] != true {
		t.Errorf("success: got %v, want true", resp["success"])
	}

	data := resp["data"].(map[string]any)
	messages := data["messages"].([]any)
	if len(messages) != 3 {
		t.Errorf("messages count: got %d, want 3", len(messages))
	}

	// R10b:/messages 必须把 client 带出来,否则客户端补洞无法显示来源
	first := messages[0].(map[string]any)
	if got := first["client"]; got != "crons" {
		t.Errorf("client: got %v, want %q", got, "crons")
	}
}

// TestMessagesHandlerEmptyListSerializesAsArray 空列表必须返回 [] 而不是 null。
func TestMessagesHandlerEmptyListSerializesAsArray(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	handler := MessagesHandler(m, cfg, nil)

	req := httptest.NewRequest(http.MethodGet, "/messages", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	handler.ServeHTTP(rec, req)

	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200 body=%s", rec.Code, rec.Body.String())
	}
	body := rec.Body.String()
	if !strings.Contains(body, `"messages":[]`) {
		t.Fatalf("空列表应序列化为 []: %s", body)
	}
	var resp map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &resp); err != nil {
		t.Fatal(err)
	}
	data, _ := resp["data"].(map[string]any)
	if data == nil {
		t.Fatalf("响应缺少 data: %s", body)
	}
	if data["messages"] == nil {
		t.Fatalf("data.messages 不应为 null: %s", body)
	}
}

// TestMessagesHandlerAuthRateLimit 覆盖 401 记失败、429 JSON 拦截与成功清零。
func TestMessagesHandlerAuthRateLimit(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	limiter := ratelimit.New(ratelimit.Config{
		MaxFailures: 2,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	handler := MessagesHandler(m, cfg, nil, limiter)

	do := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/messages", nil)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	// 连续两次错误 token：401 并累计失败。
	for i := 0; i < 2; i++ {
		if rec := do("wrong-token"); rec.Code != http.StatusUnauthorized {
			t.Fatalf("第 %d 次错误 token 应 401, got %d body=%s", i+1, rec.Code, rec.Body.String())
		}
	}
	// 已触发封禁：即使正确 token 也返回 429 JSON。
	blocked := do("test-token")
	if blocked.Code != http.StatusTooManyRequests {
		t.Fatalf("封禁后应 429, got %d body=%s", blocked.Code, blocked.Body.String())
	}
	if ct := blocked.Header().Get("Content-Type"); !strings.HasPrefix(ct, "application/json") {
		t.Fatalf("429 应返回 JSON Content-Type, got %q", ct)
	}
	var body map[string]any
	if err := json.Unmarshal(blocked.Body.Bytes(), &body); err != nil {
		t.Fatalf("429 响应不是合法 JSON: %v body=%s", err, blocked.Body.String())
	}
	if body["success"] != false || body["message"] == "" {
		t.Fatalf("429 JSON 字段不符: %s", blocked.Body.String())
	}
}

// TestMessagesHandlerAuthSuccessResetsFailures 认证成功应清除失败计数（否则一次错误后再成功仍会误封）。
func TestMessagesHandlerAuthSuccessResetsFailures(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	limiter := ratelimit.New(ratelimit.Config{
		MaxFailures: 2,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	handler := MessagesHandler(m, cfg, nil, limiter)

	do := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/messages", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	if rec := do("wrong-token"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("第 1 次错误 token 应 401, got %d", rec.Code)
	}
	if rec := do("test-token"); rec.Code != http.StatusOK {
		t.Fatalf("认证成功应 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	if rec := do("wrong-token"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("Reset 后再次错误仍应 401（累计失败被清零）, got %d", rec.Code)
	}
	if rec := do("test-token"); rec.Code != http.StatusOK {
		t.Fatalf("Reset 后正确 token 应 200, got %d body=%s", rec.Code, rec.Body.String())
	}
}

// TestClientsHandlerAuthRateLimit 覆盖 Clients 端点的限流、失败记录与成功清零。
func TestClientsHandlerAuthRateLimit(t *testing.T) {
	bp := badgeropts.Params{}.Normalized()
	storeManager := store.NewManager(t.TempDir(), true, bp)
	defer storeManager.Close()
	br := broker.New("notice", broker.Config{
		SessionExpiry: 60,
		MessageExpiry: 60,
		AuthToken:     "test-token",
		Badger:        bp,
	}, storeManager)
	if err := br.Start("127.0.0.1:0", "127.0.0.1:0"); err != nil {
		t.Fatal(err)
	}
	defer br.Close()

	cfg := testServerConfig()
	limiter := ratelimit.New(ratelimit.Config{
		MaxFailures: 2,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	handler := ClientsHandler(br, cfg, limiter)

	do := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/api/clients", nil)
		req.Header.Set("Authorization", "Bearer "+token)
		rec := httptest.NewRecorder()
		handler.ServeHTTP(rec, req)
		return rec
	}

	// 失败一次后成功：Reset 应把失败计数清零。
	if rec := do("wrong-token"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("错误 token 应 401, got %d", rec.Code)
	}
	if rec := do("test-token"); rec.Code != http.StatusOK {
		t.Fatalf("认证成功应 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	// 再连续失败两次触发封禁。
	for i := 0; i < 2; i++ {
		if rec := do("wrong-token"); rec.Code != http.StatusUnauthorized {
			t.Fatalf("第 %d 次错误 token 应 401, got %d", i+1, rec.Code)
		}
	}
	blocked := do("test-token")
	if blocked.Code != http.StatusTooManyRequests {
		t.Fatalf("封禁后应 429, got %d body=%s", blocked.Code, blocked.Body.String())
	}
	if ct := blocked.Header().Get("Content-Type"); !strings.HasPrefix(ct, "application/json") {
		t.Fatalf("429 应返回 JSON Content-Type, got %q", ct)
	}
}
