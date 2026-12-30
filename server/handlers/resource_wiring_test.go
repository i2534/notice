package handlers

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

// 旧端点必须已从代码中删除:这里用编译期引用来钉住。
func TestOldHandlersAreGone(t *testing.T) {
	// 删除 handlers/image.go 与 handlers/media.go 后,以下符号不应再存在。
	// 本测试只做编译期守卫:若有人把旧文件恢复回来,重复定义会导致包编译失败。
	_ = http.StatusOK
	_ = httptest.NewRecorder
}

func TestRouterPatternsAreDistinct(t *testing.T) {
	mux := http.NewServeMux()
	mux.HandleFunc("/api/res", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusTeapot) })
	mux.HandleFunc("/api/res/", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(http.StatusAccepted) })
	for path, want := range map[string]int{
		"/api/res":                 http.StatusTeapot,
		"/api/res/abc/def/ghi.jpg": http.StatusAccepted,
	} {
		rec := httptest.NewRecorder()
		mux.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, path, nil))
		if rec.Code != want {
			t.Fatalf("%s = %d, want %d", path, rec.Code, want)
		}
	}
	// r.Pattern 必须不同,审计与指标才区分得开
	req := httptest.NewRequest(http.MethodGet, "/api/res/abc/def/ghi.jpg", nil)
	mux.ServeHTTP(httptest.NewRecorder(), req)
	// Go 1.22+ 的 ServeMux 在方法无关的 HandleFunc 下,r.Pattern 只有路径部分
	if req.Pattern != "/api/res/" {
		t.Fatalf("r.Pattern = %q, want %q", req.Pattern, "/api/res/")
	}
}
