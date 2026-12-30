package handlers

import (
	"context"
	"net/http"
	"sync"

	"notice-server/logger"
)

type allowQueryTokenKey struct{}
type queryTokenWarnKey struct{}

// WithAllowQueryToken 在 request context 中设置是否允许 ?token= 鉴权（缺省允许）。
func WithAllowQueryToken(ctx context.Context, allow bool) context.Context {
	return context.WithValue(ctx, allowQueryTokenKey{}, allow)
}

// AllowQueryTokenFromContext 读取开关；未设置时缺省 true（向后兼容）。
func AllowQueryTokenFromContext(ctx context.Context) bool {
	if v, ok := ctx.Value(allowQueryTokenKey{}).(bool); ok {
		return v
	}
	return true
}

// WithQueryTokenWarnOnce 为每个请求预置一次性告警器；应在中间件里调用。
func WithQueryTokenWarnOnce(ctx context.Context) context.Context {
	return context.WithValue(ctx, queryTokenWarnKey{}, &sync.Once{})
}

// warnQueryTokenOnce 每个请求最多告警一次（ExtractToken 单请求会被调用多次）。
func warnQueryTokenOnce(r *http.Request) {
	once, _ := r.Context().Value(queryTokenWarnKey{}).(*sync.Once)
	if once == nil {
		return
	}
	once.Do(func() {
		if AllowQueryTokenFromContext(r.Context()) {
			logger.Warn("检测到以 ?token= 查询参数鉴权，建议改用 Authorization: Bearer", "path", r.URL.Path)
		} else {
			logger.Warn("已禁用 ?token= 查询参数鉴权，该请求的查询参数凭证被忽略", "path", r.URL.Path)
		}
	})
}
