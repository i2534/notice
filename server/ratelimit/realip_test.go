package ratelimit

import (
	"net/http/httptest"
	"testing"
)

// TestRealIPResolverDisabledIgnoresForwardedHeaders 安全契约（Wave 1 Batch 1）：
// trust_proxy.enabled=false（默认）时 Resolve 不得采信 X-Forwarded-For /
// X-Real-IP（任意客户端可伪造），只返回 RemoteAddr 的 host。
// 旧断言 Resolve == GetClientIP 已随不安全行为一并废弃：GetClientIP 仍会
// 优先读转发头，但 Resolve 在禁用时不再委托给它。
func TestRealIPResolverDisabledIgnoresForwardedHeaders(t *testing.T) {
	r, _ := NewRealIPResolver(false, nil)
	cases := []struct {
		name   string
		remote string
		xff    string
		xreal  string
		want   string
	}{
		{"忽略伪造 XFF", "203.0.113.9:5555", "1.2.3.4", "", "203.0.113.9"},
		{"忽略伪造 X-Real-IP", "203.0.113.9:5555", "", "5.6.7.8", "203.0.113.9"},
		{"同时忽略两者", "203.0.113.9:5555", "1.2.3.4", "5.6.7.8", "203.0.113.9"},
		{"无转发头取 RemoteAddr host", "203.0.113.9:5555", "", "", "203.0.113.9"},
		{"空 RemoteAddr 返回空串", "", "1.2.3.4", "5.6.7.8", ""},
		{"IPv6 RemoteAddr", "[::1]:1234", "1.2.3.4", "", "::1"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			req := httptest.NewRequest("GET", "/", nil)
			req.RemoteAddr = c.remote
			if c.xff != "" {
				req.Header.Set("X-Forwarded-For", c.xff)
			}
			if c.xreal != "" {
				req.Header.Set("X-Real-IP", c.xreal)
			}
			if got := r.Resolve(req); got != c.want {
				t.Fatalf("disabled Resolve = %q, want %q", got, c.want)
			}
		})
	}
}

func TestRealIPResolverReportsBadCIDRs(t *testing.T) {
	_, bad := NewRealIPResolver(true, []string{"10.0.0.0/8", "not-a-cidr"})
	if len(bad) != 1 || bad[0] != "not-a-cidr" {
		t.Fatalf("bad = %#v, want [not-a-cidr]", bad)
	}
}

func TestRealIPResolverEnabled(t *testing.T) {
	r, _ := NewRealIPResolver(true, []string{"10.0.0.0/8"})
	cases := []struct {
		name   string
		remote string
		xff    string
		xreal  string
		want   string
	}{
		{"受信代理取最右非受信", "10.0.0.1:1234", "203.0.113.5, 10.0.0.2", "", "203.0.113.5"},
		{"非受信来源忽略 XFF", "203.0.113.9:1234", "1.2.3.4", "", "203.0.113.9"},
		{"全受信取最左", "10.0.0.1:1234", "10.0.0.2, 10.0.0.3", "", "10.0.0.2"},
		{"非法段被跳过", "10.0.0.1:1234", "not-an-ip, 203.0.113.5", "", "203.0.113.5"},
		{"X-Real-IP 回退", "10.0.0.1:1234", "", "203.0.113.6", "203.0.113.6"},
		{"IPv6 方括号", "10.0.0.1:1234", "[2001:db8::1]", "", "2001:db8::1"},
		{"全部非法回退 RemoteAddr", "10.0.0.1:1234", "garbage", "", "10.0.0.1"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			req := httptest.NewRequest("GET", "/", nil)
			req.RemoteAddr = c.remote
			if c.xff != "" {
				req.Header.Set("X-Forwarded-For", c.xff)
			}
			if c.xreal != "" {
				req.Header.Set("X-Real-IP", c.xreal)
			}
			if got := r.Resolve(req); got != c.want {
				t.Fatalf("Resolve = %q, want %q", got, c.want)
			}
		})
	}
}
