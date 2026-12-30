package audit

import (
	"io"
	"net/http"
	"strconv"
	"strings"

	"notice-server/ratelimit"
)

// 需要审计的路由模式 → 事件名。未列出的路径不产生事件。
var httpEventByRoute = map[string]string{
	"/webhook":          "webhook_publish",
	"/messages":         "messages_query",
	"/api/clients":      "client_list",
	"/api/res":          "upload",
	"/metrics":          "metrics_access",
}

type auditStatusWriter struct {
	http.ResponseWriter
	status int
}

func (w *auditStatusWriter) WriteHeader(code int) {
	if w.status == 0 {
		w.status = code
	}
	w.ResponseWriter.WriteHeader(code)
}

func (w *auditStatusWriter) Write(b []byte) (int, error) {
	if w.status == 0 {
		w.status = http.StatusOK
	}
	return w.ResponseWriter.Write(b)
}

func (w *auditStatusWriter) ReadFrom(src io.Reader) (int64, error) {
	if rf, ok := w.ResponseWriter.(io.ReaderFrom); ok {
		return rf.ReadFrom(src)
	}
	return io.Copy(w.ResponseWriter, src)
}

func (w *auditStatusWriter) Flush() {
	if f, ok := w.ResponseWriter.(http.Flusher); ok {
		f.Flush()
	}
}

func (w *auditStatusWriter) Unwrap() http.ResponseWriter { return w.ResponseWriter }

// WithHTTP 在请求结束后按路由与状态码产生一条审计事件。
// 认证失败(401)统一在此记录一次;成功则记录对应的业务事件。
func WithHTTP(l *Logger, cred func(*http.Request) string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		sw := &auditStatusWriter{ResponseWriter: w}
		next.ServeHTTP(sw, r)

		status := sw.status
		if status == 0 {
			status = http.StatusOK
		}
		route := r.Pattern
		if i := strings.IndexByte(route, ' '); i >= 0 {
			route = route[i+1:] // Request.Pattern 形如 "POST /webhook",去掉方法前缀
		}
		if route == "" {
			route = r.URL.Path
		}

		name, audited := httpEventByRoute[route]
		switch {
		case status == http.StatusUnauthorized && audited:
			name = "auth_failure"
		case audited && status >= 200 && status < 300:
			// name 已在 map 中
		default:
			return
		}

		token := ""
		if cred != nil {
			token = cred(r)
		}
		l.Log(Event{
			Event:         name,
			IP:            ratelimit.GetClientIP(r),
			Channel:       "http",
			Method:        r.Method,
			Path:          route,
			Status:        strconv.Itoa(status),
			CredentialRef: l.CredentialRef(token),
		})
	})
}
