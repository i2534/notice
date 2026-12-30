package audit

import (
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestWithHTTPMapsRoutes(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	cred := func(*http.Request) string { return "token-x" }

	mux := http.NewServeMux()
	mux.HandleFunc("POST /webhook", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	mux.HandleFunc("GET /messages", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusUnauthorized) })

	h := WithHTTP(l, cred, mux)

	req := httptest.NewRequest("POST", "/webhook", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)
	if len(events) != 1 || events[0].Event != "webhook_publish" || events[0].Channel != "http" {
		t.Fatalf("events = %+v", events)
	}
	if events[0].CredentialRef == "" || events[0].CredentialRef == "token-x" {
		t.Fatalf("credential_ref 应为摘要, got %q", events[0].CredentialRef)
	}

	events = nil
	req = httptest.NewRequest("GET", "/messages", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)
	if len(events) != 1 || events[0].Event != "auth_failure" || events[0].Status != "401" {
		t.Fatalf("events = %+v", events)
	}
}

func TestWithHTTPSkipsUnrelatedRoutes(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusOK) })
	h := WithHTTP(l, func(*http.Request) string { return "" }, mux)
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/health", nil))
	if len(events) != 0 {
		t.Fatalf("/health 不应产生审计事件: %+v", events)
	}
}

// 映射表中非 2xx/401 的状态(如 301/500)不产生事件;无关路径的 401 也不产生事件。
func TestWithHTTPOnlyRecords2xxAndMapped401(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	mux := http.NewServeMux()
	mux.HandleFunc("POST /webhook", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusMovedPermanently) })
	mux.HandleFunc("GET /messages", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusInternalServerError) })
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusUnauthorized) })

	h := WithHTTP(l, func(*http.Request) string { return "" }, mux)
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("POST", "/webhook", nil))
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/messages", nil))
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/health", nil))
	if len(events) != 0 {
		t.Fatalf("非 2xx/映射外 401 不应产生审计事件: %+v", events)
	}
}

// 处理器未显式调用 WriteHeader 时,记录的状态码应为 200。
func TestWithHTTPTreatsUnsetStatusAs200(t *testing.T) {
	var events []Event
	l := New([]byte("p"), func(ev Event) { events = append(events, ev) })
	mux := http.NewServeMux()
	mux.HandleFunc("POST /webhook", func(w http.ResponseWriter, r *http.Request) { _, _ = w.Write([]byte("ok")) })
	h := WithHTTP(l, func(*http.Request) string { return "" }, mux)
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("POST", "/webhook", nil))
	if len(events) != 1 || events[0].Event != "webhook_publish" || events[0].Status != "200" {
		t.Fatalf("未显式写状态码应视为 200: %+v", events)
	}
}

type passthroughWriter struct {
	*httptest.ResponseRecorder
	flushed  bool
	readFrom bool
}

func (w *passthroughWriter) Flush() { w.flushed = true; w.ResponseRecorder.Flush() }

func (w *passthroughWriter) ReadFrom(src io.Reader) (int64, error) {
	w.readFrom = true
	return io.Copy(w.ResponseRecorder, src)
}

// auditStatusWriter 需透传 io.ReaderFrom / http.Flusher,并可通过 Unwrap 取回底层 writer。
func TestAuditStatusWriterPassesThroughAndUnwraps(t *testing.T) {
	inner := &passthroughWriter{ResponseRecorder: httptest.NewRecorder()}
	sw := &auditStatusWriter{ResponseWriter: inner}

	if _, err := sw.ReadFrom(strings.NewReader("hello")); err != nil {
		t.Fatalf("ReadFrom: %v", err)
	}
	if !inner.readFrom {
		t.Fatal("ReadFrom 未透传给底层 io.ReaderFrom")
	}
	sw.Flush()
	if !inner.flushed {
		t.Fatal("Flush 未透传给底层 http.Flusher")
	}
	if sw.Unwrap() != http.ResponseWriter(inner) {
		t.Fatal("Unwrap 应返回底层 ResponseWriter")
	}
	if got := inner.Body.String(); got != "hello" {
		t.Fatalf("body = %q", got)
	}
}
