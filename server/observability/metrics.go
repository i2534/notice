package observability

import (
	"encoding/json"
	"net/http"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"

	"notice-server/ratelimit"
)

// Metrics 持有独立 registry 与全部业务指标。
//
// 使用独立 registry(而非全局默认 registry)是为了让测试可重复构造,
// 并避免第三方库注册的指标混入 /metrics 输出。
type Metrics struct {
	reg *prometheus.Registry

	// clientsConnected 仅在无数据源时作为静态 Gauge 使用(测试场景)。
	clientsConnected prometheus.Gauge

	messagePublished prometheus.Counter
	messageStored    prometheus.Counter

	archivedMessages prometheus.CounterFunc
	archiveFailures  prometheus.CounterFunc

	// 资源指标由 SetResourceSources 延迟注入。
	resourceBlobs            prometheus.GaugeFunc
	resourceBytes            prometheus.GaugeFunc
	resourceRefs             prometheus.GaugeFunc
	resourceRefFailures      prometheus.GaugeFunc
	resourceUnreferenced     prometheus.GaugeFunc
	resourceQuotaRatio       prometheus.GaugeFunc
	resourceDedup            prometheus.CounterFunc
	resourceQuotaExceeded    prometheus.CounterFunc
	resourceGCDeleted        prometheus.CounterFunc
	resourceGCReclaimed      prometheus.CounterFunc
	resourceGCFailures       prometheus.CounterFunc
	resourceScanSeconds      prometheus.GaugeFunc
	resourceReconcileMissing prometheus.CounterFunc
	resourceReconcileDrift   prometheus.GaugeFunc
	resourceOrphans          prometheus.GaugeFunc

	authFailures   *prometheus.CounterVec
	rateLimitBlock *prometheus.CounterVec
	aclViolations  *prometheus.CounterVec

	httpRequests *prometheus.CounterVec
	httpDuration *prometheus.HistogramVec
}

// New 构造指标集并注册 Go 运行时与进程指标。
//
// clientCount 提供当前在线客户端数:非 nil 时 notice_clients_connected 注册为动态
// GaugeFunc;为 nil 时退化为静态 Gauge(供测试使用)。两条路径互斥,只会注册其一。
// 归档相关指标由 SetArchiveSources 延迟注入。
func New(clientCount func() float64) *Metrics {
	reg := prometheus.NewRegistry()
	m := &Metrics{reg: reg}

	m.messagePublished = prometheus.NewCounter(prometheus.CounterOpts{
		Name: "notice_messages_published_total",
		Help: "经 broker 入口发布的 MQTT 消息数(排除 $ 前缀主题)",
	})
	m.messageStored = prometheus.NewCounter(prometheus.CounterOpts{
		Name: "notice_messages_stored_total",
		Help: "写入消息历史的条数",
	})
	m.authFailures = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "notice_auth_failures_total",
		Help: "认证失败次数",
	}, []string{"channel"})
	m.rateLimitBlock = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "notice_rate_limit_blocks_total",
		Help: "限流拦截次数",
	}, []string{"channel"})
	m.aclViolations = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "notice_acl_violations_total",
		Help: "ACL 违规次数(read 为投递期读检查)",
	}, []string{"direction"})
	m.httpRequests = prometheus.NewCounterVec(prometheus.CounterOpts{
		Name: "notice_http_requests_total",
		Help: "HTTP 请求数",
	}, []string{"method", "route", "status"})
	m.httpDuration = prometheus.NewHistogramVec(prometheus.HistogramOpts{
		Name:    "notice_http_request_duration_seconds",
		Help:    "HTTP 请求耗时",
		Buckets: prometheus.DefBuckets,
	}, []string{"method", "route"})

	if clientCount != nil {
		reg.MustRegister(prometheus.NewGaugeFunc(prometheus.GaugeOpts{
			Name: "notice_clients_connected",
			Help: "当前连接的 MQTT 客户端数",
		}, clientCount))
	} else {
		m.clientsConnected = prometheus.NewGauge(prometheus.GaugeOpts{
			Name: "notice_clients_connected",
			Help: "当前连接的 MQTT 客户端数",
		})
		reg.MustRegister(m.clientsConnected)
	}

	reg.MustRegister(
		m.messagePublished, m.messageStored,
		m.authFailures, m.rateLimitBlock, m.aclViolations,
		m.httpRequests, m.httpDuration,
		collectors.NewGoCollector(),
		collectors.NewProcessCollector(collectors.ProcessCollectorOpts{}),
	)

	return m
}

// SetArchiveSources 注入归档计数来源(store 侧提供聚合值)。
// 必须在指标开始被抓取前调用一次;重复调用会因重复注册而 panic。
func (m *Metrics) SetArchiveSources(archived, failures func() float64) {
	m.archivedMessages = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_archived_messages_total",
		Help: "已归档的消息条数",
	}, archived)
	m.archiveFailures = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_archive_failures_total",
		Help: "归档失败次数",
	}, failures)
	m.reg.MustRegister(m.archivedMessages, m.archiveFailures)
}

// ResourceSourceSet 是资源指标的数据源集合。
// 用结构体而不是一长串闭包:后者极易出现形参与实参数量不匹配。
type ResourceSourceSet struct {
	// Stats 返回 (资源数, 总字节, 强引用边数, 引用登记失败数, 无强引用资源数)。
	Stats func() (count, bytes, refs, refFailures, unreferenced int64)

	QuotaUsedRatio   func() float64
	DedupHits        func() float64
	QuotaExceeded    func() float64
	GCDeleted        func() float64
	GCReclaimed      func() float64
	GCFailures       func() float64
	ScanSeconds      func() float64
	ReconcileMissing func() float64
	ReconcileDrift   func() float64
	OrphanTotals     func() float64
}

// SetResourceSources 注入资源指标来源。只能调用一次(与 SetArchiveSources 同模式):
// 重复调用会因 MustRegister 重复注册而 panic。
func (m *Metrics) SetResourceSources(s ResourceSourceSet) {
	m.resourceBlobs = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_blobs_total", Help: "资源索引中的资源数",
	}, func() float64 { c, _, _, _, _ := s.Stats(); return float64(c) })
	m.resourceBytes = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_bytes", Help: "资源占用总字节",
	}, func() float64 { _, b, _, _, _ := s.Stats(); return float64(b) })
	m.resourceRefs = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_refs_total", Help: "强引用边总数",
	}, func() float64 { _, _, r, _, _ := s.Stats(); return float64(r) })
	m.resourceRefFailures = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_ref_failures_total", Help: "引用登记失败累计",
	}, func() float64 { _, _, _, f, _ := s.Stats(); return float64(f) })
	m.resourceUnreferenced = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_unreferenced_total", Help: "当前无强引用的资源数",
	}, func() float64 { _, _, _, _, u := s.Stats(); return float64(u) })
	m.resourceQuotaRatio = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_quota_used_ratio", Help: "全局配额占用比(0-1;不限时为 0)",
	}, s.QuotaUsedRatio)
	m.resourceDedup = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_dedup_hits_total", Help: "内容去重命中累计",
	}, s.DedupHits)
	m.resourceQuotaExceeded = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_quota_exceeded_total", Help: "配额拒绝累计",
	}, s.QuotaExceeded)
	m.resourceGCDeleted = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_gc_deleted_total", Help: "GC 删除资源累计",
	}, s.GCDeleted)
	m.resourceGCReclaimed = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_gc_reclaimed_bytes_total", Help: "GC 回收字节累计",
	}, s.GCReclaimed)
	m.resourceGCFailures = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_gc_failures_total", Help: "GC 失败累计",
	}, s.GCFailures)
	m.resourceScanSeconds = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_lifecycle_scan_duration_seconds", Help: "最近一轮生命周期扫描耗时(秒)",
	}, s.ScanSeconds)
	m.resourceReconcileMissing = prometheus.NewCounterFunc(prometheus.CounterOpts{
		Name: "notice_resource_reconcile_missing_total", Help: "索引有而 blob 缺失的累计发现次数",
	}, s.ReconcileMissing)
	m.resourceReconcileDrift = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_reconcile_drift_bytes", Help: "最近一轮计数校正的绝对漂移字节",
	}, s.ReconcileDrift)
	m.resourceOrphans = prometheus.NewGaugeFunc(prometheus.GaugeOpts{
		Name: "notice_resource_reconcile_orphan_totals", Help: "最近一轮对账发现的陈旧孤儿候选数",
	}, s.OrphanTotals)
	m.reg.MustRegister(
		m.resourceBlobs, m.resourceBytes, m.resourceRefs, m.resourceRefFailures, m.resourceUnreferenced,
		m.resourceQuotaRatio, m.resourceDedup, m.resourceQuotaExceeded,
		m.resourceGCDeleted, m.resourceGCReclaimed, m.resourceGCFailures,
		m.resourceScanSeconds, m.resourceReconcileMissing, m.resourceReconcileDrift, m.resourceOrphans,
	)
}

// Registry 返回内部独立 registry。
func (m *Metrics) Registry() *prometheus.Registry { return m.reg }

// AuthFailure 记录一次认证失败(channel 为 http/mqtt)。
func (m *Metrics) AuthFailure(channel string) { m.authFailures.WithLabelValues(channel).Inc() }

// RateLimitBlock 记录一次限流拦截(channel 为 http/mqtt)。
func (m *Metrics) RateLimitBlock(channel string) { m.rateLimitBlock.WithLabelValues(channel).Inc() }

// ACLViolation 记录一次 ACL 违规(direction 为 read/write)。
func (m *Metrics) ACLViolation(direction string) { m.aclViolations.WithLabelValues(direction).Inc() }

// MessagePublished 记录一条经 broker 入口发布的消息。
func (m *Metrics) MessagePublished() { m.messagePublished.Inc() }

// MessageStored 记录一条写入消息历史的消息。
func (m *Metrics) MessageStored() { m.messageStored.Inc() }

// MetricsHandler 返回 /metrics handler。
//
// requireToken 为 true 且 validate 非 nil 时先校验请求,校验失败返回 401 且不输出指标内容;
// 传入可选 authLimiter 时与 WebhookHandler 一致:先查 IsBlocked(被拦截返回 429 JSON),
// 认证失败记失败、成功清除失败记录;authLimiter 为 nil 时安全跳过限流以保持单测兼容。
// 其余情况(requireToken=false 或 validate=nil)直接输出指标。
func MetricsHandler(reg *prometheus.Registry, requireToken bool, validate func(*http.Request) bool, limiters ...*ratelimit.Limiter) http.Handler {
	h := promhttp.HandlerFor(reg, promhttp.HandlerOpts{})
	if !requireToken || validate == nil {
		return h
	}
	var limiter *ratelimit.Limiter
	for _, l := range limiters {
		if l != nil {
			limiter = l
			break
		}
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		clientIP := ratelimit.GetClientIP(r)
		attempted := metricsAttemptedToken(r)
		if limiter != nil && limiter.IsBlocked(clientIP, attempted) {
			w.Header().Set("Content-Type", "application/json")
			w.WriteHeader(http.StatusTooManyRequests)
			_ = json.NewEncoder(w).Encode(map[string]any{
				"success": false,
				"message": "请求过于频繁，请稍后再试",
			})
			return
		}
		if !validate(r) {
			if limiter != nil {
				limiter.RecordFailure(clientIP, attempted)
			}
			http.Error(w, "认证失败", http.StatusUnauthorized)
			return
		}
		if limiter != nil {
			limiter.RecordSuccess(clientIP)
		}
		h.ServeHTTP(w, r)
	})
}

// metricsAttemptedToken 按 HTTP 鉴权同口径提取本次尝试的凭据(供限流按凭证计数)。
func metricsAttemptedToken(r *http.Request) string {
	if auth := r.Header.Get("Authorization"); auth != "" {
		if len(auth) > 7 && auth[:7] == "Bearer " {
			return auth[7:]
		}
		return auth
	}
	if token := r.Header.Get("X-Auth-Token"); token != "" {
		return token
	}
	return r.URL.Query().Get("token")
}
