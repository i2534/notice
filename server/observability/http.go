package observability

import (
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

// statusWriter 记录响应状态码,并把 Flush/ReadFrom 透传到底层 ResponseWriter,
// 避免静态资源经过中间件后失去 sendfile 路径或流式刷新能力。
type statusWriter struct {
	http.ResponseWriter
	status int
}

func (w *statusWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *statusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	return w.ResponseWriter.Write(b)
}

// 透传,避免静态资源失去 sendfile/Flush,并支持 http.ResponseController。
func (w *statusWriter) ReadFrom(src io.Reader) (int64, error) {
	if rf, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return rf.ReadFrom(src)
	}
	return io.Copy(w.ResponseWriter, src)
}

func (w *statusWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *statusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// WithHTTPMetrics 统计请求数与耗时,并在 401/429 时计入认证失败/限流拦截。
//
// route 取自 r.Pattern(Go 1.22+ ServeMux 会写入归一化模式,形如 "GET /messages"),
// 去掉方法前缀后作为标签;未匹配(空)或 SPA 兜底("/")归并为 "other"。
// 不使用原始 URL 路径,避免高基数标签。
func WithHTTPMetrics(m *Metrics, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		start := time.Now()
		sw := &statusWriter{ResponseWriter: w}
		next.ServeHTTP(sw, r)

		status := sw.status
		if status == 0 {
			status = http.StatusOK
		}
		route := r.Pattern
		if i := strings.IndexByte(route, ' '); i >= 0 {
			route = route[i+1:] // Request.Pattern 形如 "GET /messages",去掉方法前缀
		}
		if route == "" || route == "/" {
			route = "other" // 未匹配或 SPA 兜底
		}
		m.httpRequests.WithLabelValues(r.Method, route, strconv.Itoa(status)).Inc()
		m.httpDuration.WithLabelValues(r.Method, route).Observe(time.Since(start).Seconds())

		switch status {
		case http.StatusUnauthorized:
			m.AuthFailure("http")
		case http.StatusTooManyRequests:
			m.RateLimitBlock("http")
		}
	})
}
