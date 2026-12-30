package observability

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
	"time"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/testutil"

	"notice-server/ratelimit"
)

func TestMetricsCountersAndNaming(t *testing.T) {
	m := New(func() float64 { return 3 })
	m.AuthFailure("http")
	m.AuthFailure("mqtt")
	m.RateLimitBlock("http")
	m.ACLViolation("write")
	m.MessagePublished()
	m.MessageStored()
	// vec 只有在产生过至少一个子指标后才会被 Gather 输出
	m.httpRequests.WithLabelValues("GET", "/x", "200").Inc()
	m.httpDuration.WithLabelValues("GET", "/x").Observe(0.01)

	if got := testutil.ToFloat64(m.authFailures.WithLabelValues("http")); got != 1 {
		t.Fatalf("authFailures(http) = %v", got)
	}
	if got := testutil.ToFloat64(m.messagePublished); got != 1 {
		t.Fatalf("messagePublished = %v", got)
	}
	if got := testutil.ToFloat64(m.messageStored); got != 1 {
		t.Fatalf("messageStored = %v", got)
	}
	if got := testutil.ToFloat64(m.aclViolations.WithLabelValues("write")); got != 1 {
		t.Fatalf("aclViolations(write) = %v", got)
	}
	if got := gaugeValue(t, m.Registry(), "notice_clients_connected"); got != 3 {
		t.Fatalf("clientsConnected = %v", got)
	}
	names := registryMetricNames(t, m.Registry())
	for _, want := range []string{
		"notice_clients_connected",
		"notice_messages_stored_total",
		"notice_messages_published_total",
		"notice_auth_failures_total",
		"notice_rate_limit_blocks_total",
		"notice_acl_violations_total",
		"notice_http_requests_total",
		"notice_http_request_duration_seconds",
	} {
		if !strings.Contains(names, want) {
			t.Fatalf("registry 缺少指标 %s; 现有: %s", want, names)
		}
	}
}

// TestMetricsUsesIndependentRegistry 验证指标注册在独立 registry 上,且不在全局默认 registry 中。
func TestMetricsUsesIndependentRegistry(t *testing.T) {
	m := New(nil)
	m.MessageStored()
	if !strings.Contains(registryMetricNames(t, m.Registry()), "notice_messages_stored_total") {
		t.Fatal("独立 registry 缺少 notice_messages_stored_total")
	}

	mfs, err := prometheus.DefaultGatherer.Gather()
	if err != nil {
		t.Fatal(err)
	}
	for _, mf := range mfs {
		if strings.HasPrefix(mf.GetName(), "notice_") {
			t.Fatalf("notice 指标不应注册到全局默认 registry: %s", mf.GetName())
		}
	}

	// 独立 registry 允许重复构造而不触发重复注册 panic。
	_ = New(nil)
}

// TestClientsConnectedGaugeFuncFollowsSource 验证有数据源时客户端数是动态 GaugeFunc。
func TestClientsConnectedGaugeFuncFollowsSource(t *testing.T) {
	count := 3.0
	m := New(func() float64 { return count })
	if got := gaugeValue(t, m.Registry(), "notice_clients_connected"); got != 3 {
		t.Fatalf("clientsConnected = %v, want 3", got)
	}
	count = 7
	if got := gaugeValue(t, m.Registry(), "notice_clients_connected"); got != 7 {
		t.Fatalf("clientsConnected = %v, want 7", got)
	}
}

// TestClientsConnectedStaticGauge 验证无数据源时退化为静态 Gauge(测试用)。
func TestClientsConnectedStaticGauge(t *testing.T) {
	m := New(nil)
	m.clientsConnected.Set(5)
	if got := gaugeValue(t, m.Registry(), "notice_clients_connected"); got != 5 {
		t.Fatalf("clientsConnected = %v, want 5", got)
	}
}

// TestSetArchiveSources 验证归档计数延迟注入为 CounterFunc。
func TestSetArchiveSources(t *testing.T) {
	m := New(nil)
	m.SetArchiveSources(func() float64 { return 4 }, func() float64 { return 1 })

	names := registryMetricNames(t, m.Registry())
	for _, want := range []string{
		"notice_archived_messages_total",
		"notice_archive_failures_total",
	} {
		if !strings.Contains(names, want) {
			t.Fatalf("registry 缺少指标 %s; 现有: %s", want, names)
		}
	}
	if got := counterValue(t, m.Registry(), "notice_archived_messages_total"); got != 4 {
		t.Fatalf("archivedMessages = %v, want 4", got)
	}
	if got := counterValue(t, m.Registry(), "notice_archive_failures_total"); got != 1 {
		t.Fatalf("archiveFailures = %v, want 1", got)
	}
}

// TestMetricsHandlerTokenRequired 验证 requireToken=true 且校验失败时返回 401。
func TestMetricsHandlerTokenRequired(t *testing.T) {
	m := New(nil)
	m.MessageStored()
	deny := func(*http.Request) bool { return false }

	h := MetricsHandler(m.Registry(), true, deny)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/metrics", nil))

	if rec.Code != http.StatusUnauthorized {
		t.Fatalf("status = %d, want 401", rec.Code)
	}
	if strings.Contains(rec.Body.String(), "notice_messages_stored_total") {
		t.Fatal("401 响应不应泄露指标内容")
	}
}

// TestMetricsHandlerValidatesRequest 验证校验通过时正常输出指标。
func TestMetricsHandlerValidatesRequest(t *testing.T) {
	m := New(nil)
	m.MessageStored()
	validate := func(r *http.Request) bool { return r.Header.Get("Authorization") == "Bearer secret" }

	h := MetricsHandler(m.Registry(), true, validate)

	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodGet, "/metrics", nil)
	req.Header.Set("Authorization", "Bearer secret")
	h.ServeHTTP(rec, req)
	if rec.Code != http.StatusOK {
		t.Fatalf("status = %d, want 200", rec.Code)
	}
	if !strings.Contains(rec.Body.String(), "notice_messages_stored_total") {
		t.Fatal("响应应包含 notice_messages_stored_total")
	}
}

// TestMetricsHandlerNoTokenRequired 验证 requireToken=false 或 validate=nil 时直接放行。
func TestMetricsHandlerNoTokenRequired(t *testing.T) {
	m := New(nil)
	m.MessageStored()
	deny := func(*http.Request) bool { return false }

	for name, h := range map[string]http.Handler{
		"requireToken=false": MetricsHandler(m.Registry(), false, deny),
		"validate=nil":       MetricsHandler(m.Registry(), true, nil),
	} {
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/metrics", nil))
		if rec.Code != http.StatusOK {
			t.Fatalf("%s: status = %d, want 200", name, rec.Code)
		}
		if !strings.Contains(rec.Body.String(), "notice_messages_stored_total") {
			t.Fatalf("%s: 响应应包含 notice_messages_stored_total", name)
		}
	}
}

// TestMetricsHandlerAuthRateLimit 覆盖 401 记失败、429 JSON 拦截与成功清零。
func TestMetricsHandlerAuthRateLimit(t *testing.T) {
	m := New(nil)
	limiter := ratelimit.New(ratelimit.Config{
		MaxFailures: 2,
		BlockTime:   time.Minute,
		WindowTime:  time.Minute,
	})
	validate := func(r *http.Request) bool { return r.Header.Get("Authorization") == "Bearer secret" }
	h := MetricsHandler(m.Registry(), true, validate, limiter)

	do := func(token string) *httptest.ResponseRecorder {
		req := httptest.NewRequest(http.MethodGet, "/metrics", nil)
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
		rec := httptest.NewRecorder()
		h.ServeHTTP(rec, req)
		return rec
	}

	// 失败一次后成功：Reset 清除失败计数。
	if rec := do("wrong"); rec.Code != http.StatusUnauthorized {
		t.Fatalf("错误 token 应 401, got %d", rec.Code)
	}
	if rec := do("secret"); rec.Code != http.StatusOK {
		t.Fatalf("认证成功应 200, got %d body=%s", rec.Code, rec.Body.String())
	}
	// 再连续失败两次触发封禁。
	for i := 0; i < 2; i++ {
		if rec := do("wrong"); rec.Code != http.StatusUnauthorized {
			t.Fatalf("第 %d 次错误 token 应 401, got %d", i+1, rec.Code)
		}
	}
	blocked := do("secret")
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
	if strings.Contains(blocked.Body.String(), "notice_") {
		t.Fatal("429 响应不应泄露指标内容")
	}
}

func registryMetricNames(t *testing.T, reg *prometheus.Registry) string {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	var b strings.Builder
	for _, mf := range mfs {
		b.WriteString(mf.GetName())
		b.WriteByte('\n')
	}
	return b.String()
}

func gaugeValue(t *testing.T, reg *prometheus.Registry, name string) float64 {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	for _, mf := range mfs {
		if mf.GetName() != name {
			continue
		}
		for _, m := range mf.GetMetric() {
			if g := m.GetGauge(); g != nil {
				return g.GetValue()
			}
		}
	}
	t.Fatalf("未找到 gauge %s", name)
	return 0
}

func counterValue(t *testing.T, reg *prometheus.Registry, name string) float64 {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	for _, mf := range mfs {
		if mf.GetName() != name {
			continue
		}
		for _, m := range mf.GetMetric() {
			if c := m.GetCounter(); c != nil {
				return c.GetValue()
			}
		}
	}
	t.Fatalf("未找到 counter %s", name)
	return 0
}

func TestSetResourceSourcesRegisters(t *testing.T) {
	m := New(nil)
	zero := func() float64 { return 0 }
	m.SetResourceSources(ResourceSourceSet{
		Stats:            func() (int64, int64, int64, int64, int64) { return 3, 300, 2, 0, 1 },
		QuotaUsedRatio:   func() float64 { return 0.5 },
		DedupHits:        func() float64 { return 4 },
		QuotaExceeded:    zero,
		GCDeleted:        func() float64 { return 1 },
		GCReclaimed:      func() float64 { return 100 },
		GCFailures:       zero,
		ScanSeconds:      func() float64 { return 0.12 },
		ReconcileMissing: zero,
		ReconcileDrift:   zero,
		OrphanTotals:     func() float64 { return 2 },
	})
	families, err := m.Registry().Gather()
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]bool{}
	for _, f := range families {
		got[f.GetName()] = true
	}
	for _, want := range []string{
		"notice_resource_blobs_total", "notice_resource_bytes", "notice_resource_refs_total",
		"notice_resource_ref_failures_total", "notice_resource_unreferenced_total",
		"notice_resource_quota_used_ratio", "notice_resource_dedup_hits_total",
		"notice_resource_quota_exceeded_total", "notice_resource_gc_deleted_total",
		"notice_resource_gc_reclaimed_bytes_total", "notice_resource_gc_failures_total",
		"notice_resource_lifecycle_scan_duration_seconds", "notice_resource_reconcile_missing_total",
		"notice_resource_reconcile_drift_bytes", "notice_resource_reconcile_orphan_totals",
	} {
		if !got[want] {
			t.Fatalf("缺少指标 %s", want)
		}
	}
}
