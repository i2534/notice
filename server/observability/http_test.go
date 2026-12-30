package observability

import (
	"bytes"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestHTTPMetricsRouteAndStatus(t *testing.T) {
	m := New(nil)
	mux := http.NewServeMux()
	mux.HandleFunc("GET /messages", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	})
	h := WithHTTPMetrics(m, mux)

	req := httptest.NewRequest("GET", "/messages", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)

	if got := counterValueWithLabels(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "/messages", "status": "401"}); got != 1 {
		t.Fatalf("requests_total = %v, want 1", got)
	}
	if got := counterValueWithLabels(t, m.Registry(), "notice_auth_failures_total", map[string]string{"channel": "http"}); got != 1 {
		t.Fatalf("auth_failures(http) = %v, want 1", got)
	}
}

func TestHTTPMetricsUnmatchedRouteBecomesOther(t *testing.T) {
	m := New(nil)
	h := WithHTTPMetrics(m, http.NotFoundHandler())
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/nope", nil))
	if got := counterValueWithLabels(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "other", "status": "404"}); got != 1 {
		t.Fatalf("未匹配路径应归并为 route=other, got %v", got)
	}
}

// TestHTTPMetricsRateLimitBlock 验证 429 计入限流拦截,且不与认证失败重复计数(与 MQTT 侧口径一致)。
func TestHTTPMetricsRateLimitBlock(t *testing.T) {
	m := New(nil)
	mux := http.NewServeMux()
	mux.HandleFunc("POST /upload", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTooManyRequests)
	})
	h := WithHTTPMetrics(m, mux)

	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("POST", "/upload", nil))

	if got := counterValueWithLabels(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "POST", "route": "/upload", "status": "429"}); got != 1 {
		t.Fatalf("requests_total(429) = %v, want 1", got)
	}
	if got := counterValueWithLabels(t, m.Registry(), "notice_rate_limit_blocks_total", map[string]string{"channel": "http"}); got != 1 {
		t.Fatalf("rate_limit_blocks(http) = %v, want 1", got)
	}
	if got := counterValueWithLabels(t, m.Registry(), "notice_auth_failures_total", map[string]string{"channel": "http"}); got != 0 {
		t.Fatalf("429 不应计认证失败, auth_failures(http) = %v, want 0", got)
	}
}

// TestHTTPMetricsImplicitStatusOK 验证 handler 不显式 WriteHeader(直接 Write)时记为 200。
func TestHTTPMetricsImplicitStatusOK(t *testing.T) {
	m := New(nil)
	mux := http.NewServeMux()
	mux.HandleFunc("GET /ping", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("pong"))
	})
	h := WithHTTPMetrics(m, mux)

	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/ping", nil))

	if got := counterValueWithLabels(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "/ping", "status": "200"}); got != 1 {
		t.Fatalf("未写状态码应记为 200, requests_total(status=200) = %v, want 1", got)
	}
}

// TestHTTPMetricsSPAFallbackBecomesOther 验证 SPA 兜底命中的 Pattern "/" 归并为 other。
func TestHTTPMetricsSPAFallbackBecomesOther(t *testing.T) {
	m := New(nil)
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte("<html>"))
	})
	h := WithHTTPMetrics(m, mux)

	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/index.html", nil))

	if got := counterValueWithLabels(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "other", "status": "200"}); got != 1 {
		t.Fatalf("SPA 兜底应归并为 route=other, got %v", got)
	}
}

// TestStatusWriterPassthrough 验证 statusWriter 透传 Flush/ReadFrom 并提供 Unwrap。
func TestStatusWriterPassthrough(t *testing.T) {
	base := &passthroughWriter{header: http.Header{}}
	sw := &statusWriter{ResponseWriter: base}

	if _, ok := interface{}(sw).(http.Flusher); !ok {
		t.Fatal("statusWriter 应实现 http.Flusher")
	}
	sw.Flush()
	if !base.flushed {
		t.Fatal("Flush 应透传到底层 ResponseWriter")
	}

	if _, ok := interface{}(sw).(io.ReaderFrom); !ok {
		t.Fatal("statusWriter 应实现 io.ReaderFrom")
	}
	n, err := sw.ReadFrom(strings.NewReader("hello"))
	if err != nil || n != 5 {
		t.Fatalf("ReadFrom 返回 n=%d err=%v, want 5, nil", n, err)
	}
	if !base.readFromCalled {
		t.Fatal("ReadFrom 应透传到底层 ResponseWriter 的 ReadFrom")
	}
	if base.body.String() != "hello" {
		t.Fatalf("body = %q, want %q", base.body.String(), "hello")
	}

	if sw.Unwrap() != http.ResponseWriter(base) {
		t.Fatal("Unwrap 应返回底层 ResponseWriter")
	}
}

// TestStatusWriterReadFromWithoutFlusher 验证底层不支持 Flusher/ReaderFrom 时退化为 io.Copy/空操作,不 panic。
func TestStatusWriterReadFromWithoutFlusher(t *testing.T) {
	rec := httptest.NewRecorder()
	sw := &statusWriter{ResponseWriter: rec}
	sw.Flush() // 不应 panic
	n, err := io.Copy(sw, bytes.NewBufferString("abc"))
	if err != nil || n != 3 {
		t.Fatalf("io.Copy 经 statusWriter n=%d err=%v, want 3, nil", n, err)
	}
	if rec.Body.String() != "abc" {
		t.Fatalf("body = %q, want %q", rec.Body.String(), "abc")
	}
}

// passthroughWriter 是同时实现 http.Flusher 与 io.ReaderFrom 的最小 ResponseWriter。
type passthroughWriter struct {
	header         http.Header
	body           bytes.Buffer
	flushed        bool
	readFromCalled bool
}

func (w *passthroughWriter) Header() http.Header { return w.header }
func (w *passthroughWriter) Write(b []byte) (int, error) {
	return w.body.Write(b)
}
func (w *passthroughWriter) WriteHeader(int) {}
func (w *passthroughWriter) Flush()          { w.flushed = true }
func (w *passthroughWriter) ReadFrom(r io.Reader) (int64, error) {
	w.readFromCalled = true
	return w.body.ReadFrom(r)
}
