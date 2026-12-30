package httpx

import (
	"io"
	"net/http"
	"strconv"

	"notice-server/ratelimit"
)

// CredentialFunc 从请求中提取本次尝试的凭证(供按凭证限流与 Retry-After 使用)。
type CredentialFunc func(*http.Request) string

// WithRealIP 解析真实 IP 并注入 request context;GetClientIP 会优先读取它。
func WithRealIP(resolver *ratelimit.RealIPResolver, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		ip := resolver.Resolve(r)
		next.ServeHTTP(w, r.WithContext(ratelimit.WithClientIP(r.Context(), ip)))
	})
}

// WithRetryAfter 在 429 响应的 WriteHeader 拦截点写入 Retry-After。
func WithRetryAfter(limiter *ratelimit.Limiter, cred CredentialFunc, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		next.ServeHTTP(&retryAfterWriter{ResponseWriter: w, limiter: limiter, cred: cred, req: r}, r)
	})
}

type retryAfterWriter struct {
	http.ResponseWriter
	limiter *ratelimit.Limiter
	cred    CredentialFunc
	req     *http.Request
}

func (w *retryAfterWriter) WriteHeader(status int) {
	if status == http.StatusTooManyRequests {
		credential := ""
		if w.cred != nil {
			credential = w.cred(w.req)
		}
		if secs := w.limiter.RetryAfterSeconds(ratelimit.GetClientIP(w.req), credential); secs > 0 {
			w.Header().Set("Retry-After", strconv.Itoa(secs))
		}
	}
	w.ResponseWriter.WriteHeader(status)
}

// ReadFrom 透传,避免静态文件失去 sendfile/ReaderFrom 优化。
func (w *retryAfterWriter) ReadFrom(src io.Reader) (int64, error) {
	if rf, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return rf.ReadFrom(src)
	}
	return io.Copy(w.ResponseWriter, src)
}

// Flush 透传 http.Flusher。
func (w *retryAfterWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}
