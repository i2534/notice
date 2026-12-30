package handlers

import (
	"bytes"
	"context"
	"encoding/json"
	"mime/multipart"
	"net/http"
	"net/http/httptest"
	"os"
	"strings"
	"testing"
	"time"

	"notice-server/badgeropts"
	"notice-server/config"
	"notice-server/ratelimit"
	"notice-server/resource"
)

func newResourceTestFixture(t *testing.T) (*ResourceHandlers, *resource.Index, *resource.Signer, *config.Config) {
	t.Helper()
	return newResourceTestFixtureWithLimiter(t, ratelimit.New(ratelimit.Config{}))
}

// newResourceTestFixtureWithLimiter 与 newResourceTestFixture 相同,但允许注入限流器,
// 用于覆盖上传端点的限流分支。
func newResourceTestFixtureWithLimiter(t *testing.T, limiter *ratelimit.Limiter) (*ResourceHandlers, *resource.Index, *resource.Signer, *config.Config) {
	t.Helper()
	cfg := config.Load()
	cfg.Auth.Token = "testtoken"
	cfg.Resource.Enabled = true
	cfg.Resource.Normalize()

	st := resource.NewMemStore()
	ix, err := resource.OpenIndex(t.TempDir(), badgeropts.Params{})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = ix.Close() })
	sg := resource.NewSigner("", "", cfg.Auth.Token)
	lc := resource.NewLifecycle(ix, st, resource.LifecycleConfig{
		GCInterval: time.Hour, ReconcileInterval: 6 * time.Hour,
		OrphanRatioLimit: 0.05,
	})
	h := NewResourceHandlers(cfg, st, ix, sg, lc, limiter)
	return h, ix, sg, cfg
}

// TestUploadRateLimitedReturns429 覆盖 ResourceHandlers.Upload 的限流分支:
// 删除 handlers/image_test.go 时原 429 用例未被迁移,这里补齐,避免该分支零测试保护。
func TestUploadRateLimitedReturns429(t *testing.T) {
	limiter := ratelimit.New(ratelimit.Config{
		MaxFailures: 1,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	h, _, _, _ := newResourceTestFixtureWithLimiter(t, limiter)

	// 前置条件:用与后续上传完全一致的 IP 与凭证口径把限流器打进封禁态
	probe := httptest.NewRequest(http.MethodPost, "/api/res", nil)
	probe.Header.Set("Authorization", "Bearer testtoken")
	ip := ratelimit.GetClientIP(probe)
	cred := ExtractToken(probe)
	// 注意 limiter 的封禁语义:首次失败只建记录(count=1),下一次失败才进入封禁,
	// 所以这里循环到真正 IsBlocked 为止,而不是假定一次就够。
	for i := 0; i < 3 && !limiter.IsBlocked(ip, cred); i++ {
		limiter.RecordFailure(ip, cred)
	}
	if !limiter.IsBlocked(ip, cred) {
		t.Fatalf("前置条件不成立:ip=%q credential=%q 未进入封禁态", ip, cred)
	}

	// 凭证本身合法:这里的 429 只能来自限流分支
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("blocked")})
	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("封禁态下上传应 429,got %d body=%s", rec.Code, rec.Body.String())
	}
}

func multipartBody(t *testing.T, names []string, contents [][]byte) (*bytes.Buffer, string) {
	t.Helper()
	var buf bytes.Buffer
	w := multipart.NewWriter(&buf)
	for i, name := range names {
		fw, err := w.CreateFormFile("file", name)
		if err != nil {
			t.Fatal(err)
		}
		if _, err := fw.Write(contents[i]); err != nil {
			t.Fatal(err)
		}
	}
	if err := w.Close(); err != nil {
		t.Fatal(err)
	}
	return &buf, w.FormDataContentType()
}

func doUpload(t *testing.T, h *ResourceHandlers, token string, names []string, contents [][]byte) *httptest.ResponseRecorder {
	t.Helper()
	body, ct := multipartBody(t, names, contents)
	req := httptest.NewRequest(http.MethodPost, "/api/res", body)
	req.Header.Set("Content-Type", ct)
	if token != "" {
		req.Header.Set("Authorization", "Bearer "+token)
	}
	rec := httptest.NewRecorder()
	h.Upload(rec, req)
	return rec
}

type uploadResp struct {
	Success   bool `json:"success"`
	Resources []struct {
		ID        string `json:"id"`
		URL       string `json:"url"`
		Size      int64  `json:"size"`
		MIME      string `json:"mime"`
		Kind      string `json:"kind"`
		Dedup     bool   `json:"dedup"`
		ExpiresAt int64  `json:"expires_at"`
	} `json:"resources"`
}

func TestUploadAndReadRoundTrip(t *testing.T) {
	h, ix, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"voice.m4a"}, [][]byte{[]byte("AUDIODATA")})
	if rec.Code != http.StatusOK {
		t.Fatalf("上传状态 = %d, body = %s", rec.Code, rec.Body.String())
	}
	var out uploadResp
	if err := json.Unmarshal(rec.Body.Bytes(), &out); err != nil {
		t.Fatal(err)
	}
	if !out.Success || len(out.Resources) != 1 {
		t.Fatalf("响应 = %s", rec.Body.String())
	}
	r0 := out.Resources[0]
	if r0.Kind != "audio" || r0.MIME != "audio/mp4" || r0.Size != 9 || r0.Dedup || r0.ExpiresAt == 0 {
		t.Fatalf("资源字段 = %+v", r0)
	}
	if _, err := ix.Get(r0.ID); err != nil {
		t.Fatalf("索引应已有该资源: %v", err)
	}

	path := strings.TrimPrefix(r0.URL, "http://example.com")
	req := httptest.NewRequest(http.MethodGet, path, nil)
	rec2 := httptest.NewRecorder()
	h.Read(rec2, req)
	if rec2.Code != http.StatusOK {
		t.Fatalf("读取状态 = %d", rec2.Code)
	}
	if rec2.Body.String() != "AUDIODATA" {
		t.Fatalf("读取内容 = %q", rec2.Body.String())
	}
	if got := rec2.Header().Get("Content-Type"); got != "audio/mp4" {
		t.Fatalf("Content-Type = %q", got)
	}
	if rec2.Header().Get("X-Content-Type-Options") != "nosniff" {
		t.Fatal("缺少 nosniff")
	}
	if rec2.Header().Get("ETag") != "\""+r0.ID+"\"" {
		t.Fatalf("ETag = %q", rec2.Header().Get("ETag"))
	}
	if !strings.HasPrefix(rec2.Header().Get("Cache-Control"), "public, max-age=") {
		t.Fatalf("Cache-Control = %q", rec2.Header().Get("Cache-Control"))
	}
}

func TestUploadDedupSecondCall(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	first := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("SAME")})
	second := doUpload(t, h, "testtoken", []string{"b.jpg"}, [][]byte{[]byte("SAME")})
	var o1, o2 uploadResp
	_ = json.Unmarshal(first.Body.Bytes(), &o1)
	_ = json.Unmarshal(second.Body.Bytes(), &o2)
	if o1.Resources[0].ID != o2.Resources[0].ID || o2.Resources[0].Dedup != true {
		t.Fatalf("二次上传应 dedup: %+v vs %+v", o1.Resources[0], o2.Resources[0])
	}
}

// TestUploadCleansSpooledMultipartTempFile 大于 4MB 内存阈值的文件会落到临时目录，
// handler 返回后必须清理干净，不残留 multipart-* 临时文件。
func TestUploadCleansSpooledMultipartTempFile(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	spoolDir := t.TempDir()
	t.Setenv("TMPDIR", spoolDir)
	// 默认 image 上限 5MB；4MB+1 字节会超过 ParseMultipartForm 的 4MB 内存阈值而落盘。
	payload := bytes.Repeat([]byte("x"), 4<<20+1)
	rec := doUpload(t, h, "testtoken", []string{"big.jpg"}, [][]byte{payload})
	if rec.Code != http.StatusOK {
		t.Fatalf("4MB+1 图片应允许上传, got %d body=%s", rec.Code, rec.Body.String())
	}

	entries, err := os.ReadDir(spoolDir)
	if err != nil {
		t.Fatalf("读取临时目录失败: %v", err)
	}
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), "multipart-") {
			t.Fatalf("上传结束后残留 multipart 临时文件: %s", e.Name())
		}
	}
}

func TestUploadDedupWithMissingIndexEntry(t *testing.T) {
	h, ix, _, _ := newResourceTestFixture(t)
	payload := []byte("ORPHAN-BLOB")
	// 制造 spec §8.4 的瞬态:blob 已存在(rename 之后),索引尚未写入
	id, _, _, _, err := h.store.Put(context.Background(), bytes.NewReader(payload))
	if err != nil {
		t.Fatal(err)
	}
	if _, err := ix.Get(id); err == nil {
		t.Fatal("前提:索引里不应有该资源")
	}
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{payload})
	if rec.Code != http.StatusOK {
		t.Fatalf("索引缺失的瞬态重传必须成功, got %d body=%s", rec.Code, rec.Body.String())
	}
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if len(out.Resources) != 1 || !out.Resources[0].Dedup {
		t.Fatalf("blob 命中应标 dedup=true: %s", rec.Body.String())
	}
	if _, err := ix.Get(id); err != nil {
		t.Fatalf("应按新资源重建索引: %v", err)
	}
}

func TestUploadRejectsBadInput(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	if rec := doUpload(t, h, "", []string{"a.jpg"}, [][]byte{[]byte("x")}); rec.Code != http.StatusUnauthorized {
		t.Fatalf("无 token 应 401, got %d", rec.Code)
	}
	if rec := doUpload(t, h, "testtoken", []string{"evil.html"}, [][]byte{[]byte("x")}); rec.Code != http.StatusBadRequest {
		t.Fatalf("非白名单扩展名应 400, got %d", rec.Code)
	}
	names := make([]string, 21)
	contents := make([][]byte, 21)
	for i := range names {
		names[i] = "a.jpg"
		contents[i] = []byte{byte(i)}
	}
	if rec := doUpload(t, h, "testtoken", names, contents); rec.Code != http.StatusBadRequest {
		t.Fatalf("超过文件数上限应 400, got %d", rec.Code)
	}
	body, ct := multipartBody(t, nil, nil)
	req := httptest.NewRequest(http.MethodGet, "/api/res", body)
	req.Header.Set("Content-Type", ct)
	rec := httptest.NewRecorder()
	h.Upload(rec, req)
	if rec.Code != http.StatusMethodNotAllowed {
		t.Fatalf("非 POST 应 405, got %d", rec.Code)
	}
}

func countBlobs(t *testing.T, h *ResourceHandlers) int {
	t.Helper()
	n := 0
	if err := h.store.List(context.Background(), func(string, int64, time.Time) error { n++; return nil }); err != nil {
		t.Fatal(err)
	}
	return n
}

func TestUploadQuotaExceeded(t *testing.T) {
	h, _, _, cfg := newResourceTestFixture(t)
	cfg.Resource.QuotaBytes = 4
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("12345678")})
	if rec.Code != http.StatusInsufficientStorage {
		t.Fatalf("超配额应 507, got %d body=%s", rec.Code, rec.Body.String())
	}
	// 验收 #5:507 必须"不写盘"。把实现里的补偿删除去掉,这条就会失败。
	if n := countBlobs(t, h); n != 0 {
		t.Fatalf("507 后不得留下 blob, got %d", n)
	}
}

func TestUploadQuotaPrecheckRejectsBeforeWrite(t *testing.T) {
	h, _, _, cfg := newResourceTestFixture(t)
	cfg.Resource.QuotaBytes = 4
	if rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("1234")}); rec.Code != http.StatusOK {
		t.Fatalf("恰好等于配额应放行, got %d body=%s", rec.Code, rec.Body.String())
	}
	if rec := doUpload(t, h, "testtoken", []string{"b.jpg"}, [][]byte{[]byte("5678")}); rec.Code != http.StatusInsufficientStorage {
		t.Fatalf("快照预检应直接 507, got %d", rec.Code)
	}
	if n := countBlobs(t, h); n != 1 {
		t.Fatalf("预检拒绝时不得新增 blob, got %d", n)
	}
}

func TestUploadDisabledIs404(t *testing.T) {
	h, _, _, cfg := newResourceTestFixture(t)
	cfg.Resource.Enabled = false
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("x")})
	if rec.Code != http.StatusNotFound {
		t.Fatalf("resource.enabled=false 时上传应 404, got %d", rec.Code)
	}
}

func TestUploadKindQueryOnlyDisambiguates(t *testing.T) {
	h, _, _, cfg := newResourceTestFixture(t)
	// 让 .webm 同时出现在 image 与 audio 白名单里,制造消歧场景
	kinds := map[string]config.ResourceKindConfig{}
	for k, v := range cfg.Resource.AllowedKinds {
		kinds[k] = v
	}
	img := kinds["image"]
	img.Extensions = append(append([]string{}, img.Extensions...), ".webm")
	kinds["image"] = img
	cfg.Resource.AllowedKinds = kinds
	if k, ok := cfg.Resource.KindForExt(".webm"); !ok || k != "audio" {
		t.Fatalf("默认应命中字典序更小的 audio, got %q,%v", k, ok)
	}

	body, ct := multipartBody(t, []string{"v.webm"}, [][]byte{[]byte("WEBM")})
	req := httptest.NewRequest(http.MethodPost, "/api/res?kind=image", body)
	req.Header.Set("Content-Type", ct)
	req.Header.Set("Authorization", "Bearer testtoken")
	rec := httptest.NewRecorder()
	h.Upload(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("?kind=image 应能消歧为 image, got %d body=%s", rec.Code, rec.Body.String())
	}
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if len(out.Resources) != 1 || out.Resources[0].Kind != "image" {
		t.Fatalf("kind 应为 image: %s", rec.Body.String())
	}

	// 非法 kind 与"白名单外扩展名"都不能被 ?kind= 放宽
	body2, ct2 := multipartBody(t, []string{"evil.html"}, [][]byte{[]byte("x")})
	req2 := httptest.NewRequest(http.MethodPost, "/api/res?kind=image", body2)
	req2.Header.Set("Content-Type", ct2)
	req2.Header.Set("Authorization", "Bearer testtoken")
	rec2 := httptest.NewRecorder()
	h.Upload(rec2, req2)
	if rec2.Code != http.StatusBadRequest {
		t.Fatalf("?kind=image 不得把 .html 放行, got %d", rec2.Code)
	}
}

func TestReadRejectsBadSignatureAndShape(t *testing.T) {
	h, _, sg, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("IMG")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")

	// 篡改签名:保持形状合法(同长度、规范 base64url、只差一个字符)→ 必须恰好 403。
	// 切掉扩展名会先被 ParseReadPath 判 400,那样永远走不到 Verify 分支。
	parsed, err := resource.ParseReadPath(urlPath)
	if err != nil {
		t.Fatal(err)
	}
	const alpha = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
	idx := strings.IndexByte(alpha, parsed.Sig[0])
	if idx < 0 {
		t.Fatal("sig 首字符不在 base64url 字母表内")
	}
	tamperedSig := string(alpha[(idx+1)%64]) + parsed.Sig[1:]
	tampered := "/api/res/" + parsed.ID + "/" + parsed.ExpSeg + "/" + tamperedSig + parsed.Ext
	if _, err := resource.ParseReadPath(tampered); err != nil {
		t.Fatalf("篡改后的 URL 必须形状合法,否则测不到验签: %v", err)
	}
	{
		req := httptest.NewRequest(http.MethodGet, tampered, nil)
		r := httptest.NewRecorder()
		h.Read(r, req)
		if r.Code != http.StatusForbidden {
			t.Fatalf("签名不匹配应恰好 403, got %d", r.Code)
		}
	}
	// 过期:用已过期的 exp 重新签发
	expSeg, sig, err := sg.SignSegments(parsed.ID, time.Now().Add(-time.Hour))
	if err != nil {
		t.Fatal(err)
	}
	expired := "/api/res/" + parsed.ID + "/" + expSeg + "/" + sig + parsed.Ext
	{
		req := httptest.NewRequest(http.MethodGet, expired, nil)
		r := httptest.NewRecorder()
		h.Read(r, req)
		if r.Code != http.StatusForbidden {
			t.Fatalf("过期应 403, got %d", r.Code)
		}
	}
	// 形状非法
	for _, bad := range []string{"/api/res/", "/api/res/abc/def/ghi.jpg"} {
		req := httptest.NewRequest(http.MethodGet, bad, nil)
		r := httptest.NewRecorder()
		h.Read(r, req)
		if r.Code != http.StatusBadRequest {
			t.Fatalf("%s 应 400, got %d", bad, r.Code)
		}
	}
}

func TestReadExtensionMismatchIs404(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("IMG2")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")
	swapped := strings.TrimSuffix(urlPath, ".jpg") + ".png"
	req := httptest.NewRequest(http.MethodGet, swapped, nil)
	r := httptest.NewRecorder()
	h.Read(r, req)
	if r.Code != http.StatusNotFound {
		t.Fatalf("扩展名与索引不符应 404, got %d", r.Code)
	}
}

func TestReadMissingBlobIs404(t *testing.T) {
	h, _, _, _ := newResourceTestFixture(t)
	rec := doUpload(t, h, "testtoken", []string{"a.jpg"}, [][]byte{[]byte("GONE")})
	var out uploadResp
	_ = json.Unmarshal(rec.Body.Bytes(), &out)
	if err := h.store.Delete(context.Background(), out.Resources[0].ID); err != nil {
		t.Fatal(err)
	}
	urlPath := strings.TrimPrefix(out.Resources[0].URL, "http://example.com")
	req := httptest.NewRequest(http.MethodGet, urlPath, nil)
	r := httptest.NewRecorder()
	h.Read(r, req)
	if r.Code != http.StatusNotFound {
		t.Fatalf("blob 缺失应 404, got %d", r.Code)
	}
}
