package ratelimit

import (
	"context"
	"net"
	"net/http"
	"strings"
)

type clientIPKey struct{}

// WithClientIP 把解析后的真实 IP 放入 request context。
func WithClientIP(ctx context.Context, ip string) context.Context {
	return context.WithValue(ctx, clientIPKey{}, ip)
}

// ClientIPFromContext 读取 WithClientIP 注入的 IP;无则返回空串。
func ClientIPFromContext(ctx context.Context) string {
	if v, ok := ctx.Value(clientIPKey{}).(string); ok {
		return v
	}
	return ""
}

// RealIPResolver 按受信代理配置解析客户端真实 IP。
type RealIPResolver struct {
	enabled bool
	cidrs   []*net.IPNet
}

// NewRealIPResolver 构造解析器;返回无法解析的 CIDR 条目(调用方应告警)。
func NewRealIPResolver(enabled bool, cidrs []string) (*RealIPResolver, []string) {
	var nets []*net.IPNet
	var bad []string
	for _, raw := range cidrs {
		c := strings.TrimSpace(raw)
		if c == "" {
			continue
		}
		if _, n, err := net.ParseCIDR(c); err == nil {
			nets = append(nets, n)
			continue
		}
		if ip := net.ParseIP(c); ip != nil {
			bits := 128
			if ip.To4() != nil {
				bits = 32
			}
			nets = append(nets, &net.IPNet{IP: ip, Mask: net.CIDRMask(bits, bits)})
			continue
		}
		bad = append(bad, c)
	}
	return &RealIPResolver{enabled: enabled, cidrs: nets}, bad
}

func (r *RealIPResolver) trust(ip net.IP) bool {
	for _, n := range r.cidrs {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

func hostOnly(remote string) string {
	if h, _, err := net.SplitHostPort(remote); err == nil {
		return h
	}
	return remote
}

func parseIPCandidate(s string) net.IP {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	s = strings.Trim(s, "[]")
	return net.ParseIP(s)
}

// Resolve 返回用于限流的客户端 IP。
func (r *RealIPResolver) Resolve(req *http.Request) string {
	if req == nil {
		return ""
	}
	if !r.enabled {
		// 未启用受信代理时绝不采信 X-Forwarded-For / X-Real-IP（任意客户端
		// 均可伪造，会绕过按 IP 限流与审计口径）；只取 socket 对端 RemoteAddr。
		return hostOnly(req.RemoteAddr)
	}
	remote := hostOnly(req.RemoteAddr)
	remoteIP := parseIPCandidate(remote)
	if remoteIP == nil || !r.trust(remoteIP) {
		if remoteIP != nil {
			return remoteIP.String()
		}
		return remote
	}
	if xff := req.Header.Get("X-Forwarded-For"); xff != "" {
		parts := strings.Split(xff, ",")
		for i := len(parts) - 1; i >= 0; i-- {
			if ip := parseIPCandidate(parts[i]); ip != nil && !r.trust(ip) {
				return ip.String()
			}
		}
		for _, p := range parts {
			if ip := parseIPCandidate(p); ip != nil {
				return ip.String()
			}
		}
	}
	if ip := parseIPCandidate(req.Header.Get("X-Real-IP")); ip != nil {
		return ip.String()
	}
	return remote
}
