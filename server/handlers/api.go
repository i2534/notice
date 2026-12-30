package handlers

import (
	"crypto/subtle"
	"encoding/json"
	"fmt"
	"net/http"

	"notice-server/broker"
	"notice-server/config"
	"notice-server/logger"
	"notice-server/ratelimit"
	"notice-server/store"
)

// HealthHandler 健康检查
func HealthHandler(w http.ResponseWriter, r *http.Request) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusOK)
	w.Write([]byte(`{"status":"ok"}`))
}

// StatusHandler 状态检查
func StatusHandler(b *broker.Broker, m *store.Manager, version, buildTime string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		w.WriteHeader(http.StatusOK)

		clientCount := b.ClientCount()
		// 状态页不返回消息数（因为需要 token）
		fmt.Fprintf(w, `{"status":"ok","clients":%d,"version":"%s","build_time":"%s"}`, clientCount, version, buildTime)
	}
}

// MessagesHandler 消息历史查询（游标分页）
// 参数: ?before_id=123&page_size=20&topic=notice&topic_prefix=notice/&since=...&until=...
//
// 返回 data 为 store.CursorResult;其中 total 是该 token 的消息总数(store 既有口径),
// 不是本次过滤条件的命中数;archived_upto 为已归档到的最大消息 id(未归档时由 omitempty 省略)。
// rewrite 非 nil 时,返回前对每条消息的 content 做资源 URL 重签(库里存的原文不动)。
func MessagesHandler(m *store.Manager, cfg *config.Config, rewrite func(content, baseURL string) string, limiters ...*ratelimit.Limiter) http.HandlerFunc {
	limiter := firstAuthLimiter(limiters)
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")

		// 获取并校验 Token（含限流）
		if !authorizeJSON(w, r, cfg.Auth.Token, limiter) {
			return
		}
		token := ExtractToken(r)

		// 解析查询参数（topic/时间过滤、互斥校验、游标与分页）
		filter, err := ParseMessagesQuery(r.URL.Query())
		if err != nil {
			w.WriteHeader(http.StatusBadRequest)
			json.NewEncoder(w).Encode(map[string]any{
				"success": false,
				"message": err.Error(),
			})
			return
		}

		// 使用 token 查询该用户的消息
		result, err := m.ListFiltered(token, filter)
		if err != nil {
			w.WriteHeader(http.StatusInternalServerError)
			json.NewEncoder(w).Encode(map[string]any{
				"success": false,
				"message": "查询失败: " + err.Error(),
			})
			return
		}
		// 空列表必须序列化为 [] 而不是 null，避免客户端对 data.messages 判空异常。
		if result != nil && result.Messages == nil {
			result.Messages = make([]store.Message, 0)
		}

		// 读出口重签:库里的 content 不改,只在响应里把已过期的资源 URL 换成当前访问窗口的签名
		if rewrite != nil {
			base := requestScheme(r) + "://" + r.Host
			for i := range result.Messages {
				result.Messages[i].Content = rewrite(result.Messages[i].Content, base)
			}
		}

		w.WriteHeader(http.StatusOK)
		json.NewEncoder(w).Encode(map[string]any{
			"success": true,
			"data":    result,
		})
	}
}

// ExtractToken 从请求中提取 Token（长度受限，防滥用）
func ExtractToken(r *http.Request) string {
	var token string
	if auth := r.Header.Get("Authorization"); auth != "" {
		if len(auth) > 7 && auth[:7] == "Bearer " {
			token = auth[7:]
		} else {
			token = auth
		}
	} else if token = r.Header.Get("X-Auth-Token"); token == "" {
		if q := r.URL.Query().Get("token"); q != "" {
			warnQueryTokenOnce(r)
			if AllowQueryTokenFromContext(r.Context()) {
				token = q
			}
		}
	}
	return TruncateToken(token, MaxTokenLength)
}

// ClientsHandler 客户端列表
func ClientsHandler(b *broker.Broker, cfg *config.Config, limiters ...*ratelimit.Limiter) http.HandlerFunc {
	limiter := firstAuthLimiter(limiters)
	return func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")

		if !authorizeJSON(w, r, cfg.Auth.Token, limiter) {
			return
		}

		type clientInfo struct {
			ID            string   `json:"id"`
			Remote        string   `json:"remote"`
			Subscriptions []string `json:"subscriptions"`
		}

		var clients []clientInfo
		for _, cl := range b.Clients() {
			if cl.ID == "inline" || len(cl.ID) == 0 || cl.ID[0] == '$' {
				continue
			}
			info := clientInfo{
				ID:     cl.ID,
				Remote: cl.Net.Remote,
			}
			for filter := range cl.State.Subscriptions.GetAll() {
				info.Subscriptions = append(info.Subscriptions, filter)
			}
			clients = append(clients, info)
		}

		if clients == nil {
			clients = []clientInfo{}
		}

		w.WriteHeader(http.StatusOK)
		json.NewEncoder(w).Encode(map[string]any{
			"success": true,
			"data":    clients,
		})
	}
}

// ValidateToken 校验 Token（常量时间比较；空期望 token 一律拒绝）。
func ValidateToken(r *http.Request, token string) bool {
	return tokenEqual(ExtractToken(r), token)
}

// tokenEqual 常量时间比较 token，并显式拒绝空期望 token。
func tokenEqual(got, want string) bool {
	if want == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(got), []byte(want)) == 1
}

// firstAuthLimiter 取可选参数里的第一个非 nil 限流器；未传或传 nil 时返回 nil。
func firstAuthLimiter(limiters []*ratelimit.Limiter) *ratelimit.Limiter {
	for _, l := range limiters {
		if l != nil {
			return l
		}
	}
	return nil
}

// authorizeJSON 统一 JSON 端点的鉴权与限流语义（与 WebhookHandler 一致）：
// 先查 IsBlocked（被拦截返回 429 JSON），认证失败返回 401 JSON 并记一次失败，
// 认证成功清除该 IP 的失败记录。limiter 为 nil 时只做 token 校验。
func authorizeJSON(w http.ResponseWriter, r *http.Request, expected string, limiter *ratelimit.Limiter) bool {
	clientIP := ratelimit.GetClientIP(r)
	attempted := ExtractToken(r)
	if limiter != nil && limiter.IsBlocked(clientIP, attempted) {
		logger.Warn("请求被拒绝，已触发限流", "ip", clientIP)
		w.WriteHeader(http.StatusTooManyRequests)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"success": false,
			"message": "请求过于频繁，请稍后再试",
		})
		return false
	}
	if !tokenEqual(attempted, expected) {
		if limiter != nil {
			limiter.RecordFailure(clientIP, attempted)
		}
		w.WriteHeader(http.StatusUnauthorized)
		_ = json.NewEncoder(w).Encode(map[string]any{
			"success": false,
			"message": "认证失败",
		})
		return false
	}
	if limiter != nil {
		limiter.RecordSuccess(clientIP)
	}
	return true
}
