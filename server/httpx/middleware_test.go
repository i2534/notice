package httpx

import (
	"net/http"
	"net/http/httptest"
	"testing"
	"time"

	"notice-server/ratelimit"
)

func newLimiter() *ratelimit.Limiter {
	return ratelimit.New(ratelimit.Config{
		MaxFailures:           1,
		BlockTime:             60 * time.Second,
		WindowTime:            time.Minute,
		CredentialMaxFailures: 1,
	})
}

func TestRealIPInjectedIntoContext(t *testing.T) {
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	var seen string
	h := WithRealIP(resolver, http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		seen = ratelimit.GetClientIP(r)
	}))
	req := httptest.NewRequest("GET", "/x", nil)
	req.RemoteAddr = "203.0.113.9:1234"
	h.ServeHTTP(httptest.NewRecorder(), req)
	if seen != "203.0.113.9" {
		t.Fatalf("GetClientIP = %q, want 203.0.113.9", seen)
	}
}

func TestRetryAfterOn429(t *testing.T) {
	lim := newLimiter()
	// MaxFailures=1 时限流器在第 2 次失败才封禁
	lim.RecordFailure("1.2.3.4", "tok")
	lim.RecordFailure("1.2.3.4", "tok")

	mux := http.NewServeMux()
	mux.HandleFunc("/x", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusTooManyRequests)
	})
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	h := WithRealIP(resolver, WithRetryAfter(lim, func(*http.Request) string { return "tok" }, mux))

	req := httptest.NewRequest("GET", "/x", nil)
	req.RemoteAddr = "1.2.3.4:1234"
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)

	if rec.Code != http.StatusTooManyRequests {
		t.Fatalf("code = %d", rec.Code)
	}
	if rec.Header().Get("Retry-After") == "" {
		t.Fatal("429 响应缺少 Retry-After")
	}
}

func TestNoRetryAfterOn200(t *testing.T) {
	lim := newLimiter()
	mux := http.NewServeMux()
	mux.HandleFunc("/ok", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	resolver, _ := ratelimit.NewRealIPResolver(false, nil)
	h := WithRealIP(resolver, WithRetryAfter(lim, func(*http.Request) string { return "tok" }, mux))

	req := httptest.NewRequest("GET", "/ok", nil)
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	if rec.Header().Get("Retry-After") != "" {
		t.Fatal("200 响应不应带 Retry-After")
	}
}
