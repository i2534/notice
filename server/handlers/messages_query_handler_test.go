package handlers

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
	"notice-server/config"
	"notice-server/resource"
	"notice-server/store"
)

func newTestManager(t *testing.T) *store.Manager {
	t.Helper()
	m := store.NewManager(t.TempDir(), true, badgeropts.Params{})
	t.Cleanup(func() { _ = m.Close() })
	return m
}

// testServerConfig 构造最小配置(避免与其它测试文件里的 helper 重名)。
func testServerConfig() *config.Config {
	return &config.Config{Auth: config.AuthConfig{Token: "test-token"}}
}

func TestMessagesHandlerRejectsBadTime(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()

	req := httptest.NewRequest("GET", "/messages?since=not-a-time", nil)
	req.Header.Set("Authorization", "Bearer "+cfg.Auth.Token)
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, nil).ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("code = %d, want 400", rec.Code)
	}
}

func TestMessagesHandlerReturnsArchivedUptoField(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	if _, err := m.Save("test-token", "notice", "t", "c", nil, ""); err != nil {
		t.Fatal(err)
	}

	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, nil).ServeHTTP(rec, req)

	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	data, ok := body["data"].(map[string]any)
	if !ok {
		t.Fatalf("响应缺少 data: %s", rec.Body.String())
	}
	if _, ok := data["archived_upto"]; ok {
		t.Fatal("未归档时不应出现 archived_upto(omitempty 应省略)")
	}
}

func TestMessagesHandlerArchivedUptoAfterArchive(t *testing.T) {
	dir := t.TempDir()
	m := store.NewManagerWithArchive(dir, true, badgeropts.Params{}, store.ArchiveConfig{Enabled: true, MaxPerToken: 2, BatchSize: 1})
	t.Cleanup(func() { _ = m.Close() })

	for i := 0; i < 4; i++ {
		if _, err := m.Save("test-token", "notice", "t", "c", nil, ""); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && m.ArchivedTotal() == 0 {
		time.Sleep(20 * time.Millisecond)
	}

	cfg := testServerConfig()
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, nil).ServeHTTP(rec, req)

	var body map[string]any
	if err := json.Unmarshal(rec.Body.Bytes(), &body); err != nil {
		t.Fatal(err)
	}
	data, _ := body["data"].(map[string]any)
	if data == nil {
		t.Fatalf("响应缺少 data: %s", rec.Body.String())
	}
	v, ok := data["archived_upto"]
	if !ok {
		t.Fatalf("归档后应返回 archived_upto: %s", rec.Body.String())
	}
	if n, _ := v.(float64); n <= 0 {
		t.Fatalf("archived_upto 应 > 0, got %v", v)
	}
}

// firstMessageContent 从 /messages 响应体里取出第一条消息的 content。
func firstMessageContent(t *testing.T, body []byte) string {
	t.Helper()
	var resp struct {
		Data struct {
			Messages []struct {
				Content string `json:"content"`
			} `json:"messages"`
		} `json:"data"`
	}
	if err := json.Unmarshal(body, &resp); err != nil {
		t.Fatal(err)
	}
	if len(resp.Data.Messages) == 0 {
		t.Fatalf("响应没有消息: %s", body)
	}
	return resp.Data.Messages[0].Content
}

// 读出口重签:content 里 URL 已过期的消息,经 /messages 返回后应带上当前窗口的可用签名。
func TestMessagesHandlerRewritesExpiredResourceURL(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()

	ix, err := resource.OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	sg := resource.NewSigner("", "", cfg.Auth.Token)
	now := time.Now()
	id := "9kQm2XvT4pR7sLbN3wYd6A"
	expiredExp := now.Add(-time.Hour)
	expSeg, sig, err := sg.SignSegments(id, expiredExp)
	if err != nil {
		t.Fatal(err)
	}
	if err := ix.Upsert(resource.Meta{ID: id, Size: 3, MIME: "audio/mp4", Ext: ".m4a", Kind: "audio",
		CreatedAt: now.Unix(), AccessExpiresAt: expiredExp.Unix(),
		GCDeadline: resource.ProtectedDeadline(now)}, 3, true, 0, 0, "tok8"); err != nil {
		t.Fatal(err)
	}
	content := "语音 /api/res/" + id + "/" + expSeg + "/" + sig + ".m4a 完"
	if _, err := m.Save(cfg.Auth.Token, "notice", "t", content, nil, ""); err != nil {
		t.Fatal(err)
	}

	rw := resource.NewRewriter(ix, sg, 30*24*time.Hour, 7*24*time.Hour)
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer "+cfg.Auth.Token)
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, rw.Rewrite).ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("code = %d, want 200", rec.Code)
	}

	// httptest 的 Host 是 example.com,重写后的 URL 是绝对地址
	got := firstMessageContent(t, rec.Body.Bytes())
	if got == content {
		t.Fatal("过期 URL 应被重签")
	}
	path := strings.TrimSuffix(strings.TrimPrefix(got, "语音 http://example.com"), " 完")
	p, err := resource.ParseReadPath(path)
	if err != nil {
		t.Fatalf("重写后的路径不可解析: %v (%s)", err, path)
	}
	if !sg.Verify(p.ID, p.ExpSeg, p.Sig, time.Now()) {
		t.Fatal("重写后的 URL 必须立即可用")
	}
	meta, err := ix.Get(id)
	if err != nil {
		t.Fatal(err)
	}
	if meta.AccessExpiresAt <= now.Unix() {
		t.Fatal("窗口应被推进")
	}
}

// nil 回调(资源未启用)时必须原样返回,行为与现状一致。
func TestMessagesHandlerNilRewriteKeepsContent(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	content := "语音 /api/res/9kQm2XvT4pR7sLbN3wYd6A/Bq8fR2/5tYh8KpQ2mZx4VnB7cLd9F.m4a 完"
	if _, err := m.Save(cfg.Auth.Token, "notice", "t", content, nil, ""); err != nil {
		t.Fatal(err)
	}
	req := httptest.NewRequest("GET", "/messages", nil)
	req.Header.Set("Authorization", "Bearer "+cfg.Auth.Token)
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, nil).ServeHTTP(rec, req)
	if got := firstMessageContent(t, rec.Body.Bytes()); got != content {
		t.Fatalf("nil 回调必须保持原文: %s", got)
	}
}

func TestMessagesHandlerRejectsTopicAndPrefix(t *testing.T) {
	m := newTestManager(t)
	cfg := testServerConfig()
	req := httptest.NewRequest("GET", "/messages?topic=a&topic_prefix=b", nil)
	req.Header.Set("Authorization", "Bearer test-token")
	rec := httptest.NewRecorder()
	MessagesHandler(m, cfg, nil).ServeHTTP(rec, req)
	if rec.Code != http.StatusBadRequest {
		t.Fatalf("code = %d, want 400", rec.Code)
	}
}
