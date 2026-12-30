# notice-server 可观测性(/metrics,S7)实施计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 为 notice-server 增加 Prometheus `/metrics` 端点,暴露客户端数、消息发布/入库、认证失败、限流拦截、ACL 违规、HTTP 请求与归档计数,并默认要求 token。

**Architecture:** 新增 `server/observability` 包持有自定义 `prometheus.Registry`;**broker 不依赖指标库**,而是通过注入的 `broker.MetricsSink` 接口上报计数;`store` 暴露归档计数访问器供 `CounterFunc` 读取。

**Tech Stack:** Go 1.25、`github.com/prometheus/client_golang`、标准库 `net/http`。

**Spec:** `docs/superpowers/specs/2026-09-13-server-hardening-design.md`(第 2 版;本计划覆盖其 §6 WS-C 的 S7)

## Global Constraints

- 约束 C1 随迁友好:broker/handlers 不 import 指标库;计数经接口注入。
- 约束 C3 可回退:`observability.metrics_enabled=false` 时**不注册** `/metrics` 路由(访问 404)。
- 约束 C7 观测优先:本期只加指标,不改任何授权/限流行为。
- 配置名与默认值(原样照抄):`observability.metrics_enabled`(默认 `true`)、`observability.metrics_require_token`(默认 `true`)。
- 指标命名与口径(原样照抄):`notice_clients_connected`、`notice_messages_stored_total`、`notice_messages_published_total`(**排除 `$` 前缀主题**,ingress 计一次)、`notice_auth_failures_total{channel}`、`notice_rate_limit_blocks_total{channel}`、`notice_acl_violations_total{direction}`、`notice_http_requests_total{method,route,status}`、`notice_http_request_duration_seconds`、`notice_archived_messages_total`、`notice_archive_failures_total`。
- **不使用 token 等高基数标签**;`route` 取 `r.Pattern`,未匹配/静态资源归并 `route="other"`。
- 单测必须使用**独立 registry**(不得用全局默认 registry,否则重复注册会 panic)。
- **前置依赖**:本计划必须在 **P1(安全)** 与 **P2(存储)** 完成后执行——P1 提供 `resolver`/`authPolicy`/`httpx.*`/`handlers.ExtractToken`,`P2` 提供 `NewManagerWithArchive`/`ArchiveConfig`/`ArchiveFailures`(Task 4 追加的测试用到 `time`,需确认 `store_archive_test.go` 已 import)。
- 注意:`r.Pattern` 含方法前缀(如 `GET /messages`),必须剥离;且**读 `r.Pattern` 的中间件必须直接包住 `DefaultServeMux`**,否则因上游 `r.WithContext` 换过 request 而恒为空。
- 测试命令一律在 `server/` 下执行。
- Commit 信息使用简体中文。

---

## 文件结构

| 文件 | 职责 | 动作 |
|---|---|---|
| `server/config/config.go` | `ObservabilityConfig` + 默认值 | 修改 |
| `server/config/observability_config_test.go` | 配置默认值测试 | 新增 |
| `server/observability/metrics.go` | registry、指标定义、`MetricsSink` 实现、`/metrics` handler | 新增 |
| `server/observability/metrics_test.go` | 指标注册与 handler 测试 | 新增 |
| `server/observability/http.go` | HTTP 请求计数与耗时中间件 | 新增 |
| `server/observability/http_test.go` | 中间件测试 | 新增 |
| `server/broker/metrics_hook.go` | `MetricsSink` 接口 + `MetricsHook` | 新增 |
| `server/broker/broker.go` | 注入 sink,`AuthHook` 计数,`MessageStoreHook` 计数 | 修改 |
| `server/store/store.go` | 归档计数访问器 | 修改 |
| `server/main.go` | 组装 registry、中间件、`/metrics` 路由 | 修改 |

---

### Task 1: 依赖、配置与指标骨架

**Files:**
- Modify: `server/config/config.go`
- Create: `server/observability/metrics.go`
- Test: `server/config/observability_config_test.go`、`server/observability/metrics_test.go`

**Interfaces:**
- Consumes: 无。
- Produces:
  - `config.ObservabilityConfig{MetricsEnabled, MetricsRequireToken bool}`(挂在 `Config.Observability`)
  - `observability.New(clientCount func() float64) *Metrics`
  - `(*Metrics).Registry() *prometheus.Registry`
  - `(*Metrics).AuthFailure/RateLimitBlock/ACLViolation/MessagePublished/MessageStored`
  - `observability.MetricsHandler(reg *prometheus.Registry, requireToken bool, validate func(*http.Request) bool) http.Handler`

- [ ] **Step 1: 拉取依赖**

Run:
```bash
cd server && go get github.com/prometheus/client_golang@latest && go mod tidy
```
把 `go.mod` 中解析到的版本记下来(后续 CI 用同一版本)。

- [ ] **Step 2: 写失败测试**

新建 `server/config/observability_config_test.go`:

```go
package config

import "testing"

func TestObservabilityDefaults(t *testing.T) {
	cfg := defaultConfig()
	if !cfg.Observability.MetricsEnabled {
		t.Fatal("MetricsEnabled 默认应为 true")
	}
	if !cfg.Observability.MetricsRequireToken {
		t.Fatal("MetricsRequireToken 默认应为 true")
	}
}
```

新建 `server/observability/metrics_test.go`:

```go
package observability

import (
	"strings"
	"testing"

	"github.com/prometheus/client_golang/prometheus/testutil"
)

func TestMetricsCountersAndNaming(t *testing.T) {
	m := New(func() float64 { return 3 })
	m.AuthFailure("http")
	m.AuthFailure("mqtt")
	m.RateLimitBlock("http")
	m.ACLViolation("write")
	m.MessagePublished()
	m.MessageStored()
	// vec 只有在产生过至少一个子指标后才会被 Gather 输出
	m.httpRequests.WithLabelValues("GET", "/x", "200").Inc()
	m.httpDuration.WithLabelValues("GET", "/x").Observe(0.01)

	if got := testutil.ToFloat64(m.authFailures.WithLabelValues("http")); got != 1 {
		t.Fatalf("authFailures(http) = %v", got)
	}
	if got := testutil.ToFloat64(m.messagePublished); got != 1 {
		t.Fatalf("messagePublished = %v", got)
	}
	if got := testutil.ToFloat64(m.messageStored); got != 1 {
		t.Fatalf("messageStored = %v", got)
	}
	if got := testutil.ToFloat64(m.aclViolations.WithLabelValues("write")); got != 1 {
		t.Fatalf("aclViolations(write) = %v", got)
	}
	if got := gaugeValue(t, m.Registry(), "notice_clients_connected"); got != 3 {
		t.Fatalf("clientsConnected = %v", got)
	}
	names := registryMetricNames(t, m.Registry())
	for _, want := range []string{
		"notice_clients_connected",
		"notice_messages_stored_total",
		"notice_messages_published_total",
		"notice_auth_failures_total",
		"notice_rate_limit_blocks_total",
		"notice_acl_violations_total",
		"notice_http_requests_total",
		"notice_http_request_duration_seconds",
	} {
		if !strings.Contains(names, want) {
			t.Fatalf("registry 缺少指标 %s\n%s", want, names)
		}
	}
}
```

- [ ] **Step 3: 运行测试确认失败**

Run: `cd server && go test ./observability/ ./config/ -run 'TestMetricsCountersAndNaming|TestObservabilityDefaults' -v`
Expected: FAIL(`undefined: New`、`cfg.Observability undefined`、`undefined: gaugeValue`)

- [ ] **Step 4: 加配置**

在 `server/config/config.go` 的 `Config` 增加 `Observability ObservabilityConfig \`yaml:"observability"\``,并新增:

```go
// ObservabilityConfig 可观测性配置
type ObservabilityConfig struct {
	MetricsEnabled      bool `yaml:"metrics_enabled" env:"OBSERVABILITY_METRICS_ENABLED"`
	MetricsRequireToken bool `yaml:"metrics_require_token" env:"OBSERVABILITY_METRICS_REQUIRE_TOKEN"`
}
```

`defaultConfig()` 增加 `Observability: ObservabilityConfig{MetricsEnabled: true, MetricsRequireToken: true}`;`server/config.yaml` 增加同名两行的 `observability:` 段。

- [ ] **Step 5: 实现指标骨架**

新建 `server/observability/metrics.go`:

```go
package observability

import (
	"net/http"

	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/collectors"
	"github.com/prometheus/client_golang/prometheus/promhttp"
)

// Metrics 持有独立 registry 与全部指标。
type Metrics struct {
	reg *prometheus.Registry

	clientsConnected prometheus.Gauge

	messagePublished prometheus.Counter
	messageStored    prometheus.Counter
	archivedMessages prometheus.CounterFunc
	archiveFailures  prometheus.CounterFunc

	authFailures   *prometheus.CounterVec
	rateLimitBlock *prometheus.CounterVec
	aclViolations  *prometheus.CounterVec

	httpRequests *prometheus.CounterVec
	httpDuration *prometheus.HistogramVec
}

// New 构造指标集。clientCount 提供在线客户端数;archived/failures 由调用方在参数中补齐时使用 SetArchiveSources。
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

	// notice_clients_connected 两条互斥路径:有数据源用 GaugeFunc,否则用静态 Gauge(测试用)。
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

// SetArchiveSources 注入归档计数来源(store 侧提供)。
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

// Registry 返回内部 registry(测试可直接抓取)。
func (m *Metrics) Registry() *prometheus.Registry { return m.reg }

func (m *Metrics) AuthFailure(channel string)   { m.authFailures.WithLabelValues(channel).Inc() }
func (m *Metrics) RateLimitBlock(channel string) { m.rateLimitBlock.WithLabelValues(channel).Inc() }
func (m *Metrics) ACLViolation(direction string) { m.aclViolations.WithLabelValues(direction).Inc() }
func (m *Metrics) MessagePublished()             { m.messagePublished.Inc() }
func (m *Metrics) MessageStored()                { m.messageStored.Inc() }

// MetricsHandler 返回 /metrics handler;requireToken=true 时先校验。
func MetricsHandler(reg *prometheus.Registry, requireToken bool, validate func(*http.Request) bool) http.Handler {
	h := promhttp.HandlerFor(reg, promhttp.HandlerOpts{})
	if !requireToken || validate == nil {
		return h
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if !validate(r) {
			http.Error(w, "认证失败", http.StatusUnauthorized)
			return
		}
		h.ServeHTTP(w, r)
	})
}
```

> 说明:`New(func() float64 { return 3 })` 走 GaugeFunc 分支,因此测试断言必须从 registry 抓取(见 Step 6),不要直接读 `m.clientsConnected`。

- [ ] **Step 6: 补齐测试辅助函数**

在 `server/observability/metrics_test.go` 中追加以下辅助函数(Step 2 的断言已使用 `gaugeValue`):

```go
func registryMetricNames(t *testing.T, reg *prometheus.Registry) string {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	var b strings.Builder
	for _, mf := range mfs {
		b.WriteString(mf.GetName())
		b.WriteByte('\n')
	}
	return b.String()
}

func gaugeValue(t *testing.T, reg *prometheus.Registry, name string) float64 {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	for _, mf := range mfs {
		if mf.GetName() != name {
			continue
		}
		for _, m := range mf.GetMetric() {
			if g := m.GetGauge(); g != nil {
				return g.GetValue()
			}
		}
	}
	t.Fatalf("未找到 gauge %s", name)
	return 0
}
```


- [ ] **Step 7: 运行测试确认通过**

Run: `cd server && go test ./observability/ ./config/ -v`
Expected: PASS

- [ ] **Step 8: 提交**

```bash
git add server/go.mod server/go.sum server/config/config.go server/config.yaml server/config/observability_config_test.go server/observability/
git commit -m "feat(observability): 新增 metrics 骨架与配置项(prometheus 独立 registry)"
```

---

### Task 2: broker 侧计数(接口注入)

**Files:**
- Create: `server/broker/metrics_hook.go`
- Modify: `server/broker/broker.go`
- Test: `server/broker/metrics_hook_test.go`

**Interfaces:**
- Consumes: `observability.Metrics` 的方法集(满足 `broker.MetricsSink`)。
- Produces:
  - `broker.MetricsSink` 接口:`AuthFailure(channel string)`、`RateLimitBlock(channel string)`、`ACLViolation(direction string)`、`MessagePublished()`、`MessageStored()`
  - `broker.Config.Metrics MetricsSink`

- [ ] **Step 1: 写失败测试**

新建 `server/broker/metrics_hook_test.go`:

```go
package broker

import (
	"testing"

	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

type fakeSink struct {
	published int
	stored    int
}

func (f *fakeSink) AuthFailure(string)    {}
func (f *fakeSink) RateLimitBlock(string) {}
func (f *fakeSink) ACLViolation(string)   {}
func (f *fakeSink) MessagePublished()     { f.published++ }
func (f *fakeSink) MessageStored()        { f.stored++ }

func TestMetricsHookSkipsDollarTopics(t *testing.T) {
	sink := &fakeSink{}
	h := &MetricsHook{sink: sink}
	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "$notice/ping"}); err != nil {
		t.Fatal(err)
	}
	if sink.published != 0 {
		t.Fatalf("$ 主题不应计入 published = %d", sink.published)
	}
	if _, err := h.OnPublish(nil, packets.Packet{TopicName: "notice/a"}); err != nil {
		t.Fatal(err)
	}
	if sink.published != 1 {
		t.Fatalf("published = %d, want 1", sink.published)
	}
}

var _ mqtt.Hook = (*MetricsHook)(nil)
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./broker/ -run TestMetricsHook -v`
Expected: FAIL(`undefined: MetricsHook`)

- [ ] **Step 3: 实现接口与钩子**

新建 `server/broker/metrics_hook.go`:

```go
package broker

import (
	mqtt "github.com/mochi-mqtt/server/v2"
	"github.com/mochi-mqtt/server/v2/packets"
)

// MetricsSink 由外部注入的计数接口;broker 不依赖任何具体指标库。
type MetricsSink interface {
	AuthFailure(channel string)
	RateLimitBlock(channel string)
	ACLViolation(direction string)
	MessagePublished()
	MessageStored()
}

// MetricsHook 统计经 broker 入口发布的消息(排除 $ 前缀系统主题)。
type MetricsHook struct {
	mqtt.HookBase
	sink MetricsSink
}

func (h *MetricsHook) ID() string { return "metrics" }

func (h *MetricsHook) Provides(b byte) bool { return b == mqtt.OnPublish }

func (h *MetricsHook) OnPublish(cl *mqtt.Client, pk packets.Packet) (packets.Packet, error) {
	if h.sink == nil {
		return pk, nil
	}
	if len(pk.TopicName) > 0 && pk.TopicName[0] != '$' {
		h.sink.MessagePublished()
	}
	return pk, nil
}
```

- [ ] **Step 4: 在 broker 里注入并计数**

`server/broker/broker.go`:

1) `Config` 增加 `Metrics MetricsSink`;2) `AuthHook` 增加 `metrics MetricsSink`;3) `MessageStoreHook` 增加 `metrics MetricsSink`。

4) `Start` 中注册指标钩子(放在 ACL/Auth 之后):

```go
	if b.config.Metrics != nil {
		if err := b.server.AddHook(&MetricsHook{sink: b.config.Metrics}, nil); err != nil {
			return err
		}
	}
```

并把 `AddHook(&AuthHook{...})` 与 `AddHook(&MessageStoreHook{...})` 分别补上 `metrics: b.config.Metrics`。

5) `AuthHook.OnConnectAuthenticate` 中:

- 命中限流拒绝时(`IsBlocked` 为真):

```go
		if h.metrics != nil {
			h.metrics.RateLimitBlock("mqtt")
		}
```

- 认证失败时(`return false` 之前):

```go
	if h.metrics != nil {
		h.metrics.AuthFailure("mqtt")
	}
```

6) `AuthHook.OnACLCheck` 中,在 `!allowed` 分支内:

```go
		if h.metrics != nil {
			h.metrics.ACLViolation(direction)
		}
```

7) `MessageStoreHook.OnPublish` 中,在 `saved` 成功之后:

```go
	if h.metrics != nil {
		h.metrics.MessageStored()
	}
```

- [ ] **Step 5: 运行测试确认通过**

Run: `cd server && go test ./broker/ -v && go build ./... && go test ./...`
Expected: PASS

- [ ] **Step 6: 提交**

```bash
git add server/broker/metrics_hook.go server/broker/metrics_hook_test.go server/broker/broker.go
git commit -m "feat(broker): 注入 MetricsSink 接口并上报发布/入库/认证/限流/ACL 计数"
```

---

### Task 3: HTTP 指标中间件

**Files:**
- Create: `server/observability/http.go`
- Test: `server/observability/http_test.go`

**Interfaces:**
- Consumes: `Metrics`(Task 1)。
- Produces: `observability.WithHTTPMetrics(m *Metrics, next http.Handler) http.Handler`

- [ ] **Step 1: 写失败测试**

新建 `server/observability/http_test.go`:

```go
package observability

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestHTTPMetricsRouteAndStatus(t *testing.T) {
	m := New(nil)
	mux := http.NewServeMux()
	mux.HandleFunc("GET /messages", func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusUnauthorized)
	})
	h := WithHTTPMetrics(m, mux)

	req := httptest.NewRequest("GET", "/messages", nil)
	h.ServeHTTP(httptest.NewRecorder(), req)

	if got := counterValue(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "/messages", "status": "401"}); got != 1 {
		t.Fatalf("requests_total = %v, want 1", got)
	}
	if got := counterValue(t, m.Registry(), "notice_auth_failures_total", map[string]string{"channel": "http"}); got != 1 {
		t.Fatalf("auth_failures(http) = %v, want 1", got)
	}
}

func TestHTTPMetricsUnmatchedRouteBecomesOther(t *testing.T) {
	m := New(nil)
	h := WithHTTPMetrics(m, http.NotFoundHandler())
	h.ServeHTTP(httptest.NewRecorder(), httptest.NewRequest("GET", "/nope", nil))
	if got := counterValue(t, m.Registry(), "notice_http_requests_total", map[string]string{"method": "GET", "route": "other", "status": "404"}); got != 1 {
		t.Fatalf("未匹配路径应归并为 route=other, got %v", got)
	}
}
```

同时新建 `server/observability/gather_test.go`(测试辅助,两个测试文件共用):

```go
package observability

import (
	"testing"

	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

func counterValue(t *testing.T, reg *prometheus.Registry, name string, labels map[string]string) float64 {
	t.Helper()
	mfs, err := reg.Gather()
	if err != nil {
		t.Fatal(err)
	}
	for _, mf := range mfs {
		if mf.GetName() != name {
			continue
		}
		for _, m := range mf.GetMetric() {
			if labelsMatch(m, labels) {
				if c := m.GetCounter(); c != nil {
					return c.GetValue()
				}
			}
		}
	}
	return 0
}

func labelsMatch(m *dto.Metric, want map[string]string) bool {
	got := map[string]string{}
	for _, lp := range m.GetLabel() {
		got[lp.GetName()] = lp.GetValue()
	}
	for k, v := range want {
		if got[k] != v {
			return false
		}
	}
	return true
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./observability/ -run TestHTTPMetrics -v`
Expected: FAIL(`undefined: WithHTTPMetrics`)

- [ ] **Step 3: 实现中间件**

新建 `server/observability/http.go`:

```go
package observability

import (
	"io"
	"net/http"
	"strconv"
	"strings"
	"time"
)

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
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./observability/ -v`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/observability/http.go server/observability/http_test.go server/observability/gather_test.go
git commit -m "feat(observability): HTTP 指标中间件(route=r.Pattern,未匹配归并 other,401/429 计数)"
```

---

### Task 4: store 归档计数访问器

**Files:**
- Modify: `server/store/store.go`
- Test: `server/store/store_archive_test.go`(追加)

**Interfaces:**
- Consumes: `TokenStore.failures`(Plan 2)。
- Produces:
  - `(*TokenStore).Archived() uint64`
  - `(*Manager).ArchivedTotal() uint64`
  - `(*Manager).ArchiveFailuresTotal() uint64`

- [ ] **Step 1: 写失败测试**

在 `server/store/store_archive_test.go` 追加(若该文件尚未 import `time`,一并补上):

```go
func TestManagerArchiveTotals(t *testing.T) {
	dir := t.TempDir()
	m := NewManagerWithArchive(dir, true, badgeropts.Params{}, ArchiveConfig{Enabled: true, MaxPerToken: 2, BatchSize: 1})
	defer m.Close()

	for i := 0; i < 4; i++ {
		if _, err := m.Save("tok", "notice", "t", "c", nil); err != nil {
			t.Fatal(err)
		}
	}
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && m.ArchivedTotal() == 0 {
		time.Sleep(20 * time.Millisecond)
	}
	if m.ArchivedTotal() == 0 {
		t.Fatal("ArchivedTotal 应大于 0")
	}
	if m.ArchiveFailuresTotal() != 0 {
		t.Fatalf("ArchiveFailuresTotal = %d, want 0", m.ArchiveFailuresTotal())
	}
}
```

- [ ] **Step 2: 运行测试确认失败**

Run: `cd server && go test ./store/ -run TestManagerArchiveTotals -v`
Expected: FAIL(`m.ArchivedTotal undefined`)

- [ ] **Step 3: 加 archived 计数与访问器**

`TokenStore` 增加 `archived atomic.Uint64`;在 `archiveBatch` 删除成功之后追加:

```go
	ts.archived.Add(uint64(len(batch)))
```

新增:

```go
// Archived 返回该 token 已归档的消息条数。
func (ts *TokenStore) Archived() uint64 { return ts.archived.Load() }

// ArchivedTotal 汇总所有 token 的已归档条数。
func (m *Manager) ArchivedTotal() uint64 {
	m.mu.RLock()
	defer m.mu.RUnlock()
	var total uint64
	for _, ts := range m.stores {
		total += ts.Archived()
	}
	return total
}

// ArchiveFailuresTotal 汇总所有 token 的归档失败次数。
func (m *Manager) ArchiveFailuresTotal() uint64 {
	m.mu.RLock()
	defer m.mu.RUnlock()
	var total uint64
	for _, ts := range m.stores {
		total += ts.ArchiveFailures()
	}
	return total
}
```

- [ ] **Step 4: 运行测试确认通过**

Run: `cd server && go test ./store/ -v && go test -race ./store/`
Expected: PASS

- [ ] **Step 5: 提交**

```bash
git add server/store/store.go server/store/store_archive_test.go
git commit -m "feat(store): 暴露归档条数与失败次数的聚合访问器"
```

---

### Task 5: `/metrics` 路由与 main 接线

**Files:**
- Modify: `server/main.go`
- Test: 无新增(由 `go build` + 手工 curl 验证)

**Interfaces:**
- Consumes: Task 1–4 全部产物。
- Produces: `GET /metrics`(默认需 token;`metrics_enabled=false` 时不注册)。

- [ ] **Step 1: 组装 registry 与归档来源**

在 `server/main.go` 的 `storeManager` 创建(约 main.go:71)之后、`broker.New`(约 main.go:100)之前加入(broker 尚未构造,用闭包延迟求值):

```go
	var mqttBroker *broker.Broker // 先声明,稍后赋值
	metrics := observability.New(func() float64 {
		if mqttBroker == nil {
			return 0
		}
		return float64(mqttBroker.ClientCount())
	})
	metrics.SetArchiveSources(
		func() float64 { return float64(storeManager.ArchivedTotal()) },
		func() float64 { return float64(storeManager.ArchiveFailuresTotal()) },
	)
```

然后把 `mqttBroker := broker.New(cfg.MQTT.Topic, brokerCfg, storeManager)` 改为先声明再赋值:

```go
	mqttBroker = broker.New(cfg.MQTT.Topic, brokerCfg, storeManager)
```

- [ ] **Step 2: 注入 MetricsSink**

在 `brokerCfg` 中增加 `Metrics: metrics,`。

- [ ] **Step 3: 注册 /metrics 路由(默认需 token)**

在既有 `http.Handle(...)` 注册之后加入:

```go
	if cfg.Observability.MetricsEnabled {
		http.Handle("/metrics", observability.MetricsHandler(
			metrics.Registry(),
			cfg.Observability.MetricsRequireToken,
			func(r *http.Request) bool { return handlers.ValidateToken(r, cfg.Auth.Token) },
		))
		logger.Info("指标端点已启用", "path", "/metrics", "require_token", cfg.Observability.MetricsRequireToken)
	} else {
		// 显式注册 404,避免落到 SPA 兜底 "/" 而返回 index.html 200
		http.HandleFunc("/metrics", func(w http.ResponseWriter, r *http.Request) { http.NotFound(w, r) })
	}
```

- [ ] **Step 4: 用 HTTP 指标中间件包住 mux**

把 Plan 1 组装的 `handler` 改为最外层再加 HTTP 指标:

```go
	handler := observability.WithHTTPMetrics(metrics,
		httpx.WithRealIP(resolver,
			httpx.WithRetryAfter(authLimiter, handlers.ExtractToken,
				authPolicy(http.DefaultServeMux))))
```

- [ ] **Step 5: 编译与端到端验证**

Run:
```bash
cd server && go build ./... && go test ./...
```
Expected: 编译与测试通过。

手工验证:
```bash
cd server && go run . &
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:9090/metrics          # 期望 401
curl -s -H 'Authorization: Bearer notice123' http://127.0.0.1:9090/metrics | head -20   # 期望指标文本
curl -s http://127.0.0.1:9090/status >/dev/null                                  # 产生一次请求
curl -s -H 'Authorization: Bearer notice123' http://127.0.0.1:9090/metrics | grep notice_http_requests_total
```
Expected: 未带 token 返回 401;带 token 返回 Prometheus 文本且含 `notice_http_requests_total`。验证后用 `kill %1`(或 `pkill -f 'go run .'`)停掉 broker。

- [ ] **Step 6: 提交**

```bash
git add server/main.go
git commit -m "feat(server): 接入 /metrics 路由(默认需 token)与 HTTP 指标中间件"
```

---

## 自审记录

**1. Spec 覆盖(S7)**

| spec 要求 | 落点 |
|---|---|
| `notice_clients_connected` | Task 1(GaugeFunc)+ Task 5 接线 |
| `notice_messages_stored_total` | Task 1 + Task 2(`MessageStoreHook`) |
| `notice_messages_published_total`(排除 `$`) | Task 1 + Task 2(`MetricsHook`) |
| `notice_auth_failures_total{channel}` | Task 1 + Task 2(MQTT)+ Task 3(HTTP 401) |
| `notice_rate_limit_blocks_total{channel}` | Task 1 + Task 2(MQTT 限流拒绝)+ Task 3(HTTP 429) |
| `notice_acl_violations_total{direction}` | Task 1 + Task 2(`AuthHook`) |
| `notice_http_requests_total{method,route,status}` + duration | Task 3 |
| `notice_archived_messages_total` / `notice_archive_failures_total` | Task 4 + Task 1(`SetArchiveSources`) |
| `/metrics` 默认需 token、`metrics_enabled=false` 不注册 | Task 5 |
| registry 注入、单测用独立 registry | Task 1 |

**2. 占位符扫描**:无未完成占位;所有代码步骤均为可直接编译的实现。

**3. 类型一致性**:`MetricsSink`(Task 2)与 `observability.Metrics` 的方法签名一致(Go 结构化满足);`SetArchiveSources`(Task 1)与 `Manager.ArchivedTotal/ArchiveFailuresTotal`(Task 4)名称一致;`WithHTTPMetrics`(Task 3)在 Task 5 使用。

**4. 与 spec 的差异(需回写 spec)**:spec §6 S7 把 MQTT 认证/限流计数放在 `AuthHook`(已遵循);HTTP 侧的认证失败/限流计数改由**中间件按状态码(401/429)**统计,避免改动 `webhook.go` 等高频文件;§9 的"审计事件唯一记录层"仍由 Plan 4 处理,二者不重叠(本计划只计数,不写审计事件)。
